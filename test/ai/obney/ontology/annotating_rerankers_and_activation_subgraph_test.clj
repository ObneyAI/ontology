(ns ai.obney.ontology.annotating-rerankers-and-activation-subgraph-test
  "A reranker may annotate what it ranks and exclude candidates (RerankerProtocol); a subgraph
   may rank by spreading activation instead of depth (TypedTraversal)."
  (:require [clojure.test :refer [deftest is testing]]
            [ai.obney.ontology.interface :as o]
            [ai.obney.ontology.reranker :as reranker]
            [ai.obney.ontology.support :as h]))

(defn- category [result] (:cognitect.anomalies/category result))
(defn- uris [results] (mapv :uri results))

(defn- answering
  "A reranker that gives `answer-fn` the candidates and returns what it answers."
  [answer-fn]
  (reify reranker/Reranker
    (reranker-id [_] "judge")
    (rerank [_ _ candidates] (answer-fn candidates))))

(defn- graph-with-tools [ctx]
  (let [graph (h/graph ctx)]
    (doseq [[uri label] [["urn:a" "saw blade"] ["urn:b" "saw handle"] ["urn:c" "saw tooth"] ["urn:d" "glue pot"] ["urn:e" "saw guide"]]]
      (h/ok! (o/create-concept! ctx graph {:uri uri :label label :description label})))
    graph))

