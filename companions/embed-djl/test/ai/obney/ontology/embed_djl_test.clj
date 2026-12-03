(ns ai.obney.ontology.embed-djl-test
  "The embed-djl companion: a sentence-transformer text embedder for the core's Embedder protocol,
   batched and failing loudly. Derived from OptionalCompanions and DerivedIndexes."
  (:require [clojure.java.shell :as shell]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [ai.obney.ontology.embed-djl :as djl]
            [ai.obney.ontology.embedder :as embedder]
            [ai.obney.ontology.index-store :as index-store]
            [ai.obney.ontology.interface :as o]
            [ai.obney.grain.event-store-v3.interface :as es]))

(defn- recording-predictor
  "A fake batch prediction: each text's vector is [its length, its position in the whole input].
   `calls` receives every batch handed to it."
  [calls]
  (let [seen (atom 0)]
    (fn [texts]
      (swap! calls conj (vec texts))
      (mapv (fn [text] (float-array [(count text) (dec (swap! seen inc))])) texts))))

(defn- ok! [result]
  (when (:cognitect.anomalies/category result) (throw (ex-info "Fixture command failed" result)))
  result)

(defn- anomaly-category [e] (:cognitect.anomalies/category (ex-data e)))

(deftest a-batch-is-embedded-in-chunks-in-order
  (let [calls (atom [])
        e (djl/embedder {:batch-size 2 :predict-batch (recording-predictor calls)})
        vectors (embedder/embed-texts e ["a" "bb" "ccc" "dddd" "eeeee"])]
    (is (= [["a" "bb"] ["ccc" "dddd"] ["eeeee"]] @calls) "one prediction per chunk of the batch size")
    (is (= [[1.0 0.0] [2.0 1.0] [3.0 2.0] [4.0 3.0] [5.0 4.0]] vectors) "one vector per text, in order")
    (is (every? #(every? double? %) vectors) "as doubles")))

(deftest long-texts-are-capped-before-prediction
  (let [calls (atom [])
        e (djl/embedder {:max-chars 10 :predict-batch (recording-predictor calls)})]
    (embedder/embed-texts e [(apply str (repeat 50 "x")) "short"])
    (is (= [[(apply str (repeat 10 "x")) "short"]] @calls))))

(deftest a-model-failure-is-an-error-naming-the-model
  (let [calls (atom 0)
        e (djl/embedder {:model-id "fixture/broken-model"
                         :predict-batch (fn [_] (swap! calls inc) (throw (RuntimeException. "native engine failed")))})
        thrown (try (embedder/embed-texts e ["a" "b"]) nil (catch clojure.lang.ExceptionInfo x x))]
    (is (some? thrown) "the failure is thrown, never returned as missing or empty vectors")
    (is (= :cognitect.anomalies/fault (anomaly-category thrown)))
    (is (str/includes? (ex-message thrown) "fixture/broken-model"))
    (is (= 1 @calls) "no per-text retry substitutes for the failed batch")))

(deftest a-wrong-number-of-vectors-is-an-error
  (let [e (djl/embedder {:predict-batch (fn [texts] [(float-array [1.0])])})
        thrown (try (embedder/embed-texts e ["a" "b"]) nil (catch clojure.lang.ExceptionInfo x x))]
    (is (= :cognitect.anomalies/fault (some-> thrown anomaly-category)))))

(deftest the-model-id-names-the-model
  (is (= "sentence-transformers/all-MiniLM-L6-v2" djl/default-model-id))
  (is (= djl/default-model-id (embedder/model-id (djl/embedder))))
  (is (= "fixture/other" (embedder/model-id (djl/embedder {:model-id "fixture/other"}))))
  (testing "closing an embedder that never loaded its model does nothing"
    (is (nil? (.close ^java.lang.AutoCloseable (djl/embedder))))))

(deftest minilm-vectors-have-the-model-dimension-and-rank-by-meaning
  (with-open [e ^java.lang.AutoCloseable (djl/embedder)]
    (let [[saw handsaw glue :as vectors] (embedder/embed-texts e ["a saw for cutting wood" "a handsaw cuts timber" "glue bonds two surfaces"])]
      (is (= [384 384 384] (mapv count vectors)))
      (is (> (o/cosine-similarity saw handsaw) (o/cosine-similarity saw glue))))))

(deftest a-batch-matches-one-text-at-a-time
  (with-open [e ^java.lang.AutoCloseable (djl/embedder)]
    (let [texts ["a saw for cutting wood" "glue" "a metal pin hammered into a board to join it to another"]
          batched (embedder/embed-texts e texts)
          single (mapv #(first (embedder/embed-texts e [%])) texts)]
      (is (every? true? (map (fn [a b] (every? #(< (abs %) 1e-4) (map - a b))) batched single))))))

(deftest a-search-finds-concepts-by-meaning-through-the-companion
  (let [store (es/start {:conn {:type :in-memory} :event-pubsub nil :logger nil})]
    (try
      (with-open [e ^java.lang.AutoCloseable (djl/embedder)]
        (let [ctx {:event-store store
                   :tenant-id (random-uuid)
                   :ontology/store-id (random-uuid)
                   :ontology/index-store (index-store/directory-index-store
                                          (.toFile (java.nio.file.Files/createTempDirectory "embed-djl-" (make-array java.nio.file.attribute.FileAttribute 0))))
                   :ontology/indexes {:vectors {:kind :vector :fields [:label :description] :embedder e}}}
              graph (:ontology-id (ok! (o/create-ontology! ctx {:name "Tools" :scope :domain :base-uri "urn:tools:"})))]
          (doseq [[uri label description] [["urn:saw" "Saw" "A hand tool with a toothed blade for cutting wood"]
                                           ["urn:glue" "Glue" "An adhesive that bonds surfaces together"]
                                           ["urn:nail" "Nail" "A metal pin hammered into wood"]]]
            (ok! (o/create-concept! ctx graph {:uri uri :label label :description description})))
          (is (= "urn:glue" (:uri (first (o/search ctx graph {:query-text "a sticky substance for joining things" :signals #{:embedding}})))))))
      (finally (es/stop store)))))

(deftest the-core-library-carries-no-model-dependencies
  (let [classpath (fn [dir] (let [{:keys [exit out err]} (shell/sh "clojure" "-Spath" :dir dir)]
                              (is (zero? exit) err)
                              (str/lower-case out)))
        core (classpath "../..")
        companion (classpath ".")]
    (is (not (re-find #"djl|pytorch|onnx" core)) "a host using only the core resolves no model runtime")
    (is (re-find #"ai/djl" companion) "while the companion brings its own")))

(deftest closing-releases-the-model
  (let [e (djl/embedder)]
    (is (= 1 (count (embedder/embed-texts e ["a saw"]))) "the model loaded and embedded")
    (.close ^java.lang.AutoCloseable e)
    (let [thrown (try (embedder/embed-texts e ["a saw"]) nil (catch clojure.lang.ExceptionInfo x x))]
      (is (= :cognitect.anomalies/fault (some-> thrown ex-data :cognitect.anomalies/category))
          "a closed embedder no longer embeds"))))

(deftest a-failed-load-names-the-model-once
  (let [thrown (try (embedder/embed-texts (djl/embedder {:model-id "fixture/does-not-exist"}) ["a"]) nil
                    (catch clojure.lang.ExceptionInfo x x))]
    (is (= 1 (count (re-seq #"fixture/does-not-exist failed" (ex-message thrown))))
        "the fault is not wrapped in a second fault")))
