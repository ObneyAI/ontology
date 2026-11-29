(ns ai.obney.ontology.colbert-more-test
  "Behaviour of the colbert companion that the design states and the spec-derived tests leave
   open: errors, laziness, named directories and ties."
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [ai.obney.ontology.colbert :as colbert]
            [ai.obney.ontology.late-interaction :as li]
            [ai.obney.ontology.reranker :as reranker]))

(defn- temp-dir [prefix]
  (.toFile (java.nio.file.Files/createTempDirectory prefix (make-array java.nio.file.attribute.FileAttribute 0))))

(defn- thrown [f] (try (f) nil (catch clojure.lang.ExceptionInfo e e)))

(deftest a-java-error-propagates-unchanged
  (let [boom (AssertionError. "out of the model's hands")
        fetch (fn [_ _] (throw boom))]
    (with-open [enc ^java.lang.AutoCloseable (colbert/encoder {:cache-dir (temp-dir "colbert-error-") :fetch fetch})]
      (is (identical? boom (try (li/encode-query (colbert/model enc {}) "a query") nil
                                (catch Throwable t t)))))))

(deftest making-a-model-or-reranker-loads-nothing
  (let [fetched (atom 0)
        enc (colbert/encoder {:cache-dir (temp-dir "colbert-lazy-") :fetch (fn [_ _] (swap! fetched inc))})
        m (colbert/model enc {:maximum-query-tokens 64})
        r (colbert/reranker m {:id "colbert" :text :description})]
    (is (string? (li/model-id m)))
    (is (= "colbert" (reranker/reranker-id r)))
    (is (zero? @fetched) "nothing is downloaded until an encoding needs the files")))

(deftest the-files-of-a-named-directory-are-never-size-checked
  (with-open [warm ^java.lang.AutoCloseable (colbert/encoder {})]
    (li/encode-query (colbert/model warm {}) "fill the default cache, which this test links from"))
  (let [source (colbert/default-cache-dir)
        dir (temp-dir "colbert-unchecked-")
        fetched (atom 0)]
    (doseq [f (.listFiles source)]
      (if (= "config.json" (.getName f))
        (spit (io/file dir "config.json") (str (slurp f) "\n\n\n"))
        (java.nio.file.Files/createSymbolicLink (.toPath (io/file dir (.getName f))) (.toPath f)
                                                (make-array java.nio.file.attribute.FileAttribute 0))))
    (with-open [enc ^java.lang.AutoCloseable (colbert/encoder {:model-dir (str dir) :fetch (fn [_ _] (swap! fetched inc))})]
      (is (= 32 (count (:rows (li/encode-query (colbert/model enc {}) "a query"))))))
    (is (zero? @fetched))))

(defn- constant-model
  "Every text scores alike, so a ranking by it is all ties."
  [encoded]
  (reify li/LateInteractionModel
    (model-id [_] "constant")
    (encode-documents [_ texts] (mapv (fn [_] [{:rows [(float-array [1 0])] :skip (boolean-array [false])}]) texts))
    (encode-query [_ _] (swap! encoded inc) {:rows [(float-array [1 0])]})))

(deftest ties-keep-the-candidates-order
  (let [r (colbert/reranker (constant-model (atom 0)) {:id "tied" :text :description})
        candidates (mapv (fn [u] {:uri u :description (str "text " u)}) ["urn:c" "urn:a" "urn:d" "urn:b"])
        {:keys [status ranked]} (reranker/rerank r "query" candidates)]
    (is (= :ok status))
    (is (= ["urn:c" "urn:a" "urn:d" "urn:b"] (mapv :uri ranked)))))

(deftest no-candidate-with-text-encodes-nothing
  (let [encoded (atom 0)
        r (colbert/reranker (constant-model encoded) {:id "tied" :text :description})]
    (is (= {:status :ok :ranked []} (reranker/rerank r "query" [{:uri "urn:x"} {:uri "urn:y" :description ""}])))
    (is (= {:status :ok :ranked []} (reranker/rerank r "query" [])))
    (is (zero? @encoded))))

(deftest a-reranker-of-the-wrong-shape-is-rejected
  (let [m (constant-model (atom 0))]
    (doseq [opts [{:id "" :text :description} {:id nil :text :description} {:id 3 :text :description} {:id "ok"} {:id "ok" :text "no"}]]
      (testing (pr-str opts)
        (is (= :cognitect.anomalies/incorrect
               (some-> (thrown #(colbert/reranker m opts)) ex-data :cognitect.anomalies/category)))))))

(deftest a-text-function-may-read-attributes-and-a-failing-model-is-thrown
  (let [failing (reify li/LateInteractionModel
                  (model-id [_] "failing")
                  (encode-documents [_ _] (throw (ex-info "model down" {})))
                  (encode-query [_ _] {:rows [(float-array [1 0])]}))
        r (colbert/reranker failing {:id "r" :text #(get-in % [:attributes :body])})]
    (is (= "model down" (ex-message (thrown #(reranker/rerank r "q" [{:uri "u" :attributes {:body "text"}}])))))
    (is (= [] (:ranked (reranker/rerank r "q" [{:uri "u" :attributes {}}]))) "no text, no model call")))
