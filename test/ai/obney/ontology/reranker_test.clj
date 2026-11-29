(ns ai.obney.ontology.reranker-test
  "A host-supplied reranker reorders a search's fused candidates, with a status for every call.
   Derived from RerankerProtocol."
  (:require [clojure.test :refer [deftest is testing]]
            [ai.obney.ontology.interface :as o]
            [ai.obney.ontology.reranker :as reranker]
            [ai.obney.ontology.support :as h]))

(defn- recording-reranker
  "Ranks candidates in reverse of the order it receives them, scoring by position. `seen`
   receives each call's query and candidate URIs."
  [seen]
  (reify reranker/Reranker
    (reranker-id [_] "reverse")
    (rerank [_ query candidates]
      (swap! seen conj {:query query :uris (mapv :uri candidates)})
      {:status :ok
       :ranked (vec (map-indexed (fn [i c] {:uri (:uri c) :score (double (- (count candidates) i))})
                                 (reverse candidates)))})))

(defn- failing [result]
  (reify reranker/Reranker
    (reranker-id [_] "failing")
    (rerank [_ _ _] (if (instance? Throwable result) (throw result) result))))

(defn- graph-with-tools [ctx]
  (let [graph (h/graph ctx)]
    (doseq [[uri label] [["urn:a" "saw blade"] ["urn:b" "saw handle"] ["urn:c" "saw tooth"] ["urn:d" "glue pot"] ["urn:e" "saw guide"]]]
      (h/ok! (o/create-concept! ctx graph {:uri uri :label label :description label})))
    graph))

(defn- uris [results] (mapv :uri results))

(deftest a-reranker-reorders-the-fused-top-candidates
  (h/with-context [base]
    (let [seen (atom [])
          ctx (assoc base :ontology/rerankers {:reverse (recording-reranker seen)})
          graph (graph-with-tools ctx)
          request {:query-text "saw" :signals #{:lexical} :limit 10}
          fused (uris (o/search ctx graph request))
          reranked (o/search ctx graph (assoc request :rerank :reverse :rerank-depth 3))]
      (is (= 4 (count fused)) "the fixture has four saw concepts")
      (is (= [{:query "saw" :uris (subvec fused 0 3)}] @seen) "the reranker saw the query and the top three")
      (is (= (concat (reverse (subvec fused 0 3)) (subvec fused 3)) (uris reranked))
          "its order leads, and the candidates beyond the depth follow in fused order")
      (is (= [3.0 2.0 1.0] (mapv :rerank-score (take 3 reranked))) "each ranked result carries the reranker's score")
      (is (every? :score reranked) "and keeps its fused score"))))

(deftest candidates-the-reranker-leaves-out-keep-their-fused-order
  (h/with-context [base]
    (let [ctx (assoc base :ontology/rerankers
                     {:pick (reify reranker/Reranker
                              (reranker-id [_] "pick")
                              (rerank [_ _ candidates] {:status :ok :ranked [{:uri (:uri (last candidates)) :score 1.0}]}))})
          graph (graph-with-tools ctx)
          request {:query-text "saw" :signals #{:lexical}}
          fused (uris (o/search ctx graph request))
          reranked (uris (o/search ctx graph (assoc request :rerank :pick)))]
      (is (= (cons (last fused) (butlast fused)) reranked) "nothing is dropped"))))

(deftest a-failed-rerank-fails-the-search-unless-partial-results-are-chosen
  (doseq [[label r] [["a reported failure" (failing {:status :failed :message "the judge timed out"})]
                     ["a thrown exception" (failing (ex-info "the judge timed out" {}))]
                     ["an answer that is not a status" (failing {:ranked "nonsense"})]]]
    (testing label
      (h/with-context [base]
        (let [ctx (assoc base :ontology/rerankers {:judge r})
              graph (graph-with-tools ctx)
              request {:query-text "saw" :signals #{:lexical} :rerank :judge}
              fused (uris (o/search ctx graph (dissoc request :rerank)))
              failed (o/search ctx graph request)
              partial (o/search ctx graph (assoc request :on-signal-failure :partial))]
          (is (= :cognitect.anomalies/fault (:cognitect.anomalies/category failed)))
          (is (re-find #"rerank" (str (:cognitect.anomalies/message failed))))
          (is (= fused (uris (:results partial))) "the fused order stands")
          (is (= :failed (get-in partial [:rerank :status])))
          (is (string? (get-in partial [:rerank :message]))))))))

(deftest a-partial-search-reports-a-successful-rerank
  (h/with-context [base]
    (let [ctx (assoc base :ontology/rerankers {:reverse (recording-reranker (atom []))})
          graph (graph-with-tools ctx)
          partial (o/search ctx graph {:query-text "saw" :signals #{:lexical} :rerank :reverse :on-signal-failure :partial})]
      (is (= {:status :ok} (:rerank partial)))
      (is (= :ok (get-in partial [:signals :lexical :status]))))))

(deftest a-rerank-needs-a-defined-reranker-and-a-positive-depth
  (h/with-context [base]
    (let [ctx (assoc base :ontology/rerankers {:reverse (recording-reranker (atom []))})
          graph (graph-with-tools ctx)]
      (is (= :cognitect.anomalies/incorrect (:cognitect.anomalies/category (o/search ctx graph {:query-text "saw" :rerank :missing}))))
      (is (= :cognitect.anomalies/incorrect (:cognitect.anomalies/category (o/search ctx graph {:query-text "saw" :rerank :reverse :rerank-depth 0}))))
      (is (= :cognitect.anomalies/incorrect (:cognitect.anomalies/category (o/search ctx graph {:query-text "saw" :rerank-depth 3})))
          "a depth without a reranker is a mistake, not ignored"))))

(deftest no-reranker-runs-unless-the-search-names-one
  (h/with-context [base]
    (let [seen (atom [])
          ctx (assoc base :ontology/rerankers {:reverse (recording-reranker seen)})
          graph (graph-with-tools ctx)]
      (o/search ctx graph {:query-text "saw" :signals #{:lexical}})
      (is (empty? @seen)))))
