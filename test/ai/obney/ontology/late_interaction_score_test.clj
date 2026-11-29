(ns ai.obney.ontology.late-interaction-score-test
  "The MaxSim of a late-interaction index, offered alone: an application scores a text's passages
   against a query in memory exactly as the index does. Derived from LateInteractionIndexes."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [ai.obney.ontology.index-store :as index-store]
            [ai.obney.ontology.interface :as o]
            [ai.obney.ontology.late-interaction :as li]
            [ai.obney.ontology.support :as h]))

(defn- passage [rows skipped]
  {:rows (mapv float-array rows)
   :skip (boolean-array (map #(contains? (set skipped) %) (range (count rows))))})

(defn- query [rows] {:rows (mapv float-array rows)})

(deftest the-maxsim-sums-each-query-rows-best-dot-over-the-best-passage
  (let [q (query [[1 0] [0 1]])
        weak (passage [[0.5 0] [0 0.5]] [])
        strong (passage [[0.9 0.1] [0.2 0.8]] [])]
    (testing "one passage: per query row the best dot, summed"
      (is (= (+ (double (float 0.9)) (double (float 0.8))) (li/score q [strong]))))
    (testing "several passages: the best passage's score"
      (is (= (li/score q [strong]) (li/score q [weak strong])))
      (is (= (li/score q [strong]) (li/score q [strong weak]))))))

(deftest skipped-positions-offer-zero-and-no-passages-score-zero
  (let [q (query [[1 0]])]
    (testing "a skipped position offers 0.0 instead of its dot"
      (is (= 0.0 (li/score q [(passage [[5 0]] [0])])))
      (is (= 0.0 (li/score q [(passage [[5 0] [-1 0]] [0])])) "the skipped 0.0 beats a negative dot"))
    (testing "an unskipped all-negative passage stays negative"
      (is (= -1.0 (li/score q [(passage [[-1 0]] [])]))))
    (testing "an empty passage scores 0.0, and so do no passages"
      (is (= 0.0 (li/score q [(passage [] [])])))
      (is (= 0.0 (li/score q []))))))

(deftest rows-of-another-dimension-are-a-fault
  (let [thrown (try (li/score (query [[1 0]]) [(passage [[1 0 0]] [])]) nil
                    (catch clojure.lang.ExceptionInfo e e))]
    (is (= :cognitect.anomalies/fault (some-> thrown ex-data :cognitect.anomalies/category)))))

(defn- vectors-model
  "Each word of a text is a row given by `vectors`; one passage per text."
  [vectors]
  (reify li/LateInteractionModel
    (model-id [_] "vectors")
    (encode-documents [_ texts]
      (mapv (fn [text]
              (let [ws (str/split text #"\s+")]
                [{:rows (mapv #(float-array (get vectors % [0 0])) ws)
                  :skip (boolean-array (map #(= "," %) ws))}]))
            texts))
    (encode-query [_ text]
      {:rows (mapv #(float-array (get vectors % [0 0])) (str/split text #"\s+"))})))

(deftest the-score-alone-equals-the-signals-own-score
  (h/with-context [base]
    (let [model (vectors-model {"saw" [1 0] "wood" [0.6 0.8] "glue" [0 1] "," [3 3] "cut" [0.8 0.6]})
          ctx (assoc base
                     :ontology/store-id (random-uuid)
                     :ontology/index-store (index-store/directory-index-store
                                            (.toFile (java.nio.file.Files/createTempDirectory
                                                      "ontology-li-score-" (make-array java.nio.file.attribute.FileAttribute 0))))
                     :ontology/indexes {:tokens {:kind :late-interaction :fields [:description] :model model}})
          graph (h/graph ctx)
          texts {"urn:a" "saw wood" "urn:b" "glue , wood" "urn:c" "cut glue"}]
      (doseq [[uri text] texts]
        (h/ok! (o/create-concept! ctx graph {:uri uri :label uri :description text})))
      (let [q "saw cut"
            hits (o/search ctx graph {:query-text q :signals #{:late-interaction} :limit 10})
            query-rows (li/encode-query model q)]
        (is (= 3 (count hits)))
        (doseq [{:keys [uri signal-scores]} hits]
          (is (= (get signal-scores :late-interaction)
                 (li/score query-rows (first (li/encode-documents model [(get texts uri)]))))
              uri))))))
