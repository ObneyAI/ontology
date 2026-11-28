(ns ai.obney.ontology.footprint-test
  "Writes conflict only on overlapping footprints, and revisions advance once per append.
   Derived from FootprintConflicts and OneRevisionPerAppend."
  (:require [clojure.test :refer [deftest is testing]]
            [ai.obney.grain.event-store-v3.interface :as es]
            [ai.obney.grain.event-store-v3.interface.protocol :as event-protocol]
            ai.obney.grain.event-store-sqlite-v3.interface
            [ai.obney.ontology.grain :as grain]
            [ai.obney.ontology.interface :as o]
            [ai.obney.ontology.support :as h]))

(defn- start [backend]
  {:tenant-id (random-uuid)
   :event-store
   (case backend
     :memory (es/start {:conn {:type :in-memory} :event-pubsub nil :logger nil})
     :sqlite (es/start {:conn {:type :sqlite
                               :database-file (.getAbsolutePath
                                               (.toFile (java.nio.file.Files/createTempFile
                                                         "ontology-footprint-" ".sqlite"
                                                         (make-array java.nio.file.attribute.FileAttribute 0))))}
                        :event-pubsub nil :logger nil}))})

(defmacro ^:private on-each-backend [[ctx] & body]
  `(doseq [backend# [:memory :sqlite]]
     (testing (name backend#)
       (let [~ctx (start backend#)]
         (try ~@body (finally (es/stop (:event-store ~ctx))))))))

(defn- category [result] (:cognitect.anomalies/category result))
(defn- commit! [ctx prepared]
  (es/append (:event-store ctx) {:tenant-id (:tenant-id ctx)
                                 :events (vec (:command-result/events prepared))
                                 :cas (:command-result/cas prepared)}))
(defn- committed? [ctx prepared] (nil? (category (commit! ctx prepared))))
(defn- concept-op [graph uri] [:create-concept (assoc (h/concept uri) :ontology-id graph)])
(defn- update-op [graph concept changes] [:update-concept {:ontology-id graph :concept-id (:concept-id concept) :changes changes}])

(deftest unrelated-concurrent-writes-both-commit
  (on-each-backend [ctx]
    (let [graph (h/graph ctx)
          existing (h/add! ctx graph "urn:existing")
          first-batch (grain/prepare ctx [(concept-op graph "urn:a")])
          second-batch (grain/prepare ctx [(concept-op graph "urn:b")])
          third-batch (grain/prepare ctx [(update-op graph existing {:label "Relabelled"})])]
      (is (committed? ctx first-batch))
      (is (committed? ctx second-batch) "a concurrent creation of another concept commits")
      (is (committed? ctx third-batch) "a concurrent update of an untouched concept commits")
      (is (some? (o/get-concept-by-uri ctx graph "urn:a")))
      (is (some? (o/get-concept-by-uri ctx graph "urn:b")))
      (is (= "Relabelled" (:label (o/get-concept-by-uri ctx graph "urn:existing")))))))

(deftest overlapping-writes-conflict
  (on-each-backend [ctx]
    (let [graph (h/graph ctx)
          x (h/add! ctx graph "urn:x")]
      (testing "two updates of one concept"
        (let [one (grain/prepare ctx [(update-op graph x {:label "One"})])
              two (grain/prepare ctx [(update-op graph x {:label "Two"})])]
          (is (committed? ctx one))
          (is (= :cognitect.anomalies/conflict (category (commit! ctx two))))
          (is (= "One" (:label (o/get-concept-by-uri ctx graph "urn:x"))))))
      (testing "two creations claiming one URI"
        (let [one (grain/prepare ctx [(concept-op graph "urn:same")])
              two (grain/prepare ctx [(concept-op graph "urn:same")])]
          (is (committed? ctx one))
          (is (= :cognitect.anomalies/conflict (category (commit! ctx two))))))
      (testing "two creations claiming one chosen identifier"
        (let [wanted (random-uuid)
              one (grain/prepare ctx [[:create-concept (assoc (h/concept "urn:p") :ontology-id graph :concept-id wanted)]])
              two (grain/prepare ctx [[:create-concept (assoc (h/concept "urn:q") :ontology-id graph :concept-id wanted)]])]
          (is (committed? ctx one))
          (is (= :cognitect.anomalies/conflict (category (commit! ctx two))))
          (is (nil? (o/get-concept-by-uri ctx graph "urn:q")))))
      (testing "a relationship whose endpoint is deleted concurrently"
        (let [y (h/add! ctx graph "urn:y")
              link (grain/prepare ctx [[:create-relationship {:source-ontology-id graph :source-uri "urn:x" :target-ontology-id graph
                                                               :target-uri "urn:y" :predicate "skos:related"}]])
              removal (grain/prepare ctx [[:delete-concept {:ontology-id graph :concept-id (:concept-id y)}]])]
          (is (committed? ctx removal))
          (is (= :cognitect.anomalies/conflict (category (commit! ctx link)))))))))

(deftest a-concurrent-hierarchy-cycle-is-caught
  (on-each-backend [ctx]
    (let [graph (h/graph ctx)
          x (h/add! ctx graph "urn:x")
          y (h/add! ctx graph "urn:y")
          x-under-y (grain/prepare ctx [(update-op graph x {:broader ["urn:y"]})])
          y-under-x (grain/prepare ctx [(update-op graph y {:broader ["urn:x"]})])]
      (is (committed? ctx x-under-y))
      (is (= :cognitect.anomalies/conflict (category (commit! ctx y-under-x))))
      (is (empty? (:broader (o/get-concept-by-uri ctx graph "urn:y")))))))

(deftest a-concurrent-cycle-through-a-visited-ancestor-is-caught
  (on-each-backend [ctx]
    (let [graph (h/graph ctx)
          x (h/add! ctx graph "urn:x")
          y (h/add! ctx graph "urn:y")
          z (h/add! ctx graph "urn:z")]
      (h/ok! (o/update-concept! ctx graph (:concept-id y) {:changes {:broader ["urn:z"]}}))
      (let [x-under-y (grain/prepare ctx [(update-op graph x {:broader ["urn:y"]})])
            z-under-x (grain/prepare ctx [(update-op graph z {:broader ["urn:x"]})])]
        (is (committed? ctx z-under-x))
        (is (= :cognitect.anomalies/conflict (category (commit! ctx x-under-y)))
            "the write validated y's ancestor z, which changed concurrently")
        (is (empty? (:broader (o/get-concept-by-uri ctx graph "urn:x"))) "the rejected write left x without parents")))))

(deftest whole-ontology-guards-remain-where-required
  (on-each-backend [ctx]
    (let [graph (h/graph ctx)]
      (h/add! ctx graph "urn:existing")
      (testing "predicate registration conflicts with any concurrent change"
        (let [registration (grain/prepare ctx [[:register-predicate {:ontology-id graph :predicate "app:one" :policy {:symmetric? true}}]])]
          (h/add! ctx graph "urn:other-1")
          (is (= :cognitect.anomalies/conflict (category (commit! ctx registration))))))
      (testing "a write pinned to an expected revision conflicts with any concurrent change"
        (let [pinned (grain/prepare ctx [[:create-concept (assoc (h/concept "urn:pinned") :ontology-id graph
                                                                 :expected-revision (o/get-revision ctx graph))]])]
          (h/add! ctx graph "urn:other-2")
          (is (= :cognitect.anomalies/conflict (category (commit! ctx pinned))))))
      (testing "an import that resolves by label conflicts with any concurrent change"
        (let [resolving (grain/prepare ctx [[:import-contribution
                                             (-> (h/request ctx graph [(h/concept "urn:resolved")])
                                                 (dissoc :expected-revision)
                                                 (assoc :ontology-id graph :resolution-policy {:match-labels? true}))]])]
          (h/add! ctx graph "urn:other-3")
          (is (= :cognitect.anomalies/conflict (category (commit! ctx resolving))))))
      (testing "every footprint conflicts with a concurrent predicate registration"
        (let [creation (grain/prepare ctx [(concept-op graph "urn:late")])]
          (h/ok! (o/register-predicate! ctx graph {:predicate "app:two" :policy {:symmetric? true}}))
          (is (= :cognitect.anomalies/conflict (category (commit! ctx creation)))))))))

(deftest revisions-advance-once-per-append
  (on-each-backend [ctx]
    (let [graph (h/graph ctx)
          other (h/graph ctx)
          start (o/get-revision ctx graph)]
      (is (committed? ctx (grain/prepare ctx [(concept-op graph "urn:a") (concept-op graph "urn:b")
                                              [:create-relationship {:source-ontology-id graph :source-uri "urn:a" :target-ontology-id graph
                                                                     :target-uri "urn:b" :predicate "skos:related"}]])))
      (is (= (inc start) (o/get-revision ctx graph)) "a three-change append is one revision")
      (h/add! ctx graph "urn:c")
      (is (= (+ start 2) (o/get-revision ctx graph)) "revisions are dense")
      (h/add! ctx other "urn:far")
      (h/ok! (o/register-predicate! ctx graph {:predicate "app:link" :policy {:cross-ontology? true}}))
      (let [graph-before (o/get-revision ctx graph) other-before (o/get-revision ctx other)]
        (h/ok! (o/create-relationship! ctx {:source-ontology-id graph :source-uri "urn:c" :target-ontology-id other
                                            :target-uri "urn:far" :predicate "app:link"}))
        (is (= (inc graph-before) (o/get-revision ctx graph)))
        (is (= (inc other-before) (o/get-revision ctx other)) "each changed ontology advances once")))))

(deftest snapshots-never-show-half-an-append
  (h/with-context [ctx]
    (let [graph (h/graph ctx)
          before (o/get-revision ctx graph)]
      (is (committed? ctx (grain/prepare ctx [(concept-op graph "urn:a") (concept-op graph "urn:b")])))
      (let [after (o/get-revision ctx graph)
            uris (fn [revision] (into #{} (map :uri) (:concepts (o/export-snapshot ctx graph revision))))]
        (is (= (inc before) after))
        (is (empty? (uris before)))
        (is (= #{"urn:a" "urn:b"} (uris after)))))))

(deftest results-and-retries-read-their-revision-from-the-log
  (h/with-context [ctx]
    (let [graph (h/graph ctx)
          start (o/get-revision ctx graph)
          racers (doall (for [i (range 4)]
                          (future (o/create-concept! ctx graph (h/concept (str "urn:race-" i))))))
          results (mapv deref racers)]
      (is (every? #(nil? (category %)) results) "disjoint concurrent writes all commit")
      (is (= (set (range (inc start) (+ start 5))) (set (map :revision results)))
          "concurrent writes never claim the same revision")
      (let [request-id (random-uuid)
            original (h/ok! (o/create-concept! ctx graph (assoc (h/concept "urn:retried") :request-id request-id)))]
        (h/add! ctx graph "urn:later")
        (is (= (:revision original)
               (:revision (h/ok! (o/create-concept! ctx graph (assoc (h/concept "urn:retried") :request-id request-id)))))
            "a retry reads the revision of its original append")))))

(defn- skewed
  "A store whose batch reads answer their queries one after another, with an append landing
   between the first query and the rest, as the in-memory store allows."
  [ctx inject!]
  (let [store (:event-store ctx) armed (atom false)]
    [(assoc ctx :event-store
            (reify event-protocol/EventStore
              (start [this] this) (stop [this] this)
              (tenants [_] (es/tenants store))
              (append [_ args] (es/append store args))
              (read [_ query]
                (if (and (vector? query) @armed)
                  (let [[first-query & more] query
                        head (into [] (es/read store first-query))]
                    (reset! armed false)
                    (inject!)
                    (sort-by :event/id (into head (mapcat #(into [] (es/read store %))) more)))
                  (es/read store query)))))
     armed]))

(deftest a-read-that-races-an-append-never-loses-its-revision
  (h/with-context [ctx]
    (let [graph (h/graph ctx)
          start (o/get-revision ctx graph)
          [racing armed] (skewed ctx #(do (h/add! ctx graph "urn:raced-1") (h/add! ctx graph "urn:raced-2")))]
      (is (= start (o/get-revision racing graph)) "primes the cached projection")
      (reset! armed true)
      (is (<= start (o/get-revision racing graph) (+ start 2)) "a read sees whole appends only")
      (h/add! ctx graph "urn:after")
      (is (= (+ start 3) (o/get-revision racing graph)) "each append is counted once, whichever read saw it first")
      (is (= #{"urn:raced-1" "urn:raced-2" "urn:after"}
             (into #{} (map :uri) (:concepts (o/export-snapshot racing graph (+ start 3)))))))))
