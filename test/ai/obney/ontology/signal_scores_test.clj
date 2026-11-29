(ns ai.obney.ontology.signal-scores-test
  "Every search result reports each signal's own score for it. Derived from SignalSelection."
  (:require [clojure.test :refer [deftest is testing]]
            [ai.obney.ontology.embedder :as embedder]
            [ai.obney.ontology.index-store :as index-store]
            [ai.obney.ontology.interface :as o]
            [ai.obney.ontology.support :as h]))

(def ^:private vectors {"saw" [1.0 0.0] "glue" [-1.0 0.0] "nail" [0.6 0.8] "query" [1.0 0.0]})

(defn- fixed-embedder []
  (reify embedder/Embedder
    (model-id [_] "fixed")
    (embed-texts [_ texts] (mapv #(get vectors (str %) [0.0 1.0]) texts))))

(defn- indexed [ctx]
  (assoc ctx :ontology/store-id (random-uuid)
         :ontology/index-store (index-store/directory-index-store
                                (.toFile (java.nio.file.Files/createTempDirectory "ontology-signal-scores-" (make-array java.nio.file.attribute.FileAttribute 0))))
         :ontology/indexes {:vectors {:kind :vector :fields [:label] :embedder (fixed-embedder)}}))

(defn- graph! [ctx]
  (let [graph (h/graph ctx)]
    (doseq [[uri label broader] [["urn:saw" "saw" nil] ["urn:glue" "glue" "urn:saw"] ["urn:nail" "nail" "urn:saw"]]]
      (h/ok! (o/create-concept! ctx graph (cond-> {:uri uri :label label :description "d"} broader (assoc :broader [broader])))))
    graph))

(defn- scores [results] (into {} (map (juxt :uri :signal-scores)) results))

(deftest an-embedding-result-reports-its-cosine
  (h/with-context [base]
    (let [ctx (indexed base) graph (graph! ctx)
          s (scores (o/search ctx graph {:query-text "query" :signals #{:embedding}}))]
      (is (= 1.0 (get-in s ["urn:saw" :embedding])))
      (is (= -1.0 (get-in s ["urn:glue" :embedding])) "a negative similarity is reported as it is")
      (is (< (Math/abs (- 0.6 (get-in s ["urn:nail" :embedding]))) 1e-9)))))

(deftest a-fused-result-reports-every-signal-that-ranked-it
  (h/with-context [base]
    (let [ctx (indexed base) graph (graph! ctx)
          results (o/search ctx graph {:query-text "query" :seed-uris ["urn:saw"] :signals #{:graph :embedding}})
          s (scores results)]
      (is (= #{:graph :embedding} (set (keys (get s "urn:nail")))))
      (is (= (:score (first (o/expand ctx graph {:seeds ["urn:saw"] :max-depth 0}))) (get-in s ["urn:saw" :graph]))
          "the graph signal's score is the activation")
      (is (every? number? (mapcat vals (vals s))))
      (testing "the fused score is unchanged"
        (is (apply >= (map :score results)))))))

(deftest a-lexical-result-reports-its-term-score
  (h/with-context [base]
    (let [ctx base graph (graph! ctx)
          s (scores (o/search ctx graph {:query-text "nail" :signals #{:lexical} :lexical-method :bm25}))]
      (is (= (set (keys s)) #{"urn:nail"}))
      (is (pos? (get-in s ["urn:nail" :lexical]))))))

(deftest a-signal-that-did-not-rank-a-result-is-absent
  (h/with-context [base]
    (let [ctx (indexed base) graph (graph! ctx)
          s (scores (o/search ctx graph {:query-text "nail" :signals #{:lexical :embedding} :lexical-method :bm25}))]
      (is (= #{:lexical :embedding} (set (keys (get s "urn:nail")))))
      (is (= #{:embedding} (set (keys (get s "urn:saw"))))))))
