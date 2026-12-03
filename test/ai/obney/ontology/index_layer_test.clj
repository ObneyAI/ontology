(ns ai.obney.ontology.index-layer-test
  "Derived indexes built from concept text by a host-supplied embedder, kept fresh by
   checkpointed catch-up. Derived from DerivedIndexes and CheckpointedCatchUp."
  (:require [clojure.test :refer [deftest is testing]]
            [ai.obney.grain.event-store-v3.interface :as es]
            [ai.obney.ontology.embedder :as embedder]
            [ai.obney.ontology.index-store :as index-store]
            [ai.obney.ontology.interface :as o]
            [ai.obney.ontology.support :as h]))

(defn- category [result] (:cognitect.anomalies/category result))

(defn- fake-embedder
  "A deterministic embedder: a text's vector is its counts of a few marker words, so similar
   texts are close and the test can reason about rankings. `calls` counts embedded texts."
  [model calls]
  (reify embedder/Embedder
    (model-id [_] model)
    (embed-texts [_ texts]
      (swap! calls + (count texts))
      (mapv (fn [text]
              (let [t (.toLowerCase (str text))
                    count-of #(count (re-seq (re-pattern %) t))]
                [(double (+ 0.1 (count-of "saw"))) (double (+ 0.1 (count-of "glue"))) (double (+ 0.1 (count-of "nail")))]))
            texts))))

(defn- temp-root []
  (.toFile (java.nio.file.Files/createTempDirectory "ontology-index-" (make-array java.nio.file.attribute.FileAttribute 0))))

(defn- indexed
  "A context with a stable store identity, a directory index store and one vector index over
   labels and descriptions."
  ([ctx root model calls] (indexed ctx root model calls (random-uuid)))
  ([ctx root model calls store-id]
   (assoc ctx
          :ontology/store-id store-id
          :ontology/index-store (index-store/directory-index-store root)
          :ontology/indexes {:vectors {:kind :vector :fields [:label :description] :embedder (fake-embedder model calls)}})))

(defn- add! [ctx graph uri label description]
  (h/ok! (o/create-concept! ctx graph {:uri uri :label label :description description})))

(defn- graph-event-count [ctx]
  (count (into [] (es/read (:event-store ctx) {:tenant-id (:tenant-id ctx) :types o/graph-event-types}))))

(defn- top [ctx graph query & {:as options}]
  (mapv :uri (o/search ctx graph (merge {:query-text query :signals #{:embedding}} options))))

(deftest search-finds-a-concept-written-just-before-it
  (h/with-context [base]
    (let [ctx (indexed base (temp-root) "m1" (atom 0))
          graph (h/graph ctx)]
      (add! ctx graph "urn:saw" "Saw" "A saw for cutting")
      (add! ctx graph "urn:glue" "Glue" "Glue for joints")
      (is (= "urn:saw" (first (top ctx graph "saw saw"))) "the search caught the index up before reading")
      (add! ctx graph "urn:nail" "Nail" "A nail, a nail")
      (is (= "urn:nail" (first (top ctx graph "nail nail"))) "and again after a later write"))))

(deftest a-search-may-read-the-index-as-it-stands
  (h/with-context [base]
    (let [ctx (indexed base (temp-root) "m1" (atom 0))
          graph (h/graph ctx)]
      (add! ctx graph "urn:saw" "Saw" "A saw")
      (is (= ["urn:saw"] (top ctx graph "saw")))
      (add! ctx graph "urn:nail" "Nail" "A nail, a nail")
      (is (not (some #{"urn:nail"} (top ctx graph "nail nail" :freshness :available)))
          "available reads what is already absorbed")
      (h/ok! (o/catch-up-index! ctx graph :vectors))
      (is (= "urn:nail" (first (top ctx graph "nail nail" :freshness :available)))))))

(deftest catch-up-is-idempotent-and-never-touches-the-graph
  (h/with-context [base]
    (let [calls (atom 0)
          ctx (indexed base (temp-root) "m1" calls)
          graph (h/graph ctx)]
      (add! ctx graph "urn:saw" "Saw" "A saw")
      (add! ctx graph "urn:glue" "Glue" "Glue")
      (let [events (graph-event-count ctx)
            revision (o/get-revision ctx graph)
            first-run (h/ok! (o/catch-up-index! ctx graph :vectors))
            embedded @calls
            second-run (h/ok! (o/catch-up-index! ctx graph :vectors))]
        (is (= 2 embedded) "each concept's text was embedded once")
        (is (= embedded @calls) "a second catch-up embeds nothing")
        (is (= (:checkpoint first-run) (:checkpoint second-run)) "and leaves the recorded point where it was")
        (is (= events (graph-event-count ctx)) "no graph event was written")
        (is (= revision (o/get-revision ctx graph)) "no revision changed")))))

(deftest deletions-renames-and-text-changes-reach-the-index
  (h/with-context [base]
    (let [ctx (indexed base (temp-root) "m1" (atom 0))
          graph (h/graph ctx)
          id #(:concept-id (o/get-concept-by-uri ctx graph %))]
      (add! ctx graph "urn:saw" "Saw" "A saw")
      (add! ctx graph "urn:tool" "Tool" "A tool")
      (add! ctx graph "urn:old" "Old" "glue glue")
      (is (= "urn:old" (first (top ctx graph "glue glue"))))
      (h/ok! (o/rename-concept! ctx graph (id "urn:old") {:new-uri "urn:new"}))
      (is (= "urn:new" (first (top ctx graph "glue glue"))) "a rename moves the entry")
      (h/ok! (o/update-concept! ctx graph (id "urn:tool") {:changes {:description "saw saw saw"}}))
      (is (= "urn:tool" (first (top ctx graph "saw saw saw"))) "a text change re-embeds the concept")
      (h/ok! (o/delete-concept! ctx graph (id "urn:new") {}))
      (is (not (some #{"urn:new"} (top ctx graph "glue glue"))) "a deletion removes the entry"))))

(deftest a-model-change-builds-a-new-index-without-touching-concepts
  (h/with-context [base]
    (let [root (temp-root)
          store-id (random-uuid)
          m1 (indexed base root "m1" (atom 0) store-id)
          graph (h/graph m1)]
      (add! m1 graph "urn:saw" "Saw" "saw saw")
      (add! m1 graph "urn:glue" "Glue" "glue glue")
      (is (= "urn:saw" (first (top m1 graph "saw"))))
      (let [events (graph-event-count m1)
            calls (atom 0)
            m2 (indexed base root "m2" calls store-id)]
        (h/ok! (o/catch-up-index! m2 graph :vectors))
        (is (= 2 @calls) "every concept's text was embedded once for the new model")
        (is (= "urn:glue" (first (top m2 graph "glue"))) "the new model's index is built from the concepts' text")
        (is (= events (graph-event-count m2)) "with no event written to any concept")
        (is (= (top m1 graph "saw") (top m1 graph "saw" :freshness :available)) "the earlier model's index is untouched")))))

(deftest tenants-have-isolated-indexes
  (let [root (temp-root)
        store-id (random-uuid)]
    (h/with-context [base]
      (let [a (indexed base root "m1" (atom 0) store-id)
            b (indexed (assoc base :tenant-id (random-uuid)) root "m1" (atom 0) store-id)
            shared-id (random-uuid)
            graph-a (:ontology-id (h/ok! (o/create-ontology! a {:name "Shared" :ontology-id shared-id})))
            graph-b (:ontology-id (h/ok! (o/create-ontology! b {:name "Shared" :ontology-id shared-id})))]
        (add! a graph-a "urn:saw" "Saw" "saw")
        (add! b graph-b "urn:glue" "Glue" "glue")
        (is (= graph-a graph-b) "both tenants chose the same ontology identifier")
        (is (= ["urn:saw"] (top a graph-a "saw glue")))
        (is (= ["urn:glue"] (top b graph-b "saw glue")))))))

(deftest index-work-needs-a-stable-store-identity-and-a-defined-index
  (h/with-context [base]
    (let [ctx (indexed base (temp-root) "m1" (atom 0))
          graph (h/graph ctx)]
      (add! ctx graph "urn:saw" "Saw" "saw")
      (is (= :cognitect.anomalies/incorrect (category (o/catch-up-index! (dissoc ctx :ontology/store-id) graph :vectors))))
      (is (= :cognitect.anomalies/incorrect (category (o/catch-up-index! ctx graph :missing))))
      (is (= :cognitect.anomalies/incorrect
             (category (o/search (dissoc ctx :ontology/indexes) graph {:query-text "saw" :signals #{:embedding}})))
          "the embedding signal cannot be served without an index or a query embedder"))))

(deftest an-index-covers-only-the-classes-it-names
  (h/with-context [base]
    (let [root (temp-root)
          ctx (-> (indexed base root "m1" (atom 0))
                  (assoc-in [:ontology/indexes :vectors :classes] ["Tool"]))
          graph (h/graph ctx)]
      (h/ok! (o/declare-class! ctx graph {:class "Tool"}))
      (h/ok! (o/create-concept! ctx graph {:uri "urn:saw" :label "Saw" :description "saw" :entity-type "Tool"}))
      (h/ok! (o/create-concept! ctx graph {:uri "urn:sawdust" :label "Sawdust" :description "saw saw" :entity-type "Waste"}))
      (is (= ["urn:saw"] (top ctx graph "saw saw"))))))

(deftest a-failing-embedder-fails-the-search-unless-partial-results-are-chosen
  (h/with-context [base]
    (let [failing (reify embedder/Embedder
                    (model-id [_] "broken")
                    (embed-texts [_ _] (throw (ex-info "the embedder is down" {}))))
          ctx (assoc (indexed base (temp-root) "m1" (atom 0))
                     :ontology/indexes {:vectors {:kind :vector :fields [:label] :embedder failing}})
          graph (h/graph ctx)]
      (add! ctx graph "urn:saw" "Saw" "saw")
      (let [result (o/search ctx graph {:query-text "saw" :signals #{:lexical :embedding}})]
        (is (some? (category result)))
        (is (re-find #"embedding" (str (:cognitect.anomalies/message result)))))
      (let [partial (o/search ctx graph {:query-text "saw" :signals #{:lexical :embedding} :on-signal-failure :partial})]
        (is (= ["urn:saw"] (mapv :uri (:results partial))))
        (is (= :failed (get-in partial [:signals :embedding :status])))))))

(deftest a-later-catch-up-embeds-only-new-or-changed-texts
  (h/with-context [base]
    (let [calls (atom 0)
          ctx (indexed base (temp-root) "m1" calls)
          graph (h/graph ctx)]
      (add! ctx graph "urn:saw" "Saw" "A saw")
      (add! ctx graph "urn:glue" "Glue" "Glue")
      (h/ok! (o/catch-up-index! ctx graph :vectors))
      (add! ctx graph "urn:nail" "Nail" "A nail")
      (h/ok! (o/update-concept! ctx graph (:concept-id (o/get-concept-by-uri ctx graph "urn:saw")) {:changes {:label "Saw" :description "A saw"}}))
      (h/ok! (o/catch-up-index! ctx graph :vectors))
      (is (= 3 @calls) "two texts at first, then only the new concept's; an unchanged text is never embedded again"))))

(deftest a-deleted-concept-leaves-the-index
  (h/with-context [base]
    (let [root (temp-root)
          store (index-store/directory-index-store root)
          store-id (random-uuid)
          ctx (assoc (indexed base root "m1" (atom 0) store-id) :ontology/index-store store)
          graph (h/graph ctx)]
      (add! ctx graph "urn:saw" "Saw" "A saw")
      (add! ctx graph "urn:glue" "Glue" "Glue")
      (h/ok! (o/catch-up-index! ctx graph :vectors))
      (h/ok! (o/delete-concept! ctx graph (:concept-id (o/get-concept-by-uri ctx graph "urn:glue")) {}))
      (h/ok! (o/catch-up-index! ctx graph :vectors))
      (is (= #{"urn:saw"} (into #{} (map :uri) (o/search ctx graph {:query-text "glue saw" :signals #{:embedding} :freshness :available}))))
      (is (= 1 (count (filter #(= "urn:saw" (:uri %)) (o/search ctx graph {:query-text "saw" :signals #{:embedding} :freshness :available}))))
          "the deleted concept takes no place in the ranking")
      (is (= 1 (:indexed (o/index-status ctx graph :vectors))) "the index holds only the remaining concept"))))
