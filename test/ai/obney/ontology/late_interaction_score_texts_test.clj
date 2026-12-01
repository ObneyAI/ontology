(ns ai.obney.ontology.late-interaction-score-texts-test
  "score-texts scores texts against a query with any late-interaction model: the query is encoded
   once, the texts in one call, and each text scores as li/score does. Derived from
   LateInteractionIndexes."
  (:require [clojure.test :refer [deftest is testing]]
            [ai.obney.ontology.late-interaction :as li]))

(def ^:private text-rows
  {"a" [[0.9 0.1] [0.2 0.8]]
   "b" [[0.5 0.0] [0.0 0.5]]
   "c" [[1.0 0.0]]})

(defn- fake-model
  "A model over text-rows. calls records each protocol call; truncation, when given, rides on
   the query encoding."
  [calls truncation]
  (reify li/LateInteractionModel
    (model-id [_] "fake")
    (encode-documents [_ texts]
      (swap! calls update :documents (fnil conj []) (vec texts))
      (mapv (fn [t] [{:rows (mapv float-array (text-rows t))
                      :skip (boolean-array (count (text-rows t)))}])
            texts))
    (encode-query [_ text]
      (swap! calls update :queries (fnil conj []) text)
      (cond-> {:rows [(float-array [1.0 0.0]) (float-array [0.0 1.0])]}
        truncation (assoc :truncation truncation)))))

(deftest scores-equal-li-score-of-each-text-in-order
  (let [calls (atom {})
        model (fake-model calls nil)
        q {:rows [(float-array [1.0 0.0]) (float-array [0.0 1.0])]}
        expected (mapv (fn [t] (li/score q [{:rows (mapv float-array (text-rows t))
                                             :skip (boolean-array (count (text-rows t)))}]))
                       ["c" "a" "b"])
        {:keys [scores]} (li/score-texts model "query" ["c" "a" "b"])]
    (is (= expected scores))
    (is (every? double? scores))
    (is (= 3 (count scores)))))

(deftest one-query-encoding-and-one-document-encoding-per-call
  (let [calls (atom {})
        _ (li/score-texts (fake-model calls nil) "the query" ["a" "b" "c"])]
    (is (= ["the query"] (:queries @calls)))
    (is (= [["a" "b" "c"]] (:documents @calls)))))

(deftest the-truncation-report-passes-through-only-when-the-encoding-has-one
  (let [report {:query-token-count 40 :maximum-query-tokens 32
                :truncated? true :discarded-token-count 8}]
    (testing "present"
      (is (= report (:truncation (li/score-texts (fake-model (atom {}) report) "q" ["a"])))))
    (testing "absent"
      (is (not (contains? (li/score-texts (fake-model (atom {}) nil) "q" ["a"]) :truncation))))))

(deftest empty-texts-score-nothing-and-encode-no-documents
  (let [calls (atom {})
        result (li/score-texts (fake-model calls nil) "q" [])]
    (is (= [] (:scores result)))
    (is (= 0 (count (mapcat identity (:documents @calls)))))))
