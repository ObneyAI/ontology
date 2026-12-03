(ns ai.obney.ontology.reranker-more-test
  "Edges of the reranker protocol beyond the orchestrator's tests."
  (:require [clojure.test :refer [deftest is]]
            [ai.obney.ontology.interface :as o]
            [ai.obney.ontology.reranker :as reranker]
            [ai.obney.ontology.support :as h]))

(defn- fixed [ranked]
  (reify reranker/Reranker
    (reranker-id [_] "fixed")
    (rerank [_ _ _] {:status :ok :ranked ranked})))

(defn- graph-with-tools [ctx]
  (let [graph (h/graph ctx)]
    (doseq [[uri label] [["urn:a" "saw blade"] ["urn:b" "saw handle"] ["urn:c" "saw tooth"] ["urn:d" "saw guide"]]]
      (h/ok! (o/create-concept! ctx graph {:uri uri :label label :description label})))
    graph))

(defn- uris [results] (mapv :uri results))

(deftest limit-applies-after-reranking
  (h/with-context [base]
    (let [ctx (assoc base :ontology/rerankers {:r (fixed [{:uri "urn:d" :score 1.0}])})
          graph (graph-with-tools ctx)
          results (o/search ctx graph {:query-text "saw" :signals #{:lexical} :rerank :r :limit 1})]
      (is (= ["urn:d"] (uris results)) "a candidate fused last leads when the reranker picks it"))))

(deftest a-ranked-uri-that-was-not-a-candidate-is-ignored
  (h/with-context [base]
    (let [ctx (assoc base :ontology/rerankers {:r (fixed [{:uri "urn:nowhere" :score 9.0} {:uri "urn:c" :score 1.0}])})
          graph (graph-with-tools ctx)
          request {:query-text "saw" :signals #{:lexical}}
          fused (uris (o/search ctx graph request))
          results (o/search ctx graph (assoc request :rerank :r))]
      (is (= (cons "urn:c" (remove #{"urn:c"} fused)) (uris results)))
      (is (= 4 (count results))))))

(deftest a-ranked-uri-beyond-the-depth-is-ignored
  (h/with-context [base]
    (let [ctx (assoc base :ontology/rerankers {:r (fixed [{:uri "urn:d" :score 1.0}])})
          graph (graph-with-tools ctx)
          request {:query-text "saw" :signals #{:lexical}}
          fused (uris (o/search ctx graph request))
          results (o/search ctx graph (assoc request :rerank :r :rerank-depth 2))]
      (is (= fused (uris results)) "urn:d was not among the two candidates the reranker saw")
      (is (not-any? :rerank-score results)))))

(deftest a-rerank-combines-with-fused-signals
  (h/with-context [base]
    (let [ctx (assoc base :ontology/rerankers {:r (fixed [{:uri "urn:b" :score 2.0}])})
          graph (graph-with-tools ctx)
          results (o/search ctx graph {:query-text "saw" :signals #{:lexical :graph} :seed-uris ["urn:a"]
                                       :rerank :r})]
      (is (= "urn:b" (:uri (first results))))
      (is (= 2.0 (:rerank-score (first results))))
      (is (= (remove #{"urn:b"} (uris (o/search ctx graph {:query-text "saw" :signals #{:lexical :graph} :seed-uris ["urn:a"]})))
             (rest (uris results)))
          "the rest follow in the fused order of the two signals"))))

(deftest malformed-entries-are-a-failed-rerank
  (h/with-context [base]
    (let [ctx (assoc base :ontology/rerankers {:r (fixed [{:uri "urn:a" :score "high"}])})
          graph (graph-with-tools ctx)
          failed (o/search ctx graph {:query-text "saw" :signals #{:lexical} :rerank :r})]
      (is (= :cognitect.anomalies/fault (:cognitect.anomalies/category failed)))
      (is (re-find #"\"r\"" (:cognitect.anomalies/message failed)) "the message names the reranker"))))

(deftest only-the-candidates-a-search-can-return-are-handed-on
  (h/with-context [base]
    (let [seen (atom [])
          r (reify reranker/Reranker
              (reranker-id [_] "spy")
              (rerank [_ _ candidates]
                (swap! seen conj (mapv :uri candidates))
                {:status :ok :ranked [{:uri (:uri (last candidates)) :score 1.0}]}))
          ctx (assoc base :ontology/rerankers {:r r})
          graph (graph-with-tools ctx)
          request {:query-text "saw" :signals #{:lexical}}
          fused (uris (o/search ctx graph request))
          results (o/search ctx graph (assoc request :rerank :r :rerank-depth 2 :limit 3))]
      (is (= 4 (count fused)))
      (is (= [(subvec fused 0 2)] @seen) "the reranker saw exactly the depth, though more matched")
      (is (= [(fused 1) (fused 0) (fused 2)] (uris results)) "the unranked follow in fused order up to :limit"))))
