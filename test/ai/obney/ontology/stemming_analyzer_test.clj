(ns ai.obney.ontology.stemming-analyzer-test
  "A search may name a text analyzer for its keyword and BM25 signals. The stemming analyzer
   reduces document and query tokens alike, so word forms match. Without an analyzer, tokens
   match as before. Derived from WordFormsMatchWithAStemmingAnalyzer."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [ai.obney.ontology.interface :as o]
            [ai.obney.ontology.support :as h]))

(defn- occupations!
  "Occupations whose labels and descriptions carry several forms of one word."
  [ctx]
  (let [oid (h/graph ctx)]
    (doseq [[name label description] [["nurse" "Nurse" "cares for patients"]
                                      ["nurses" "Nurses" "a group of professionals"]
                                      ["nursing" "Nursing" "the practice of care"]
                                      ["hospital" "Hospital" "an institution that employs nurses"]
                                      ["carpenter" "Carpenter" "builds wooden frames"]
                                      ["mason" "Mason" "lays stone and brick"]]]
      (h/ok! (o/create-concept! ctx oid {:uri (str "urn:fixture:" name) :label label :description description :scope :domain})))
    oid))

(defn- found
  "The short names of the concepts a lexical search finds."
  [ctx oid request]
  (->> (h/ok! (o/search ctx oid (merge {:signals #{:lexical} :limit 20} request)))
       (map #(str/replace (:uri %) "urn:fixture:" ""))
       sort vec))

(deftest without-an-analyzer-only-the-exact-token-matches
  (h/with-context [ctx]
    (let [oid (occupations! ctx)]
      (is (= ["nurse"] (found ctx oid {:query-text "nurse"})))
      (is (= ["nurse"] (found ctx oid {:query-text "nurse" :lexical-method :bm25})))
      (is (= (found ctx oid {:query-text "nurse"}) (found ctx oid {:query-text "nurse" :analyzer nil})) "nil names no analyzer")
      (is (= (o/search ctx oid {:query-text "nurse" :signals #{:lexical}})
             (o/search ctx oid {:query-text "nurse" :signals #{:lexical} :analyzer nil}))))))

(deftest the-stemming-analyzer-matches-word-forms-under-keyword-overlap
  (h/with-context [ctx]
    (let [oid (occupations! ctx)]
      (is (= ["hospital" "nurse" "nurses" "nursing"] (found ctx oid {:query-text "nurse" :analyzer :stemming}))
          "Nurses and Nursing, and a description that says nurses")
      (is (= ["hospital" "nurse" "nurses" "nursing"] (found ctx oid {:query-text "nursing" :analyzer :stemming}))
          "the query is reduced as the documents are")
      (is (= ["mason"] (found ctx oid {:query-text "masons" :analyzer :stemming})))
      (is (= ["carpenter"] (found ctx oid {:query-text "frames" :analyzer :stemming})) "a word that is its own stem"))))

(deftest the-stemming-analyzer-matches-word-forms-under-bm25
  (h/with-context [ctx]
    (let [oid (occupations! ctx)
          request {:query-text "nurse" :lexical-method :bm25 :analyzer :stemming}]
      (is (= ["hospital" "nurse" "nurses" "nursing"] (found ctx oid request)))
      (let [results (h/ok! (o/search ctx oid (assoc request :signals #{:lexical})))]
        (is (every? pos? (map #(get-in % [:signal-scores :lexical]) results)))
        (is (= "urn:fixture:nurse" (:uri (first results))) "the exact word still ranks first")))))

(deftest an-unknown-analyzer-is-refused-by-name
  (h/with-context [ctx]
    (let [oid (occupations! ctx)
          refused (o/search ctx oid {:query-text "nurse" :analyzer :porter})]
      (is (h/anomaly? refused))
      (is (str/includes? (str (:cognitect.anomalies/message refused)) ":porter"))
      (is (h/anomaly? (o/search ctx oid {:query-text "nurse" :analyzer "stemming"})) "a name is a keyword"))))
