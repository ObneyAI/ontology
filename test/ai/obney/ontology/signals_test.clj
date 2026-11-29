(ns ai.obney.ontology.signals-test
  "Search signals chosen explicitly and fused by weighted reciprocal rank fusion, loud signal
   failure with partial results on request, and the fusion, BM25 and similarity helpers on
   their own. Derived from SignalSelection, SignalFailureIsLoud and
   SearchValidityAndDeterminism."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [ai.obney.ontology.interface :as o]
            [ai.obney.ontology.support :as h]))

(defn- category [result] (:cognitect.anomalies/category result))
(defn- message [result] (str (:cognitect.anomalies/message result)))
(defn- near? [a b] (< (Math/abs (- (double a) (double b))) 1e-12))
(defn- ranked [results] (mapv (juxt :uri :score) results))
(defn- same-ranking? [expected actual]
  (and (= (map first expected) (map first actual))
       (every? true? (map #(near? (second %1) (second %2)) expected actual))))

(defn- workshop
  "Tools in a hierarchy, a nail related to the hammer, glue for wood, and a jig reached only
   through a custom property."
  [ctx]
  (let [graph (h/graph ctx)
        add! (fn [uri label description] (h/ok! (o/create-concept! ctx graph {:uri uri :label label :description description})))]
    (add! "urn:tools" "Tools" "Hand tools and power tools")
    (add! "urn:hammer" "Hammer" "A tool for driving nails")
    (add! "urn:mallet" "Mallet" "A wooden hammer for joinery")
    (add! "urn:saw" "Saw" "A tool for cutting wood")
    (add! "urn:nail" "Nail" "A metal fastener driven by a hammer")
    (add! "urn:glue" "Glue" "An adhesive for wood joints")
    (doseq [[child parent] [["urn:hammer" "urn:tools"] ["urn:saw" "urn:tools"] ["urn:mallet" "urn:hammer"]]]
      (h/ok! (o/update-concept! ctx graph (:concept-id (o/get-concept-by-uri ctx graph child)) {:changes {:broader [parent]}})))
    (h/ok! (o/create-relationship! ctx {:source-ontology-id graph :source-uri "urn:nail" :target-ontology-id graph
                                        :target-uri "urn:hammer" :predicate "skos:related"}))
    graph))

(deftest default-search-ranks-exactly-as-before
  (h/with-context [ctx]
    (let [graph (workshop ctx)]
      (is (same-ranking? [["urn:glue" 0.01639344262295082] ["urn:hammer" 0.016129032258064516]
                          ["urn:mallet" 0.015873015873015872] ["urn:nail" 0.015625] ["urn:saw" 0.015384615384615385]]
                         (ranked (o/search ctx graph {:query-text "hammer wood"}))))
      (is (same-ranking? [["urn:glue" 0.01639344262295082] ["urn:saw" 0.016129032258064516]
                          ["urn:hammer" 0.015873015873015872] ["urn:mallet" 0.015625] ["urn:nail" 0.015384615384615385]]
                         (ranked (o/search ctx graph {:query-text "hammer wood" :lexical-method :bm25}))))
      (is (same-ranking? [["urn:hammer" 0.01639344262295082] ["urn:tools" 0.016129032258064516]
                          ["urn:mallet" 0.015873015873015872] ["urn:nail" 0.015625] ["urn:saw" 0.015384615384615385]]
                         (ranked (o/search ctx graph {:seed-uris ["urn:hammer"]}))))
      (is (same-ranking? [["urn:mallet" 0.03278688524590164] ["urn:hammer" 0.03225806451612903]
                          ["urn:tools" 0.031746031746031744] ["urn:nail" 0.03125] ["urn:glue" 0.01639344262295082]
                          ["urn:saw" 0.016129032258064516]]
                         (ranked (o/search ctx graph {:query-text "wood" :seed-uris ["urn:mallet"] :weights {:lexical 1.0 :graph 2.0}})))
          "the rankings the library gave before signals could be chosen"))))

(deftest a-search-uses-the-signals-it-is-given
  (h/with-context [ctx]
    (let [graph (workshop ctx)
          request {:query-text "glue" :seed-uris ["urn:mallet"]}
          uris #(into #{} (map :uri) (o/search ctx graph (assoc request :signals %)))]
      (is (= #{"urn:glue"} (uris #{:lexical})) "lexical alone")
      (is (= #{"urn:mallet" "urn:hammer" "urn:tools" "urn:nail"} (uris #{:graph})) "graph alone, within the default depth of two")
      (is (= (into (uris #{:lexical}) (uris #{:graph})) (uris #{:lexical :graph})) "both, fused")
      (is (= (uris #{:lexical :graph}) (into #{} (map :uri) (o/search ctx graph request)))
          "with no signals named, every signal the request can serve"))))

(deftest the-graph-signal-follows-every-property
  (h/with-context [ctx]
    (let [graph (workshop ctx)]
      (h/ok! (o/register-predicate! ctx graph {:predicate "shop:usedWith" :policy {}}))
      (h/ok! (o/create-concept! ctx graph {:uri "urn:jig" :label "Jig" :description "A guide"}))
      (h/ok! (o/create-relationship! ctx {:source-ontology-id graph :source-uri "urn:jig" :target-ontology-id graph
                                          :target-uri "urn:saw" :predicate "shop:usedWith"}))
      (is (contains? (into #{} (map :uri) (o/search ctx graph {:seed-uris ["urn:saw"] :signals #{:graph}})) "urn:jig")
          "a concept reached only through a custom property is a graph candidate"))))

(deftest a-named-signal-that-cannot-be-served-is-rejected-naming-it
  (h/with-context [ctx]
    (let [graph (workshop ctx)]
      (doseq [[signals request label] [[#{:graph} {:query-text "glue"} "graph"]
                                       [#{:lexical} {:seed-uris ["urn:saw"]} "lexical"]
                                       [#{:embedding} {:query-text "glue"} "embedding"]
                                       [#{:late-interaction} {:query-text "glue"} "late-interaction"]]]
        (let [result (o/search ctx graph (assoc request :signals signals))]
          (is (= :cognitect.anomalies/incorrect (category result)) label)
          (is (str/includes? (message result) label) (str "the rejection names " label)))))))

(deftest a-failing-signal-fails-the-search-unless-partial-results-are-chosen
  (h/with-context [ctx]
    (let [graph (workshop ctx)
          failing (fn [_] (throw (ex-info "the embedder is down" {})))
          request {:query-text "glue" :embed-query failing :embedding-model "m"}
          failed (o/search ctx graph request)]
      (is (some? (category failed)))
      (is (str/includes? (message failed) "embedding") "the failure names the signal")
      (is (str/includes? (message failed) "the embedder is down") "and its cause")
      (let [partial (o/search ctx graph (assoc request :on-signal-failure :partial))]
        (is (= ["urn:glue"] (mapv :uri (:results partial))) "the signals that succeeded still rank")
        (is (= :ok (get-in partial [:signals :lexical :status])))
        (is (= :failed (get-in partial [:signals :embedding :status])))
        (is (str/includes? (str (get-in partial [:signals :embedding :message])) "the embedder is down"))))))

(deftest unknown-search-options-are-rejected-by-name
  (h/with-context [ctx]
    (let [graph (workshop ctx)]
      (is (str/includes? (message (o/search ctx graph {:query-text "glue" :bogus 1})) "bogus"))
      (is (= :cognitect.anomalies/incorrect (category (o/search ctx graph {:query-text "glue" :signals #{:telepathy}}))))
      (is (= :cognitect.anomalies/incorrect (category (o/search ctx graph {:query-text "glue" :on-signal-failure :maybe})))))))

(deftest fusion-weights-take-effect
  (h/with-context [ctx]
    (let [graph (workshop ctx)
          request {:query-text "glue" :seed-uris ["urn:mallet"] :signals #{:lexical :graph}}
          top #(:uri (first (o/search ctx graph (assoc request :weights %))))]
      (is (= "urn:glue" (top {:lexical 5.0 :graph 1.0})))
      (is (= "urn:mallet" (top {:lexical 1.0 :graph 5.0}))))))

(deftest fusion-bm25-and-similarity-are-offered-alone
  (testing "fuse"
    (let [fused (o/fuse {:a [{:uri "x"} {:uri "y"}] :b [{:uri "y"} {:uri "z"}]} {:weights {:a 1.0 :b 2.0}})]
      (is (= ["y" "z" "x"] (mapv :uri fused)))
      (is (near? (+ (/ 1.0 62) (/ 2.0 61)) (:score (first fused))))
      (is (= {:a 2 :b 1} (:ranks (first fused))) "each item carries its rank in every list it appears in")
      (is (near? (/ 1.0 11) (:score (first (o/fuse {:a [{:uri "x"}]} {:k 10})))) "the constant is a choice")))
  (testing "bm25"
    (let [scores (o/bm25-scores [{:id "a" :text "red apple"} {:id "b" :text "green apple pie"} {:id "c" :text "pear"}] "apple pie")]
      (is (= ["b" "a"] (mapv :id scores)) "documents without a query term are not scored")
      (is (> (:score (first scores)) (:score (second scores))))))
  (testing "cosine similarity"
    (is (near? 1.0 (o/cosine-similarity [1.0 1.0] [2.0 2.0])))
    (is (near? 0.0 (o/cosine-similarity [1.0 0.0] [0.0 1.0])))
    (is (nil? (o/cosine-similarity [0.0 0.0] [1.0 1.0])) "a zero vector compares to nothing")
    (is (nil? (o/cosine-similarity [1.0] [1.0 1.0])) "nor do vectors of different lengths")))
