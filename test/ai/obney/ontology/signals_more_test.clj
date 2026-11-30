(ns ai.obney.ontology.signals-more-test
  "Further behaviour of search signals, partial results and the public fusion helpers:
   SignalSelection, SignalFailureIsLoud and SearchValidityAndDeterminism."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [ai.obney.ontology.interface :as o]
            [ai.obney.ontology.support :as h]))

(defn- category [result] (:cognitect.anomalies/category result))
(defn- message [result] (str (:cognitect.anomalies/message result)))

(defn- orchard
  "A small fruit hierarchy in a domain with no relation to any application."
  [ctx]
  (let [graph (h/graph ctx)]
    (doseq [[uri label description] [["urn:fruit" "Fruit" "Edible plant produce"]
                                     ["urn:apple" "Apple" "A red or green fruit"]
                                     ["urn:pear" "Pear" "A sweet fruit"]
                                     ["urn:pie" "Pie" "A baked apple dish"]]]
      (h/ok! (o/create-concept! ctx graph {:uri uri :label label :description description})))
    (doseq [child ["urn:apple" "urn:pear"]]
      (h/ok! (o/update-concept! ctx graph (:concept-id (o/get-concept-by-uri ctx graph child))
                                {:changes {:broader ["urn:fruit"]}})))
    graph))

(deftest partial-results-report-every-signal-ok-when-all-succeed
  (h/with-context [ctx]
    (let [graph (orchard ctx)
          result (o/search ctx graph {:query-text "apple" :seed-uris ["urn:apple"] :on-signal-failure :partial})]
      (is (= {:lexical :ok :graph :ok} (update-vals (:signals result) :status)))
      (is (every? #(nil? (:message %)) (vals (:signals result))))
      (is (= (mapv :uri (o/search ctx graph {:query-text "apple" :seed-uris ["urn:apple"]}))
             (mapv :uri (:results result))) "the same ranking as a search that does not ask for partial results"))))

(deftest a-search-asking-only-for-late-interaction-is-rejected
  (h/with-context [ctx]
    (let [graph (orchard ctx)
          result (o/search ctx graph {:query-text "apple" :signals #{:late-interaction}})]
      (is (= :cognitect.anomalies/incorrect (category result)))
      (is (str/includes? (message result) "late-interaction"))
      (is (= :cognitect.anomalies/incorrect
             (category (o/search ctx graph {:query-text "apple" :signals #{:lexical :late-interaction}})))
          "nor is it silently dropped beside a signal that can be served"))))

(deftest search-bm25-equals-bm25-scores-on-the-same-texts
  (h/with-context [ctx]
    (let [graph (orchard ctx)
          concepts (o/get-concepts ctx {:ontology-id graph})
          documents (mapv (fn [{:keys [uri label description]}] {:id uri :text (str label " " description)}) concepts)
          expected (o/bm25-scores documents "apple fruit")
          actual (o/search ctx graph {:query-text "apple fruit" :lexical-method :bm25 :signals #{:lexical} :limit 100})]
      (is (= (mapv :id expected) (mapv :uri actual)))
      (is (every? true? (map #(< (Math/abs (- (:score %1) (:score %2))) 1e-12)
                             (o/fuse {:lexical (mapv (fn [{:keys [id]}] {:uri id}) expected)} {})
                             actual))
          "one signal ranks by that signal, scored by its reciprocal rank"))))

(deftest a-zero-weight-drops-that-lists-influence
  (let [lists {:a [{:uri "x"} {:uri "y"}] :b [{:uri "y"} {:uri "z"}]}
        fused (o/fuse lists {:weights {:a 0.0 :b 1.0}})
        only-b (o/fuse (select-keys lists [:b]) {})]
    (is (= (mapv :uri only-b) (mapv :uri (remove #(zero? (:score %)) fused))))
    (is (= ["y" "z"] (mapv :uri (remove #(zero? (:score %)) fused))))
    (is (= 0.0 (:score (first (filter #(= "x" (:uri %)) fused)))) "an item only in the silenced list scores nothing")))

(deftest a-vector-indexs-embedder-is-called-only-for-a-served-embedding-signal
  (h/with-context [base]
    (let [calls (atom 0)
          ctx (h/with-vector-index base {} :embedder (h/counting-embedder calls [1.0 0.0]) :fields [:label])
          graph (orchard ctx)]
      (is (vector? (o/search ctx graph {:query-text "apple" :signals #{:lexical}})))
      (is (zero? @calls) "a search that does not select the embedding signal never calls the embedder")
      (is (vector? (o/search ctx graph {:seed-uris ["urn:apple"]})))
      (is (zero? @calls) "without query text the embedding signal is not served, so the embedder is not called")
      (is (= :cognitect.anomalies/incorrect
             (category (o/search ctx graph {:seed-uris ["urn:apple"] :signals #{:embedding}}))))
      (is (zero? @calls)))))

(deftest a-throwing-embedding-provider-fails-the-search-naming-signal-and-cause
  (h/with-context [base]
    (let [ctx (h/with-vector-index base {} :embedder (h/failing-embedder (ex-info "provider offline" {})))
          graph (orchard ctx)
          request {:query-text "apple"}
          failed (o/search ctx graph request)
          partial (o/search ctx graph (assoc request :on-signal-failure :partial))]
      (is (= :cognitect.anomalies/fault (category failed)))
      (is (= :embedding (:signal failed)))
      (is (str/includes? (message failed) "embedding"))
      (is (str/includes? (message failed) "provider offline"))
      (is (= ["urn:apple" "urn:pie"] (mapv :uri (:results partial))) "the lexical signal still ranks")
      (is (= {:lexical :ok :embedding :failed} (update-vals (:signals partial) :status)))
      (is (str/includes? (get-in partial [:signals :embedding :message]) "provider offline")))))

(deftest a-concept-reached-by-two-signals-appears-once-with-the-summed-score
  (h/with-context [ctx]
    (let [graph (orchard ctx)
          results (o/search ctx graph {:query-text "apple" :seed-uris ["urn:apple"]})
          uris (mapv :uri results)
          lexical-rank (inc (.indexOf ^java.util.List (mapv :uri (o/search ctx graph {:query-text "apple" :signals #{:lexical}})) "urn:apple"))]
      (is (= (count uris) (count (distinct uris))) "no concept is listed twice")
      (is (= "urn:apple" (first uris)))
      (is (< (Math/abs (- (:score (first results)) (+ (/ 1.0 (+ 60 lexical-rank)) (/ 1.0 61)))) 1e-12)
          "the score sums the reciprocal ranks of both signals"))))
