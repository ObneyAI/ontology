(ns ai.obney.ontology.prepare-test
  "Prepared batches committed with host events, and guard merging.
   Derived from PreparedBatchesChain and GuardsMerge."
  (:require [clojure.test :refer [deftest is testing]]
            [ai.obney.grain.event-store-v3.interface :as es]
            [ai.obney.grain.schema-util.interface :refer [defschemas]]
            ai.obney.grain.event-store-sqlite-v3.interface
            [ai.obney.ontology.grain :as grain]
            [ai.obney.ontology.interface :as o]
            [ai.obney.ontology.support :as h]))

(defschemas host-events
  {:host/recorded [:map [:note :string]]
   :host/noted [:map [:note :string]]})

(defn- start [backend]
  {:tenant-id (random-uuid)
   :event-store
   (case backend
     :memory (es/start {:conn {:type :in-memory} :event-pubsub nil :logger nil})
     :sqlite (es/start {:conn {:type :sqlite
                               :database-file (.getAbsolutePath
                                               (.toFile (java.nio.file.Files/createTempFile
                                                         "ontology-prepare-" ".sqlite"
                                                         (make-array java.nio.file.attribute.FileAttribute 0))))}
                        :event-pubsub nil :logger nil}))})

(defmacro ^:private on-each-backend [[ctx] & body]
  `(doseq [backend# [:memory :sqlite]]
     (testing (name backend#)
       (let [~ctx (start backend#)]
         (try ~@body (finally (es/stop (:event-store ~ctx))))))))

(defn- category [result] (:cognitect.anomalies/category result))
(defn- head [ctx] (:event/id (last (into [] (es/read (:event-store ctx) {:tenant-id (:tenant-id ctx)})))))
(defn- host-event [target] (es/->event {:type :host/recorded :tags #{[:host-target target]} :body {:note "decided"}}))
(defn- host-guard [ctx target]
  {:types #{:host/recorded} :tags #{[:host-target target]} :after (head ctx)
   :predicate-fn #(empty? (into [] %))})
(defn- commit! [ctx events cas]
  (es/append (:event-store ctx) (cond-> {:tenant-id (:tenant-id ctx) :events (vec events)} cas (assoc :cas cas))))
(defn- concept-op [graph uri] [:create-concept (assoc (h/concept uri) :ontology-id graph)])
(defn- link-op [graph source target]
  [:create-relationship {:source-ontology-id graph :source-uri source
                         :target-ontology-id graph :target-uri target :predicate "skos:related"}])

(deftest prepared-batch-commits-with-host-events-in-one-append
  (on-each-backend [ctx]
    (let [graph (h/graph ctx)
          prepared (grain/prepare ctx [(concept-op graph "urn:a") (concept-op graph "urn:b")
                                       (link-op graph "urn:a" "urn:b")])
          target (random-uuid)]
      (is (nil? (category prepared)))
      (is (= 3 (count (get-in prepared [:command-result/data :results]))))
      (is (nil? (o/get-concept-by-uri ctx graph "urn:a")) "preparing records nothing")
      (let [lib-events (:command-result/events prepared)
            merged (grain/merge-guards (:command-result/cas prepared) (host-guard ctx target))]
        (is (nil? (category (commit! ctx (conj (vec lib-events) (host-event target)) merged))))
        (is (some? (o/get-concept-by-uri ctx graph "urn:a")))
        (is (contains? (:related (o/get-concept-by-uri ctx graph "urn:a")) "urn:b"))
        (let [tx (last (into [] (es/read (:event-store ctx) {:tenant-id (:tenant-id ctx) :types #{:grain/tx}})))]
          (is (= (inc (count lib-events)) (count (:event-ids tx))) "the batch and the host event share one append"))))))

(deftest chained-batch-sees-earlier-operations
  (on-each-backend [ctx]
    (let [graph (h/graph ctx)
          first-batch (grain/prepare ctx [(concept-op graph "urn:x")])
          chained (grain/prepare ctx [(concept-op graph "urn:y") (link-op graph "urn:x" "urn:y")] first-batch)]
      (is (nil? (category chained)))
      (is (= (+ (count (:command-result/events first-batch)) 2) (count (:command-result/events chained))))
      (is (nil? (category (commit! ctx (:command-result/events chained) (:command-result/cas chained)))))
      (is (contains? (:related (o/get-concept-by-uri ctx graph "urn:x")) "urn:y")))))

(deftest stale-prepared-batch-fails-as-a-unit
  (on-each-backend [ctx]
    (let [graph (h/graph ctx)
          prepared (grain/prepare ctx [(concept-op graph "urn:a") (concept-op graph "urn:b")])]
      (h/ok! (o/register-predicate! ctx graph {:predicate "app:concurrent" :policy {:symmetric? true}}))
      (is (= :cognitect.anomalies/conflict
             (category (commit! ctx (:command-result/events prepared) (:command-result/cas prepared)))))
      (is (nil? (o/get-concept-by-uri ctx graph "urn:a")))
      (is (nil? (o/get-concept-by-uri ctx graph "urn:b"))))))

(deftest merged-guards-reject-exactly-when-any-input-would
  (doseq [[scenario expected] [[:none :committed] [:unrelated :committed] [:lib-overlap :rejected]
                               [:host-overlap :rejected] [:third-overlap :rejected]]]
    (on-each-backend [ctx]
      (testing (name scenario)
        (let [graph (h/graph ctx) elsewhere (h/graph ctx)
              target (random-uuid) other-target (random-uuid) third-target (random-uuid)
              prepared (grain/prepare ctx [(concept-op graph "urn:new")])
              merged (grain/merge-guards
                      (grain/merge-guards (:command-result/cas prepared) (host-guard ctx target))
                      (host-guard ctx third-target))]
          (case scenario
            :none nil
            :unrelated (do (h/add! ctx elsewhere "urn:elsewhere")
                           (commit! ctx [(host-event other-target)] nil))
            :lib-overlap (h/ok! (o/register-predicate! ctx graph {:predicate "app:overlap" :policy {:symmetric? true}}))
            :host-overlap (commit! ctx [(host-event target)] nil)
            :third-overlap (commit! ctx [(host-event third-target)] nil))
          (let [result (commit! ctx (conj (vec (:command-result/events prepared)) (host-event target)) merged)]
            (is (= expected (if (category result) :rejected :committed)))
            (is (= (= expected :committed) (some? (o/get-concept-by-uri ctx graph "urn:new"))))))))))

(deftest merged-guards-never-limit-the-combined-read
  (h/with-context [ctx]
    (let [graph (h/graph ctx)
          lib-guard (:command-result/cas (grain/prepare ctx [(concept-op graph "urn:a")]))
          later (do (h/add! ctx graph "urn:later") (host-guard ctx (random-uuid)))
          merged (grain/merge-guards (assoc lib-guard :limit 1 :reverse? true) later)]
      (is (fn? (:predicate-fn merged)))
      (is (some? (:after lib-guard)))
      (is (not (contains? merged :limit)))
      (is (not (contains? merged :reverse?)))
      (is (= (:after lib-guard) (:after merged)) "the combined read starts at the earliest read position"))))

(deftest every-guard-records-its-read-position
  (h/with-context [ctx]
    (testing "a guard prepared against an empty history has no read position and covers all history"
      (let [prepared (grain/prepare ctx [[:create-ontology {:name "Fresh"}]])
            guard (:command-result/cas prepared)
            target (random-uuid)
            merged (grain/merge-guards guard (host-guard ctx target))]
        (is (fn? (:predicate-fn guard)))
        (is (not (contains? guard :after)))
        (is (not (contains? merged :after)) "a merge containing it also covers all history")
        (is (nil? (category (commit! ctx (conj (vec (:command-result/events prepared)) (host-event target)) merged)))
            "the merged guard is appendable")))
    (let [graph (h/graph ctx)
          position (:event/id (last (h/graph-events ctx)))
          guard (:command-result/cas (grain/prepare ctx [(concept-op graph "urn:a")]))]
      (is (= position (:after guard)) "the guard starts at the last graph change it read"))))

(deftest prepare-validates-the-whole-batch
  (h/with-context [ctx]
    (let [graph (h/graph ctx)]
      (is (some? (category (grain/prepare ctx [(concept-op graph "urn:a") (link-op graph "urn:a" "urn:missing")]))))
      (is (= :cognitect.anomalies/incorrect
             (category (grain/prepare ctx [[:create-concept (assoc (h/concept "urn:c") :ontology-id graph :colour "red")]]))))
      (is (re-find #"colour" (str (:cognitect.anomalies/message
                                   (grain/prepare ctx [[:create-concept (assoc (h/concept "urn:c") :ontology-id graph :colour "red")]])))))
      (is (= :cognitect.anomalies/incorrect (category (grain/prepare ctx [[:frobnicate {}]]))))
      (is (nil? (o/get-concept-by-uri ctx graph "urn:a"))))))

(deftest prepare-accepts-every-library-operation
  (h/with-context [ctx]
    (let [graph (h/graph ctx)
          run! (fn [operations]
                 (let [prepared (grain/prepare ctx operations)]
                   (is (nil? (category prepared)) (pr-str (first operations)))
                   (h/ok! (commit! ctx (:command-result/events prepared) (:command-result/cas prepared)))
                   (get-in prepared [:command-result/data :results])))
          [a b c] (map #(h/add! ctx graph %) ["urn:a" "urn:b" "urn:c"])
          [created-ontology] (run! [[:create-ontology {:name "Batch ontology"}]])]
      (is (o/ontology-exists? ctx (:ontology-id created-ontology)))
      (run! [[:register-predicate {:ontology-id graph :predicate "app:partOf" :policy {:symmetric? false}}]])
      (let [[link] (run! [[:create-relationship {:source-ontology-id graph :source-uri "urn:a" :target-ontology-id graph
                                                 :target-uri "urn:b" :predicate "app:partOf"}]])]
        (run! [[:update-relationship {:ontology-id graph :relationship-id (:relationship-id link) :metadata {:weight 2}}]])
        (is (some #(= {:weight 2} (:metadata %)) (o/get-relationships ctx graph)))
        (run! [[:retract-relationship {:ontology-id graph :relationship-id (:relationship-id link)}]])
        (is (not-any? #(= "app:partOf" (:predicate %)) (o/get-relationships ctx graph))))
      (run! [[:update-concept {:ontology-id graph :concept-id (:concept-id a) :changes {:label "Updated"}}]])
      (is (= "Updated" (:label (o/get-concept-by-uri ctx graph "urn:a"))))
      (run! [[:rename-concept {:ontology-id graph :concept-id (:concept-id a) :new-uri "urn:a2"}]])
      (is (some? (o/get-concept-by-uri ctx graph "urn:a2")))
      (run! [[:merge-concepts {:ontology-id graph :concept-id (:concept-id b) :target-concept-id (:concept-id c)}]])
      (is (nil? (o/get-concept-by-uri ctx graph "urn:b")))
      (run! [[:delete-concept {:ontology-id graph :concept-id (:concept-id c)}]])
      (is (nil? (o/get-concept-by-uri ctx graph "urn:c")))
      (run! [[:import-contribution (assoc (h/request ctx graph [(h/concept "urn:imported")]) :ontology-id graph)]])
      (is (some? (o/get-concept-by-uri ctx graph "urn:imported"))))))

(deftest merged-guards-respect-each-guards-own-view
  (on-each-backend [ctx]
    (let [noted (fn [target] (es/->event {:type :host/noted :tags #{[:host-target target]} :body {:note "noted"}}))
          wide (fn [target] (assoc (host-guard ctx target) :types #{:host/recorded :host/noted}))]
      (testing "a guard's other event types are still checked when guards share a type"
        (let [target (random-uuid)
              merged (grain/merge-guards (wide target) (host-guard ctx (random-uuid)))]
          (commit! ctx [(noted target)] nil)
          (is (= :cognitect.anomalies/conflict (category (commit! ctx [(host-event (random-uuid))] merged))))))
      (testing "an event before a guard's own read position never counts against it"
        (let [early (host-guard ctx (random-uuid))
              target (random-uuid)
              _ (commit! ctx [(host-event target)] nil)
              late (host-guard ctx target)]
          (is (nil? (category (commit! ctx [(host-event (random-uuid))] (grain/merge-guards early late)))))))
      (testing "an event after a guard's as-of bound never counts against it"
        (let [target (random-uuid)
              bounded (-> (host-guard ctx target) (dissoc :after) (assoc :as-of (head ctx)))
              _ (commit! ctx [(host-event target)] nil)]
          (is (nil? (category (commit! ctx [(host-event (random-uuid))] bounded))) "alone, the bounded guard accepts")
          (is (nil? (category (commit! ctx [(host-event (random-uuid))]
                                       (grain/merge-guards bounded (host-guard ctx (random-uuid))))))
              "merged, it still accepts"))))))

(deftest a-guard-without-a-read-position-sees-all-history-in-a-merge
  (on-each-backend [ctx]
    (let [wanted (random-uuid)
          prepared (grain/prepare ctx [[:create-ontology {:ontology-id wanted :name "Contested"}]])
          _ (h/ok! (o/create-ontology! ctx {:ontology-id wanted :name "Concurrent"}))
          target (random-uuid)
          merged (grain/merge-guards (:command-result/cas prepared) (host-guard ctx target))]
      (is (not (contains? merged :after)))
      (is (= :cognitect.anomalies/conflict
             (category (commit! ctx (conj (vec (:command-result/events prepared)) (host-event target)) merged)))
          "the concurrent creation before the host's read position still rejects the batch")
      (is (= "Concurrent" (:name (o/get-ontology ctx wanted)))))))
