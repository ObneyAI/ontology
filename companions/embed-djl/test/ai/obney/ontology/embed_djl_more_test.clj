(ns ai.obney.ontology.embed-djl-more-test
  "Behaviour the design states that the spec-derived tests do not pin."
  (:require [clojure.test :refer [deftest is]]
            [ai.obney.ontology.embed-djl :as djl]
            [ai.obney.ontology.embedder :as embedder]))

(deftest a-java-error-propagates-unchanged
  (let [boom (StackOverflowError. "native")
        e (djl/embedder {:predict-batch (fn [_] (throw boom))})
        thrown (try (embedder/embed-texts e ["a"]) nil (catch Throwable t t))]
    (is (identical? boom thrown))))

(deftest an-injected-predictor-never-loads-a-model
  (let [e (djl/embedder {:model-id "fixture/does-not-exist" :predict-batch (fn [texts] (mapv (fn [_] [1 2]) texts))})]
    (is (= [[1.0 2.0]] (embedder/embed-texts e ["a"])) "number sequences are accepted")
    (is (nil? (.close ^java.lang.AutoCloseable e)))))

(deftest a-model-that-cannot-load-is-an-error-naming-the-model
  (let [e (djl/embedder {:model-id "fixture/does-not-exist"})
        thrown (try (embedder/embed-texts e ["a"]) nil (catch clojure.lang.ExceptionInfo x x))]
    (is (= :cognitect.anomalies/fault (:cognitect.anomalies/category (ex-data thrown))))
    (is (= "fixture/does-not-exist" (:model-id (ex-data thrown))))
    (is (some? (ex-cause thrown)) "the original failure is the cause")
    (is (nil? (.close ^java.lang.AutoCloseable e)) "closing after a failed load does nothing")))

(deftest no-texts-embed-to-no-vectors-without-predicting
  (let [calls (atom 0)
        e (djl/embedder {:predict-batch (fn [_] (swap! calls inc) [])})]
    (is (= [] (embedder/embed-texts e [])))
    (is (zero? @calls))))