(def ^:private request {:query-text "saw" :signals #{:lexical} :rerank :judge})

(deftest a-reranker-annotates-what-it-ranks
  (h/with-context [base]
    (let [ctx (assoc base :ontology/rerankers
                     {:judge (answering (fn [candidates]
                                          (let [[first-c second-c] candidates]
                                            {:status :ok
                                             :ranked [{:uri (:uri second-c) :score 0.9
                                                       :annotations {:verdict :fits :reason "names the part"}}
                                                      {:uri (:uri first-c) :score 0.4}]})))})
          graph (graph-with-tools ctx)
          fused (uris (o/search ctx graph (dissoc request :rerank)))
          results (o/search ctx graph request)]
      (is (= [(second fused) (first fused)] (take 2 (uris results))))
      (is (= {:verdict :fits :reason "names the part"} (:rerank-annotations (first results)))
          "the annotations reach the result unchanged")
      (is (not (contains? (second results) :rerank-annotations)) "a ranked entry without annotations carries none")
      (is (not-any? #(contains? % :rerank-annotations) (drop 2 results)) "an unranked candidate carries none"))))

(deftest a-reranker-may-exclude-candidates
  (h/with-context [base]
    (let [ctx (assoc base :ontology/rerankers
                     {:judge (answering (fn [candidates]
                                          {:status :ok
                                           :ranked [{:uri (:uri (first candidates)) :score 1.0}]
                                           :excluded [(:uri (second candidates)) "urn:not-a-candidate"]}))})
          graph (graph-with-tools ctx)
          fused (uris (o/search ctx graph (dissoc request :rerank)))
          results (uris (o/search ctx graph request))]
      (is (= 4 (count fused)) "the fixture has four saw concepts")
      (is (not (some #{(second fused)} results)) "the excluded candidate leaves the results")
      (is (= (cons (first fused) (drop 2 fused)) results)
          "the ranked one leads; the rest keep their fused order; an excluded URI that was not a candidate is ignored"))))

(deftest a-malformed-annotation-or-exclusion-fails-the-rerank
  (doseq [[label answer] [["annotations that are not a map"
                           (fn [cs] {:status :ok :ranked [{:uri (:uri (first cs)) :score 1.0 :annotations "fits"}]})]
                          ["an exclusion that is not a collection"
                           (fn [cs] {:status :ok :ranked [] :excluded (:uri (first cs))})]
                          ["a candidate both ranked and excluded"
                           (fn [cs] {:status :ok :ranked [{:uri (:uri (first cs)) :score 1.0}] :excluded [(:uri (first cs))]})]]]
    (testing label
      (h/with-context [base]
        (let [ctx (assoc base :ontology/rerankers {:judge (answering answer)})
              graph (graph-with-tools ctx)
              failed (o/search ctx graph request)
              fused (uris (o/search ctx graph (dissoc request :rerank)))
              partial (o/search ctx graph (assoc request :on-signal-failure :partial))]
          (is (category failed) "the search fails")
          (is (re-find #"judge" (pr-str failed)) "naming the reranker")
          (is (= fused (uris (:results partial))) "a partial search keeps the fused order")
          (is (re-find #"(?i)fail" (pr-str (dissoc partial :results))) "and says the rerank failed"))))))

(deftest a-partial-search-carries-annotations-and-exclusions
  (h/with-context [base]
    (let [ctx (assoc base :ontology/rerankers
                     {:judge (answering (fn [cs] {:status :ok
                                                  :ranked [{:uri (:uri (first cs)) :score 1.0 :annotations {:verdict :fits}}]
                                                  :excluded [(:uri (last cs))]}))})
          graph (graph-with-tools ctx)
          fused (uris (o/search ctx graph (dissoc request :rerank)))
          {:keys [results]} (o/search ctx graph (assoc request :on-signal-failure :partial))]
      (is (= {:verdict :fits} (:rerank-annotations (first results))))
      (is (not (some #{(last fused)} (uris results)))))))

(defn- property! [ctx graph predicate] (h/ok! (o/register-predicate! ctx graph {:predicate predicate :policy {}})))
(defn- link! [ctx graph subject predicate object]
  (h/ok! (o/create-relationship! ctx {:source-ontology-id graph :source-uri subject :target-ontology-id graph
                                      :target-uri object :predicate predicate})))

(defn- network
  "A seed with three weak neighbours (skos:related, weight 0.7) and one strong one (a custom
   property, weight 1.0) that leads on to a concept two steps away."
  [ctx]
  (let [graph (h/graph ctx)]
    (property! ctx graph "net:feeds")
    (doseq [uri ["urn:seed" "urn:c1" "urn:d" "urn:r1" "urn:r2" "urn:r3"]]
      (h/ok! (o/create-concept! ctx graph (h/concept uri))))
    (doseq [r ["urn:r1" "urn:r2" "urn:r3"]] (link! ctx graph "urn:seed" "skos:related" r))
    (link! ctx graph "urn:seed" "net:feeds" "urn:c1")
    (link! ctx graph "urn:c1" "net:feeds" "urn:d")
    graph))

(deftest a-subgraph-ranked-by-activation-keeps-the-most-strongly-related
  (h/with-context [ctx]
    (let [graph (network ctx)
          by-depth (o/subgraph ctx graph {:seeds ["urn:seed"] :max-depth 2 :max-concepts 3})
          by-activation (o/subgraph ctx graph {:seeds ["urn:seed"] :max-depth 2 :max-concepts 3
                                              :rank :activation :decay 0.9})]
      (is (= ["urn:seed" "urn:c1" "urn:r1"] (uris (:concepts by-depth))) "by default the nearest are kept")
      (is (not-any? #(contains? % :score) (:concepts by-depth)) "and carry no score")
      (is (= ["urn:c1" "urn:seed" "urn:d"] (uris (:concepts by-activation)))
          "ranked by activation, the concept two strong steps away (0.9) outranks the weak neighbours (0.7); equal activations order by identity, as expand orders them")
      (is (= [100 100 90] (mapv #(Math/round (* 100.0 (double (:score %)))) (:concepts by-activation)))
          "each concept carries its activation")
      (is (= [1 0 2] (mapv :depth (:concepts by-activation))) "and its depth")
      (is (true? (:truncated? by-activation)))
      (is (= #{["urn:seed" "net:feeds" "urn:c1"] ["urn:c1" "net:feeds" "urn:d"]}
             (into #{} (map (juxt :source-uri :predicate :target-uri)) (:relationships by-activation)))
          "the relationships among the kept concepts"))))

(deftest activation-options-belong-to-activation-ranking
  (h/with-context [ctx]
    (let [graph (network ctx)]
      (is (= :cognitect.anomalies/incorrect (category (o/subgraph ctx graph {:seeds ["urn:seed"] :rank :bogus}))))
      (is (= :cognitect.anomalies/incorrect (category (o/subgraph ctx graph {:seeds ["urn:seed"] :decay 0.9})))
          "a decay without activation ranking is a mistake, not ignored")
      (is (= :cognitect.anomalies/incorrect (category (o/subgraph ctx graph {:seeds ["urn:seed"] :rank :activation :decay -1})))))))
