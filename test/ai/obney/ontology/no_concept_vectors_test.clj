(ns ai.obney.ontology.no-concept-vectors-test
  "A concept carries no vector: vectors are derived index data that a host's embedder computes
   from the concepts' text (DerivedIndexes). A request that names a vector is rejected by name,
   a search's embedding signal reads a vector index, and history recorded when concepts carried
   vectors reads without them."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [ai.obney.grain.event-store-v3.interface :as es]
            [ai.obney.grain.event-store-v3.interface.protocol :as store-protocol]
            [ai.obney.ontology.core.projection :as projection]
            [ai.obney.ontology.embedder :as embedder]
            [ai.obney.ontology.index-store :as index-store]
            [ai.obney.ontology.grain :as grain]
            [ai.obney.ontology.interface :as o]
            [ai.obney.ontology.support :as h]))

(defn- category [result] (:cognitect.anomalies/category result))

(defn- rejected-naming? [result k]
  (and (= :cognitect.anomalies/incorrect (category result))
       (str/includes? (pr-str result) (name k))))

(def ^:private vector-fields {:embedding [0.1 0.2 0.3] :embedding-model "model-a"})

(deftest a-request-that-names-a-vector-is-rejected-by-name
  (h/with-context [ctx]
    (let [graph (h/graph ctx)
          saw (h/ok! (o/create-concept! ctx graph {:uri "urn:saw" :label "Saw" :description "A saw"}))]
      (doseq [[k v] vector-fields]
        (testing (str k)
          (is (rejected-naming? (o/create-concept! ctx graph (assoc (h/concept "urn:glue") k v)) k)
              "creating a concept")
          (is (rejected-naming? (o/update-concept! ctx graph (:concept-id saw) {:changes {k v}}) k)
              "changing a concept")
          (is (rejected-naming? (grain/prepare ctx [[:create-concept (assoc (h/concept "urn:nail") :ontology-id graph k v)]]) k)
              "preparing a batch")
          (is (rejected-naming? (o/import-contribution! ctx graph (h/request ctx graph [(assoc (h/concept "urn:clamp") k v)])) k)
              "importing a contribution")))
      (is (= #{"urn:saw"} (set (map :uri (o/get-concepts ctx {:ontology-id graph})))) "nothing else was written"))))

(deftest a-search-reads-vectors-only-from-a-vector-index
  (h/with-context [ctx]
    (let [graph (h/graph ctx)]
      (h/add! ctx graph "urn:saw")
      (let [request {:query-text "saw" :signals #{:embedding}
                     :embed-query (constantly [1.0 0.0 0.0]) :embedding-model "model-a"}]
        (is (rejected-naming? (o/search ctx graph request) :embed-query)
            "a query embedder compared with vectors on concepts is no longer a way to search")
        (is (rejected-naming? (o/search ctx graph (dissoc request :embed-query)) :embedding-model)))
      (let [result (o/search ctx graph {:query-text "saw" :signals #{:embedding}})]
        (is (rejected-naming? result :embedding) "without a vector index the embedding signal cannot be served")))))

(defn- history-with-vectors
  "A tenant's history as a library that kept vectors on concepts recorded it: a concept created
   with a vector and its model, then a change that replaced its description and its vector."
  [ctx]
  (let [graph (h/graph ctx)
        saw (h/ok! (o/create-concept! ctx graph {:uri "urn:saw" :label "Saw" :description "A saw"}))
        _ (h/ok! (o/update-concept! ctx graph (:concept-id saw) {:changes {:description "A saw for cutting"}}))
        events (into [] (remove (comp #{:grain/tx} :event/type))
                     (es/read (:event-store ctx) {:tenant-id (:tenant-id ctx)}))]
    [graph (mapv (fn [event]
                   (case (:event/type event)
                     :ontology/concept-created (merge event vector-fields)
                     :ontology/concept-updated (update event :changes merge {:embedding [0.4 0.5 0.6]
                                                                            :embedding-model "model-b"})
                     event))
                 events)]))

(deftest history-recorded-with-vectors-on-concepts-reads-without-them
  (h/with-context [recorder]
    (let [[graph events] (history-with-vectors recorder)]
      (h/with-context [ctx]
        (store-protocol/append (:event-store ctx) {:tenant-id (:tenant-id ctx) :events events})
        (let [saw (o/get-concept-by-uri ctx graph "urn:saw")]
          (is (= "A saw for cutting" (:description saw)) "the history replays")
          (is (not-any? #(contains? saw %) (keys vector-fields)) "the concept carries no vector"))
        (is (not-any? (fn [c] (some #(contains? c %) (keys vector-fields))) (o/get-concepts ctx {:ontology-id graph})))
        (is (not (str/includes? (pr-str (o/export-snapshot ctx graph)) ":embedding"))
            "an export carries no vector")))))

(deftest stripping-vectors-raised-the-projection-generation
  (is (<= 4 projection/projection-generation)
      "a projection an earlier library cached with vectors on concepts is never read"))

(defn- text-embedder
  "An embedder that gives each known text its vector, and any other text a vector of its own."
  [vectors]
  (reify embedder/Embedder
    (model-id [_] "fixture-text-vectors")
    (embed-texts [_ texts] (mapv #(get vectors % [0.0 0.0 1.0]) texts))))

(defn- with-meaning-index
  "A context with one vector index over labels, by the text embedder; `more` adds indexes."
  ([ctx vectors] (with-meaning-index ctx vectors {}))
  ([ctx vectors more]
   (assoc ctx
          :ontology/store-id (random-uuid)
          :ontology/index-store (index-store/directory-index-store
                                 (.toFile (java.nio.file.Files/createTempDirectory
                                           "ontology-resolution-" (make-array java.nio.file.attribute.FileAttribute 0))))
          :ontology/indexes (merge {:meaning {:kind :vector :fields [:label] :embedder (text-embedder vectors)}} more))))

(def ^:private plant-vectors {"Tree" [1.0 0.0 0.0] "Forest" [0.8 0.6 0.0]})

(defn- import-plant! [ctx graph uri label policy]
  (o/import-contribution! ctx graph (assoc (h/request ctx graph [(assoc (h/concept uri) :label label)])
                                           :resolution-policy policy)))

(deftest import-resolution-compares-meaning-through-a-vector-index
  (doseq [[threshold resolves?] [[0.79 true] [0.81 false]]]
    (testing (str "the similarity of Tree and Forest is 0.8; threshold " threshold)
      (h/with-context [base]
        (let [ctx (with-meaning-index base plant-vectors)
              graph (h/graph ctx)
              tree (h/ok! (o/create-concept! ctx graph (assoc (h/concept "urn:tree") :label "Tree")))]
          (h/ok! (import-plant! ctx graph "urn:forest" "Forest" {:match-labels? true :similarity-threshold threshold}))
          (is (= (if resolves? 1 2) (count (o/get-concepts ctx {:ontology-id graph})))
              "the index, caught up to the import, held the concept written just before it")
          (is (= (:concept-id tree) (:concept-id (o/get-concept-by-uri ctx graph "urn:tree"))))
          (is (= (if resolves? ["semantic"] [])
                 (mapv :match-type (mapcat #(get-in % [:resolution :matches]) (o/get-contributions ctx graph))))))))))

(deftest import-resolution-names-its-index-when-there-are-several
  (h/with-context [base]
    (let [ctx (with-meaning-index base plant-vectors
                {:other {:kind :vector :fields [:description] :embedder (text-embedder {})}})
          graph (h/graph ctx)]
      (h/ok! (o/create-concept! ctx graph (assoc (h/concept "urn:tree") :label "Tree")))
      (is (rejected-naming? (import-plant! ctx graph "urn:forest" "Forest" {:match-labels? true :similarity-threshold 0.79})
                            :index)
          "with two vector indexes and none named, semantic resolution cannot choose")
      (h/ok! (import-plant! ctx graph "urn:forest" "Forest" {:match-labels? true :similarity-threshold 0.79 :index :meaning}))
      (is (= 1 (count (o/get-concepts ctx {:ontology-id graph})))))))

(deftest without-a-vector-index-resolution-matches-labels-alone
  (h/with-context [ctx]
    (let [graph (h/graph ctx)]
      (h/ok! (o/create-concept! ctx graph (assoc (h/concept "urn:tree") :label "Tree")))
      (is (rejected-naming? (import-plant! ctx graph "urn:forest" "Forest" {:match-labels? true :similarity-threshold 0.5})
                            :index)
          "a similarity threshold asks for semantic matching, which needs a vector index")
      (h/ok! (import-plant! ctx graph "urn:tree-again" "Tree" {:match-labels? true}))
      (is (= 1 (count (o/get-concepts ctx {:ontology-id graph}))) "an equal label still resolves"))))

