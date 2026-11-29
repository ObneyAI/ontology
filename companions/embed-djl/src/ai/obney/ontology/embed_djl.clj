(ns ai.obney.ontology.embed-djl
  "An optional companion: a sentence-transformer text embedder for the core's Embedder protocol,
   through DJL with PyTorch (MiniLM by default). It embeds in batches and fails loudly: a failure
   in loading or prediction is thrown, never returned as a missing, empty or substitute vector."
  (:require [ai.obney.ontology.embedder :as embedder])
  (:import [ai.djl.huggingface.translator TextEmbeddingTranslatorFactory]
           [ai.djl.repository.zoo Criteria ZooModel]
           [java.util ArrayList]))

(def default-model-id
  "all-MiniLM-L6-v2 produces 384-dimension vectors."
  "sentence-transformers/all-MiniLM-L6-v2")

(def ^:private default-batch-size 64)

(def ^:private default-max-chars
  "MiniLM reads only its first 256 tokens, so this cap loses nothing; it prevents a padded-sequence
   overflow when one text is very long."
  8000)

(defn- fault
  [model-id message cause]
  (ex-info (str "Embedding model " model-id " failed: " message)
           {:cognitect.anomalies/category :cognitect.anomalies/fault
            :model-id model-id}
           cause))

(defn- own-fault?
  "True of a fault this companion already raised, which must not be wrapped again."
  [e]
  (let [data (ex-data e)]
    (and (= :cognitect.anomalies/fault (:cognitect.anomalies/category data))
         (contains? data :model-id))))

(defn- load-model
  ^ZooModel [model-id]
  (-> (Criteria/builder)
      (.setTypes String (Class/forName "[F"))
      (.optModelUrls (str "djl://ai.djl.huggingface.pytorch/" model-id))
      (.optEngine "PyTorch")
      (.optTranslatorFactory (TextEmbeddingTranslatorFactory.))
      (.build)
      (.loadModel)))

(defn- model-predict-batch
  "A prediction over a loaded model. A Predictor is not thread-safe, so each call opens its own."
  [^ZooModel model]
  (fn [texts]
    (with-open [predictor (.newPredictor model)]
      (.batchPredict predictor (ArrayList. ^java.util.Collection (vec texts))))))

(defn- cap [max-chars ^String text]
  (if (> (count text) max-chars) (subs text 0 max-chars) text))

(defn- to-doubles [vector]
  (mapv double (if (instance? (Class/forName "[F") vector) (seq ^floats vector) vector)))

(defn- predict-chunk
  [model-id predict-batch chunk]
  (let [vectors (try (vec (predict-batch chunk))
                     (catch Exception e
                       (throw (if (own-fault? e) e (fault model-id (or (ex-message e) (str (class e))) e)))))]
    (when-not (= (count chunk) (count vectors))
      (throw (fault model-id (str "predicted " (count vectors) " vectors for " (count chunk) " texts") nil)))
    (mapv to-doubles vectors)))

(defrecord DjlEmbedder [model-id batch-size max-chars predict-batch loaded]
  embedder/Embedder
  (model-id [_] model-id)
  (embed-texts [_ texts]
    (let [capped (mapv #(cap max-chars %) texts)]
      (into [] (mapcat #(predict-chunk model-id predict-batch %)) (partition-all batch-size capped))))
  java.lang.AutoCloseable
  (close [_]
    (when-let [model @loaded]
      (.close ^ZooModel model))
    nil))

(defn embedder
  "An Embedder (and AutoCloseable) over a sentence-transformer model. Options:
   :model-id       default `default-model-id`
   :batch-size     texts per prediction, default 64
   :max-chars      cap on each text before prediction, default 8000
   :predict-batch  (fn [texts] -> one float array or number sequence per text); when supplied no
                   model is ever loaded. By default a model is loaded lazily on first use and held
                   by this embedder until it is closed."
  ([] (embedder {}))
  ([{:keys [model-id batch-size max-chars predict-batch]
     :or {model-id default-model-id batch-size default-batch-size max-chars default-max-chars}}]
   (let [loaded (atom nil)
         model (delay (let [m (try (load-model model-id)
                                   (catch Exception e (throw (fault model-id (or (ex-message e) (str (class e))) e))))]
                        (reset! loaded m)
                        m))
         predict (or predict-batch (fn [texts] ((model-predict-batch @model) texts)))]
     (->DjlEmbedder model-id batch-size max-chars predict loaded))))
