(ns ai.obney.ontology.import-options-more-test
  "The import report in a prepared batch and on every store, and footprints that cover the
   survivors an import was redirected to. Derived from ImportConflictOptions and FootprintConflicts."
  (:require [clojure.test :refer [deftest is testing]]
            [ai.obney.grain.event-store-v3.interface :as es]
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
                                                         "ontology-import-options-" ".sqlite"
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
(defn- import-op [ctx graph concepts & {:as options}]
  [:import-contribution (merge (dissoc (h/request ctx graph concepts) :expected-revision) {:ontology-id graph} options)])
(defn- import! [ctx graph concepts & {:as options}]
  (o/import-contribution! ctx graph (merge (dissoc (h/request ctx graph concepts) :expected-revision) options)))

(deftest a-deletion-in-the-same-batch-is-reported-without-an-event
  (h/with-context [ctx]
    (let [graph (h/graph ctx)
          gone (h/add! ctx graph "urn:gone")
          deletion (grain/prepare ctx [[:delete-concept {:ontology-id graph :concept-id (:concept-id gone)}]])
          chained (grain/prepare ctx [(import-op ctx graph [(h/concept "urn:gone")])] deletion)
          report (get-in chained [:command-result/data :results 1])]
      (is (nil? (category chained)))
      (is (= [{:uri "urn:gone"}] (:deleted report)) "no recorded event yet, so no :deleted-by")
      (is (= [] (:conflicts report)))
      (is (= [] (:redirected report)))
      (is (committed? ctx chained))
      (is (= :cognitect.anomalies/conflict
             (category (commit! ctx (grain/prepare ctx [(import-op ctx graph [(h/concept "urn:gone")])] deletion))))
          "a chained batch cannot be recorded twice")
      (is (not= (:concept-id gone) (:concept-id (o/get-concept-by-uri ctx graph "urn:gone")))))))

(deftest a-recorded-deletion-in-a-prepared-batch-names-its-event
  (h/with-context [ctx]
    (let [graph (h/graph ctx)
          gone (h/add! ctx graph "urn:gone")
          _ (h/ok! (o/delete-concept! ctx graph (:concept-id gone) {}))
          deleted-by (:event/id (first (filter #(= :ontology/concept-deleted (:event/type %)) (h/graph-events ctx))))
          prepared (grain/prepare ctx [(import-op ctx graph [(h/concept "urn:gone")])])]
      (is (= [{:uri "urn:gone" :deleted-by deleted-by}] (:deleted (get-in prepared [:command-result/data :results 0])))))))

(deftest redirects-and-deletions-are-reported-on-every-store
  (on-each-backend [ctx]
    (let [graph (h/graph ctx)
          old (h/add! ctx graph "urn:old")
          gone (h/add! ctx graph "urn:gone")]
      (h/ok! (o/rename-concept! ctx graph (:concept-id old) {:new-uri "urn:new"}))
      (h/ok! (o/delete-concept! ctx graph (:concept-id gone) {}))
      (let [deleted-by (:event/id (first (filter #(= :ontology/concept-deleted (:event/type %)) (h/graph-events ctx))))
            request (assoc (dissoc (h/request ctx graph [(assoc (h/concept "urn:old") :label "Again") (h/concept "urn:gone")])
                                   :expected-revision)
                           :on-deleted :skip)
            result (h/ok! (o/import-contribution! ctx graph request))]
        (is (= [{:uri "urn:old" :survivor "urn:new"}] (:redirected result)))
        (is (= [{:uri "urn:gone" :deleted-by deleted-by}] (:deleted result)))
        (is (= [{:uri "urn:new" :field :label :stored "urn:old" :incoming "Again"}] (:conflicts result)))
        (is (= result (h/ok! (o/import-contribution! ctx graph request))) "a retry returns the stored report")
        (is (= result (:result (first (o/get-contributions ctx graph)))) "so does the contribution record")))))

(deftest a-concurrent-rename-of-the-survivor-conflicts-with-a-redirected-import
  (on-each-backend [ctx]
    (doseq [options [{} {:on-existing :keep}]]
      (testing (pr-str options)
        (let [graph (h/graph ctx)
              prefix (str "urn:" (random-uuid) ":")
              uri #(str prefix %)
              _ (h/ok! (import! ctx graph [(h/concept (uri "old"))]))
              concept (o/get-concept-by-uri ctx graph (uri "old"))]
          (h/ok! (o/rename-concept! ctx graph (:concept-id concept) {:new-uri (uri "survivor")}))
          (let [prepared (grain/prepare ctx [(apply import-op ctx graph [(h/concept (uri "old"))] (mapcat identity options))])
                renamed (grain/prepare ctx [[:rename-concept {:ontology-id graph :concept-id (:concept-id concept)
                                                              :new-uri (uri "later")}]])]
            (is (= [{:uri (uri "old") :survivor (uri "survivor")}]
                   (:redirected (get-in prepared [:command-result/data :results 0]))))
            (is (committed? ctx renamed))
            (when (= :keep (:on-existing options))
              (is (empty? (get-in (first (:command-result/events prepared)) [:changes :concepts :upserts]))
                  "under :keep the import gained nothing, so only its footprint can conflict"))
            (is (= :cognitect.anomalies/conflict (category (commit! ctx prepared))))
            (is (nil? (o/get-concept-by-uri ctx graph (uri "old"))) "nothing was recorded")))))))

(deftest a-concurrent-change-to-a-skipped-uri-conflicts
  (on-each-backend [ctx]
    (let [graph (h/graph ctx)
          gone (h/add! ctx graph "urn:gone")]
      (h/ok! (o/delete-concept! ctx graph (:concept-id gone) {}))
      (let [prepared (grain/prepare ctx [(import-op ctx graph [(assoc (h/concept "urn:child") :broader ["urn:gone"])] :on-deleted :skip)])
            recreated (grain/prepare ctx [[:create-concept (assoc (h/concept "urn:gone") :ontology-id graph)]])]
        (is (= [{:uri "urn:gone" :deleted-by (:event/id (first (filter #(= :ontology/concept-deleted (:event/type %)) (h/graph-events ctx))))}]
               (:deleted (get-in prepared [:command-result/data :results 0]))))
        (is (committed? ctx recreated))
        (is (= :cognitect.anomalies/conflict (category (commit! ctx prepared))))))))

(deftest options-are-part-of-the-request-a-retry-repeats
  (h/with-context [ctx]
    (let [graph (h/graph ctx)
          request (dissoc (h/request ctx graph [(h/concept "urn:a")]) :expected-revision)]
      (h/ok! (o/import-contribution! ctx graph request))
      (is (= :cognitect.anomalies/conflict
             (category (o/import-contribution! ctx graph (assoc request :on-existing :keep))))
          "the same contribution-id with different options is a different payload")
      (is (= [] (:conflicts (h/ok! (o/import-contribution! ctx graph request))))))))

(deftest imports-are-supported-by-rdf-and-the-report-is-sorted
  (h/with-context [ctx]
    (let [graph (h/graph ctx)]
      (h/ok! (import! ctx graph [(h/concept "urn:b") (h/concept "urn:a")]))
      (let [result (h/ok! (import! ctx graph [(assoc (h/concept "urn:b") :label "B2" :description "D2")
                                              (assoc (h/concept "urn:a") :label "A2")]))]
        (is (= [["urn:a" :label] ["urn:b" :description] ["urn:b" :label]]
               (mapv (juxt :uri :field) (:conflicts result))))))))

(deftest keeping-leaves-an-unchanged-concept-out-of-the-delta
  (h/with-context [ctx]
    (let [graph (h/graph ctx)
          concept (assoc (h/concept "urn:a") :indicators ["x"])]
      (h/ok! (import! ctx graph [concept]))
      (let [before (o/get-concept-by-uri ctx graph "urn:a")
            events (count (h/graph-events ctx))
            result (h/ok! (import! ctx graph [(assoc concept :label "Other")] :on-existing :keep))
            after (o/get-concept-by-uri ctx graph "urn:a")
            event (last (h/graph-events ctx))]
        (is (= before after) "a concept that gains nothing is untouched, even its bookkeeping")
        (is (= (inc events) (count (h/graph-events ctx))))
        (is (empty? (get-in event [:changes :concepts :upserts])))
        (is (= [:label] (mapv :field (:conflicts result))))))))

(deftest keeping-a-gained-field-keeps-the-stored-bookkeeping
  (h/with-context [ctx]
    (let [graph (h/graph ctx)]
      (h/ok! (import! ctx graph [(h/concept "urn:a")]))
      (let [before (o/get-concept-by-uri ctx graph "urn:a")]
        (h/ok! (import! ctx graph [(assoc (h/concept "urn:a") :indicators ["new"])] :on-existing :keep))
        (let [after (o/get-concept-by-uri ctx graph "urn:a")]
          (is (= ["new"] (:indicators after)))
          (is (= (select-keys before [:concept-id :created-at :provenance :source-id :label :description])
                 (select-keys after [:concept-id :created-at :provenance :source-id :label :description]))))))))

(deftest a-failed-import-reports-its-redirects-and-deletions-too
  (h/with-context [ctx]
    (let [graph (h/graph ctx)
          old (h/add! ctx graph "urn:old")]
      (h/ok! (o/rename-concept! ctx graph (:concept-id old) {:new-uri "urn:new"}))
      (let [result (import! ctx graph [(assoc (h/concept "urn:old") :label "Changed")] :on-existing :fail)]
        (is (= :cognitect.anomalies/conflict (category result)))
        (is (= [{:uri "urn:old" :survivor "urn:new"}] (:redirected result)))
        (is (= [] (:deleted result)))
        (is (re-find #"urn:new" (:cognitect.anomalies/message result)) "the message names the surviving concept")))))

(deftest relationship-metadata-conflicts-fail-an-import-in-its-stored-orientation
  (h/with-context [ctx]
    (let [graph (h/graph ctx)
          concepts [(h/concept "urn:x") (h/concept "urn:y")]
          link (fn [subject object metadata] [{:subject subject :predicate "skos:related" :object object :metadata metadata}])
          with-links (fn [links & {:as options}]
                       (merge (assoc (dissoc (h/request ctx graph concepts) :expected-revision) :relationships links) options))]
      (h/ok! (o/import-contribution! ctx graph (with-links (link "urn:x" "urn:y" {:weight 1}))))
      (let [before (count (h/graph-events ctx))
            failed (o/import-contribution! ctx graph (with-links (link "urn:y" "urn:x" {:weight 2}) :on-existing :fail))
            stored (first (filter #(= "urn:x" (:source-uri %)) (o/get-relationships ctx graph)))]
        (is (= :cognitect.anomalies/conflict (category failed)))
        (is (= [{:relationship-id (:relationship-id stored) :subject "urn:x" :predicate "skos:related" :object "urn:y"
                 :field :metadata :stored {:weight 1} :incoming {:weight 2}}]
               (:conflicts failed)))
        (is (= before (count (h/graph-events ctx))))))))

(deftest keeping-fills-relationship-metadata-that-has-none
  (h/with-context [ctx]
    (let [graph (h/graph ctx)
          concepts [(h/concept "urn:x") (h/concept "urn:y")]
          request (fn [metadata & {:as options}]
                    (merge (assoc (dissoc (h/request ctx graph concepts) :expected-revision)
                                  :relationships [(cond-> {:subject "urn:x" :predicate "skos:related" :object "urn:y"}
                                                    metadata (assoc :metadata metadata))])
                           options))
          stored #(:metadata (first (filter (fn [r] (= "urn:x" (:source-uri r))) (o/get-relationships ctx graph))))]
      (h/ok! (o/import-contribution! ctx graph (request nil)))
      (is (nil? (stored)))
      (let [result (h/ok! (o/import-contribution! ctx graph (request {:weight 1} :on-existing :keep)))]
        (is (= {:weight 1} (stored)))
        (is (= [] (:conflicts result)) "a field with no stored value is not a conflict")))))

(deftest rdf-imports-accept-the-options
  (h/with-context [ctx]
    (let [graph (h/graph ctx)
          rdf {:content "<urn:r1> <http://www.w3.org/2000/01/rdf-schema#label> \"R one\" ." :source {:source-id (random-uuid) :content-hash "rdf"}}
          result (o/import-rdf! ctx graph (assoc rdf :contribution-id (random-uuid) :on-existing :keep :on-deleted :skip))]
      (is (nil? (category result)))
      (is (= {:conflicts [] :deleted [] :redirected []} (select-keys result [:conflicts :deleted :redirected])))
      (is (= :cognitect.anomalies/incorrect
             (category (o/import-rdf! ctx graph (assoc rdf :contribution-id (random-uuid) :on-existing :nope))))))))

(deftest a-merge-then-a-rename-of-the-survivor-still-redirects
  (h/with-context [ctx]
    (let [graph (h/graph ctx)
          a (h/add! ctx graph "urn:a") b (h/add! ctx graph "urn:b")]
      (h/ok! (o/merge-concepts! ctx graph (:concept-id a) {:target-concept-id (:concept-id b)}))
      (h/ok! (o/rename-concept! ctx graph (:concept-id b) {:new-uri "urn:b2"}))
      (let [result (h/ok! (import! ctx graph [(assoc (h/concept "urn:a") :label "A again")]))]
        (is (= [{:uri "urn:a" :survivor "urn:b2"}] (:redirected result)))
        (is (= "A again" (:label (o/get-concept-by-uri ctx graph "urn:b2"))))
        (is (nil? (o/get-concept-by-uri ctx graph "urn:a")))))))
