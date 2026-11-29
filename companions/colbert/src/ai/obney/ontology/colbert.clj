(ns ai.obney.ontology.colbert
  "An optional companion: a ColBERT late-interaction model for the core's LateInteractionModel
   protocol, and a reranker built on it, through DJL with OnnxRuntime. The model reproduces the
   reference ColBERT implementation on its checkpoint (answerai-colbert-small-v1 by default). A
   failure in loading or encoding is thrown, never returned as a missing, empty or substitute
   result."
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [ai.obney.ontology.late-interaction :as li]
            [ai.obney.ontology.reranker :as reranker])
  (:import [ai.djl.huggingface.tokenizers HuggingFaceTokenizer]
           [ai.djl.huggingface.tokenizers.jni CharSpan]
           [ai.djl.inference Predictor]
           [ai.djl.ndarray NDArray NDList NDManager]
           [ai.djl.ndarray.types Shape]
           [ai.djl.repository.zoo Criteria ZooModel]
           [ai.onnxruntime OrtEnvironment OrtSession$SessionOptions]
           [java.nio.file Paths]))

(set! *warn-on-reflection* true)

;; --- Model files ---

(def default-checkpoint
  "The checkpoint whose files are downloaded and size-verified."
  "answerdotai/answerai-colbert-small-v1")

(def ^:private cache-name "answerai-colbert-small-v1")

(def ^:private artifact-sizes
  "File name -> pinned byte size, from the checkpoint's repository."
  {"model.onnx"              133298178
   "tokenizer.json"          711396
   "config.json"             702
   "tokenizer_config.json"   1242
   "special_tokens_map.json" 695
   "artifact.metadata"       2219
   "onnx_config.json"        767})

(def ^:private required-files (vec (sort (keys artifact-sizes))))

(defn default-cache-dir
  "The directory the default checkpoint's files are downloaded into."
  ^java.io.File []
  (io/file (System/getProperty "user.home") ".cache" "ai.obney.ontology" "colbert" cache-name))

(defn- http-fetch!
  "The real download: stream url into dest through a sibling .part file, then move it atomically
   into place, so a crashed download never leaves a plausible but truncated file at dest."
  [url ^java.io.File dest]
  (io/make-parents dest)
  (let [tmp (io/file (.getParentFile dest) (str (.getName dest) ".part"))]
    (try
      (with-open [in (io/input-stream (java.net.URL. ^String url))]
        (io/copy in tmp))
      (java.nio.file.Files/move
       (.toPath tmp) (.toPath dest)
       ^"[Ljava.nio.file.CopyOption;" (into-array java.nio.file.CopyOption
                                                  [java.nio.file.StandardCopyOption/REPLACE_EXISTING]))
      (finally
        (when (.exists tmp) (.delete tmp))))))

;; --- Faults ---

(defn- fault
  "A fault of this companion, naming the checkpoint once. It carries the anomaly category, so it
   is never wrapped again."
  ([checkpoint message data] (fault checkpoint message data nil))
  ([checkpoint message data cause]
   (ex-info (str "ColBERT checkpoint " checkpoint " failed: " message)
            (assoc data :cognitect.anomalies/category :cognitect.anomalies/fault :checkpoint checkpoint)
            cause)))

(defn- incorrect [message data]
  (ex-info message (assoc data :cognitect.anomalies/category :cognitect.anomalies/incorrect)))

(defn- own?
  "True of an error this companion already raised, which must not be wrapped again."
  [e]
  (some? (:cognitect.anomalies/category (ex-data e))))

(defn- file-size ^long [^java.io.File f]
  (if (.exists f) (.length f) -1))

(defn- verify-size! [checkpoint ^java.io.File f file-name]
  (let [expected (long (get artifact-sizes file-name))
        actual (file-size f)]
    (when (not= expected actual)
      (throw (fault checkpoint
                    (str file-name " expected " expected " bytes, got " (if (neg? actual) "MISSING" actual))
                    {:file file-name
                     :path (.getAbsolutePath f)
                     :expected-bytes expected
                     :actual-bytes (when-not (neg? actual) actual)})))))

(defn- named-dir
  "The directory the host named: every required file must exist. Sizes are not checked."
  ^java.io.File [checkpoint model-dir]
  (let [dir (io/file model-dir)
        missing (vec (remove #(.exists (io/file dir ^String %)) required-files))]
    (when (seq missing)
      (throw (fault checkpoint
                    (str (.getAbsolutePath dir) " is missing model files: " (str/join ", " missing))
                    {:missing missing :model-dir (.getAbsolutePath dir)})))
    dir))

(defn- cached-dir
  "The cache directory, each required file of the right size: those missing or of another size
   are fetched, then verified."
  ^java.io.File [checkpoint cache-dir fetch]
  (let [dir (io/file cache-dir)
        stale (filterv #(not= (long (get artifact-sizes %)) (file-size (io/file dir ^String %))) required-files)]
    (when (seq stale)
      (.mkdirs dir)
      (doseq [file-name stale
              :let [dest (io/file dir ^String file-name)]]
        (fetch (str "https://huggingface.co/" checkpoint "/resolve/main/" file-name) dest)
        (verify-size! checkpoint dest file-name)))
    dir))

;; --- Tokenizer and constants ---

(defn- read-json [^java.io.File dir file-name & {:keys [key-fn]}]
  (json/read-str (slurp (io/file dir ^String file-name)) :key-fn (or key-fn identity)))

(defn- load-tokenizer
  "A tokenizer of the directory: optionally with special tokens, never truncating or padding."
  ^HuggingFaceTokenizer [^java.io.File dir special-tokens?]
  (let [^java.util.Map opts {"addSpecialTokens" (str (boolean special-tokens?))
                             "truncation" "false"
                             "padding" "false"}]
    (HuggingFaceTokenizer/newInstance
     (Paths/get (.getPath dir) (into-array String ["tokenizer.json"]))
     opts)))

(defn- encode-ids
  "Token ids (a vector of longs) of text under the plain tokenizer."
  [^HuggingFaceTokenizer tokenizer ^String text]
  (vec (.getIds (.encode tokenizer text))))

(defn- cross-check! [checkpoint claim ok? data]
  (when-not ok?
    (throw (fault checkpoint (str "model files are inconsistent: " claim) data))))

(defn- load-consts
  "Read and cross-check every constant from the checkpoint's own files."
  [checkpoint ^java.io.File dir tokenizer]
  (let [artifact (read-json dir "artifact.metadata" :key-fn keyword)
        onnx-cfg (read-json dir "onnx_config.json" :key-fn keyword)
        bert-cfg (read-json dir "config.json" :key-fn keyword)
        vocab (get-in (read-json dir "tokenizer.json") ["model" "vocab"])
        empty-enc (with-open [special (load-tokenizer dir true)]
                    (vec (.getIds (.encode special ""))))
        [cls sep] empty-enc
        [mask] (encode-ids tokenizer "[MASK]")
        [pad] (encode-ids tokenizer "[PAD]")
        q-name (:query_token_id artifact)
        d-name (:doc_token_id artifact)
        q-marker (get vocab q-name)
        d-marker (get vocab d-name)
        query-maxlen (:query_maxlen artifact)
        doc-maxlen (:doc_maxlen artifact)
        max-positions (:max_position_embeddings bert-cfg)
        mask-punctuation? (boolean (:mask_punctuation artifact))
        skiplist-words (:skiplist_words onnx-cfg)
        check! (partial cross-check! checkpoint)]
    (check! "encoding \"\" with special tokens must yield exactly [CLS SEP]"
            (= 2 (count empty-enc)) {:empty-encoding empty-enc})
    (check! "[MASK] must be a single added token matching onnx_config mask_token_id"
            (and (some? mask) (= mask (:mask_token_id onnx-cfg)))
            {:mask mask :onnx-config-mask (:mask_token_id onnx-cfg)})
    (check! "query marker id (vocab lookup) must match onnx_config query_prefix_id"
            (and (some? q-marker) (= q-marker (:query_prefix_id onnx-cfg)))
            {:name q-name :vocab-id q-marker :onnx-config-id (:query_prefix_id onnx-cfg)})
    (check! "doc marker id (vocab lookup) must match onnx_config document_prefix_id"
            (and (some? d-marker) (= d-marker (:document_prefix_id onnx-cfg)))
            {:name d-name :vocab-id d-marker :onnx-config-id (:document_prefix_id onnx-cfg)})
    (check! "query_maxlen must match onnx_config query_length"
            (and (pos-int? query-maxlen) (= query-maxlen (:query_length onnx-cfg)))
            {:artifact query-maxlen :onnx-config (:query_length onnx-cfg)})
    (check! "doc_maxlen must match onnx_config document_length"
            (and (pos-int? doc-maxlen) (= doc-maxlen (:document_length onnx-cfg)))
            {:artifact doc-maxlen :onnx-config (:document_length onnx-cfg)})
    (check! "[PAD] must resolve to a single added token" (some? pad) {:pad pad})
    (check! "max_position_embeddings must bound BOTH maxlens"
            (and (pos-int? max-positions) (>= max-positions query-maxlen) (>= max-positions doc-maxlen))
            {:max-position-embeddings max-positions :query-maxlen query-maxlen :doc-maxlen doc-maxlen})
    (check! "mask_punctuation=true requires a non-empty skiplist_words"
            (or (not mask-punctuation?) (seq skiplist-words))
            {:mask-punctuation? mask-punctuation? :skiplist-words skiplist-words})
    {:cls cls :sep sep :mask mask :pad pad
     :q-marker q-marker :d-marker d-marker
     :query-maxlen query-maxlen :doc-maxlen doc-maxlen
     :max-position-embeddings max-positions
     :skiplist (if mask-punctuation?
                 (set (mapcat #(encode-ids tokenizer %) skiplist-words))
                 #{})}))

;; --- ONNX model ---

(def ^:private expected-input-names #{"input_ids" "attention_mask" "token_type_ids"})

(defn- load-onnx-model
  ^ZooModel [^java.io.File dir]
  (-> (Criteria/builder)
      (.setTypes NDList NDList)
      (.optModelPath (Paths/get (.getPath dir) (into-array String ["model.onnx"])))
      (.optEngine "OnnxRuntime")
      (.build)
      (.loadModel)))

(defn- graph-input-names
  "The ONNX graph's input names in declared order, by raw OnnxRuntime introspection. It must run
   after a DJL model load: raw OrtEnvironment access before DJL's engine initialises makes the
   engine's own initialisation throw."
  [^java.io.File dir]
  (let [env (OrtEnvironment/getEnvironment)]
    (with-open [session (.createSession env (.getPath (io/file dir "model.onnx")) (OrtSession$SessionOptions.))]
      (vec (.getInputNames session)))))

;; --- Encoder ---

(defn- resolve-dir
  [{:keys [checkpoint model-dir cache-dir fetch]}]
  (if model-dir
    (named-dir checkpoint model-dir)
    (cached-dir checkpoint cache-dir fetch)))

(defn- load-checkpoint!
  "Load the checkpoint's files. `resources` receives each closeable as it is opened, so a load that
   fails half way can still be closed."
  [{:keys [checkpoint] :as config} resources]
  (let [^java.io.File dir (resolve-dir config)
        onnx-cfg (read-json dir "onnx_config.json" :key-fn keyword)]
    (when-not (= checkpoint (:model_name onnx-cfg))
      (throw (fault checkpoint
                    (str "the model files in " (.getPath dir) " are of " (pr-str (:model_name onnx-cfg))
                         ", not " (pr-str checkpoint))
                    {:model-dir (.getPath dir) :model-name (:model_name onnx-cfg)})))
    (let [tokenizer (load-tokenizer dir false)
          _ (swap! resources assoc :tokenizer tokenizer)
          consts (load-consts checkpoint dir tokenizer)
          model (load-onnx-model dir)
          _ (swap! resources assoc :model model)
          input-names (graph-input-names dir)]
      (when (not= expected-input-names (set input-names))
        (throw (fault checkpoint (str "unexpected ONNX graph inputs " (pr-str input-names))
                      {:input-names input-names :expected expected-input-names})))
      {:tokenizer tokenizer :model model :input-names input-names :consts consts})))

(defn- wrap-failure
  [checkpoint ^Exception e]
  (if (own? e)
    e
    (fault checkpoint (or (ex-message e) (str (class e))) {} e)))

(defprotocol ^:private Loaded
  (loaded [this] "The loaded checkpoint, loading it once on first use."))

(deftype Encoder [checkpoint config delayed resources closed?]
  Loaded
  (loaded [_]
    (when @closed?
      (throw (fault checkpoint "the encoder is closed" {})))
    (try @delayed
         (catch Exception e (throw (wrap-failure checkpoint e)))))
  java.lang.AutoCloseable
  (close [_]
    (reset! closed? true)
    (let [{:keys [tokenizer model]} @resources]
      (when tokenizer (try (.close ^HuggingFaceTokenizer tokenizer) (catch Exception _ nil)))
      (when model (try (.close ^ZooModel model) (catch Exception _ nil))))
    (reset! resources {})
    nil))

(defn encoder
  "An encoder of a ColBERT checkpoint, which is java.lang.AutoCloseable. Construction does no IO;
   the files load on first use, once, and are held until the encoder is closed. Options:
   :checkpoint  default `default-checkpoint`; any other needs :model-dir, as only the default's
                file sizes are pinned
   :model-dir   a string or File holding the checkpoint's files; nothing is downloaded
   :cache-dir   where the default checkpoint is downloaded, default `(default-cache-dir)`
   :fetch       (fn [url dest-file]), the download capability, default the real HTTP download"
  ([] (encoder {}))
  ([{:keys [checkpoint model-dir cache-dir fetch]
     :or {checkpoint default-checkpoint fetch http-fetch!}}]
   (when (and (not= checkpoint default-checkpoint) (nil? model-dir))
     (throw (incorrect (str "Checkpoint " (pr-str checkpoint) " is not downloaded: only the default checkpoint's"
                            " file sizes are pinned, so name its files with :model-dir")
                       {:checkpoint checkpoint})))
   (let [config {:checkpoint checkpoint :model-dir model-dir :cache-dir (or cache-dir (default-cache-dir)) :fetch fetch}
         resources (atom {})]
     (->Encoder checkpoint config (delay (load-checkpoint! config resources)) resources (atom false)))))

;; --- Model settings ---

(def ^:private default-passage-tokens 256)

(def ^:private query-specials
  "[CLS] [Q] [SEP]: the rows every query spends on structure."
  3)

(defn- check-shape! [setting ok? value]
  (when-not ok?
    (throw (incorrect (str "Setting " (name setting) " has the wrong shape: " (pr-str value))
                      {:setting setting :value value}))))

(defn- check-limits!
  "The checkpoint's limits on a model's resolved settings, checked once the encoder has loaded."
  [{:keys [maximum-query-tokens passage-tokens split?]} {:keys [max-position-embeddings doc-maxlen]}]
  (when (or (<= maximum-query-tokens query-specials) (> maximum-query-tokens max-position-embeddings))
    (throw (incorrect (str "Setting maximum-query-tokens " maximum-query-tokens " must be greater than "
                           query-specials " and at most " max-position-embeddings
                           ", the checkpoint's max_position_embeddings")
                      {:setting :maximum-query-tokens :value maximum-query-tokens})))
  (when (and split? (> passage-tokens (- doc-maxlen 3)))
    (throw (incorrect (str "Setting passage-tokens " passage-tokens " must be at most " (- doc-maxlen 3)
                           ", the checkpoint's document length less [CLS] [D] [SEP]")
                      {:setting :passage-tokens :value passage-tokens}))))

;; --- Queries and documents ---

(defn- build-query-ids
  "[CLS] [Q] tokens [SEP], padded with mask rows to the model's rows. Attention covers the real
   tokens only. A query longer than its rows is cut, and the report says how much was discarded."
  [{{:keys [cls sep mask q-marker]} :consts :keys [tokenizer]} limit text]
  (let [all-toks (encode-ids tokenizer text)
        needed (+ (count all-toks) query-specials)
        truncated? (> needed limit)
        toks (take (- limit query-specials) all-toks)
        real (concat [cls q-marker] toks [sep])]
    {:ids (vec (take limit (concat real (repeat mask))))
     :attention (vec (take limit (concat (repeat (count real) 1) (repeat 0))))
     :truncation {:query-token-count needed
                  :maximum-query-tokens limit
                  :truncated? truncated?
                  :discarded-token-count (if truncated? (- needed limit) 0)}}))

(defn- build-doc-ids
  "[CLS] [D] tokens [SEP], cut at the document length, attention all 1."
  [{{:keys [cls sep d-marker doc-maxlen]} :consts :keys [tokenizer]} text]
  (let [toks (take (- doc-maxlen 3) (encode-ids tokenizer text))
        ids (vec (concat [cls d-marker] toks [sep]))]
    {:ids ids :attention (vec (repeat (count ids) 1))}))

(defn- run-inference
  "One sequence through the graph: a vector of per-token float arrays, rows already unit-normed
   inside the graph. The arrays are named and also supplied in the graph's declared input order.
   Each call opens its own Predictor."
  [{:keys [^ZooModel model input-names]} {:keys [ids attention]}]
  (let [n (count ids)
        shape (Shape. (long-array [1 n]))]
    (with-open [manager (.newSubManager (.getNDManager model))
                predictor (.newPredictor model)]
      (let [mk (fn ^NDArray [^String nm xs]
                 (doto (.create ^NDManager manager (long-array xs) shape)
                   (.setName nm)))
            arrays (mapv (fn [in-name]
                           (case in-name
                             "input_ids" (mk "input_ids" ids)
                             "attention_mask" (mk "attention_mask" attention)
                             "token_type_ids" (mk "token_type_ids" (repeat n 0))))
                         input-names)
            out ^NDList (.predict ^Predictor predictor
                                  (NDList. ^"[Lai.djl.ndarray.NDArray;" (into-array NDArray arrays)))
            arr ^NDArray (.get out 0)
            [_ seq-len dim] (vec (.getShape (.getShape arr)))
            flat ^floats (.toFloatArray arr)
            rows (mapv (fn [t]
                         (java.util.Arrays/copyOfRange
                          flat (int (* (long t) (long dim))) (int (* (inc (long t)) (long dim)))))
                       (range seq-len))]
        (.close out)
        rows))))

;; --- Splitting ---

(defn- chunk-overlap [chunk-size]
  (min (quot chunk-size 4) (min (quot chunk-size 2) 64)))

(defn- tokenize-with-spans
  "Per-token word-start flags (a WordPiece continuation token starts with ##) and character spans."
  [^HuggingFaceTokenizer tokenizer ^String text]
  (let [encoding (.encode tokenizer text)
        tokens (vec (.getTokens encoding))
        spans (vec (.getCharTokenSpans encoding))]
    {:n (count tokens)
     :word-start? (mapv (fn [^String t] (not (.startsWith t "##"))) tokens)
     :starts (mapv (fn [^CharSpan s] (.getStart s)) spans)
     :ends (mapv (fn [^CharSpan s] (.getEnd s)) spans)}))

(defn- split-document
  "Passages of at most size tokens, overlapping by `chunk-overlap`, each starting and ending on a
   word boundary: verbatim substrings of text. A text that fits stays whole."
  [tokenizer ^String text size]
  (let [size (long size)
        {:keys [n word-start? starts ends]} (tokenize-with-spans tokenizer text)]
    (if (<= (long n) size)
      [text]
      (let [overlap (long (chunk-overlap size))
            word-start-at (fn [^long i] (boolean (nth word-start? i)))]
        (loop [s 0
               chunks []]
          (let [e0 (min (+ s size) (long n))
                e (if (= e0 (long n))
                    e0
                    (let [e' (loop [e e0]
                               (cond (<= e (inc s)) s
                                     (word-start-at e) e
                                     :else (recur (dec e))))]
                      (if (> e' s) e' e0)))
                chunk (subs text (nth starts s) (nth ends (dec e)))
                chunks (conj chunks chunk)]
            (if (>= e (long n))
              chunks
              (let [s0 (max (- e overlap) (inc s))
                    s' (loop [i s0]
                         (if (and (< i (long n)) (not (word-start-at i)))
                           (recur (inc i))
                           i))]
                (if (>= s' (long n))
                  chunks
                  (recur (long s') chunks))))))))))

;; --- Model ---

(defn- encode-passage
  "{:rows :skip :text} of one passage text; :text is the text as given. Only the text's own
   tokens can be skipped, never [CLS], [D] or [SEP]."
  [loaded text]
  (let [{:keys [ids] :as built} (build-doc-ids loaded text)
        skiplist (get-in loaded [:consts :skiplist])
        last-position (dec (count ids))]
    {:rows (run-inference loaded built)
     :skip (boolean-array (map-indexed (fn [i id] (and (< 1 i last-position) (contains? skiplist id))) ids))
     :text text}))

(defn- in-model
  "Run (f loaded settings) over the loaded checkpoint, after checking the model's settings, with
   the query's rows resolved, against its limits. Any other exception is a fault naming the
   checkpoint."
  [^Encoder encoder model f]
  (let [loaded (loaded encoder)
        settings (update model :maximum-query-tokens #(or % (get-in loaded [:consts :query-maxlen])))]
    (try (check-limits! settings (:consts loaded))
         (f loaded settings)
         (catch Exception e (throw (wrap-failure (.-checkpoint encoder) e))))))

(defrecord ColbertModel [encoder maximum-query-tokens passage-tokens split?]
  li/LateInteractionModel
  (model-id [_]
    (let [checkpoint (.-checkpoint ^Encoder encoder)]
      (if split? (str checkpoint " passages:" passage-tokens) (str checkpoint " whole"))))
  (encode-documents [this texts]
    (in-model encoder this
              (fn [loaded _]
                (mapv (fn [text]
                        (mapv #(encode-passage loaded %)
                              (if split? (split-document (:tokenizer loaded) text passage-tokens) [text])))
                      texts))))
  (encode-query [this text]
    (in-model encoder this
              (fn [loaded settings]
                (let [{:keys [truncation] :as built} (build-query-ids loaded (:maximum-query-tokens settings) text)]
                  {:rows (run-inference loaded built) :truncation truncation})))))

(defn model
  "A late-interaction model over an encoder, implementing LateInteractionModel. Several models can
   share one encoder; making one loads nothing. Options:
   :maximum-query-tokens  the query's rows, default the checkpoint's own query_maxlen
   :passage-tokens        the largest passage in word-piece tokens, default 256
   :split?                default true; false keeps each text whole, cut at the document length"
  ([encoder] (model encoder {}))
  ([^Encoder encoder {:keys [maximum-query-tokens passage-tokens split?]
                      :or {passage-tokens default-passage-tokens split? true}}]
   (check-shape! :passage-tokens (pos-int? passage-tokens) passage-tokens)
   (check-shape! :split? (boolean? split?) split?)
   (when (some? maximum-query-tokens)
     (check-shape! :maximum-query-tokens (pos-int? maximum-query-tokens) maximum-query-tokens))
   (->ColbertModel encoder maximum-query-tokens passage-tokens split?)))

(defn maximum-query-tokens
  "The model's query rows. Each row is unit-normed inside the graph, so this is the ceiling of a
   MaxSim score. Without an explicit setting it is the checkpoint's own, which loads the encoder."
  [{:keys [encoder] :as model}]
  (in-model encoder model (fn [_ settings] (:maximum-query-tokens settings))))

(defn query-truncation
  "The truncation report encode-query gives for text, from the tokenizer alone, with no inference:
   {:query-token-count :maximum-query-tokens :truncated? :discarded-token-count}."
  [{:keys [encoder] :as model} text]
  (in-model encoder model
            (fn [loaded settings]
              (:truncation (build-query-ids loaded (:maximum-query-tokens settings) text)))))

(defn score-texts
  "{:scores [double ...] :truncation report}: each of texts scored against query by MaxSim,
   aligned with texts. The query is encoded once and the texts in one encode-documents call."
  [model query texts]
  (let [{:keys [truncation] :as encoded} (li/encode-query model query)
        passages (li/encode-documents model (vec texts))]
    {:scores (mapv #(li/score encoded %) passages)
     :truncation truncation}))

;; --- Reranker ---

(defn- blank-text? [t] (or (nil? t) (str/blank? t)))

(defrecord ColbertReranker [model id text]
  reranker/Reranker
  (reranker-id [_] id)
  (rerank [_ query candidates]
    (let [with-text (into [] (keep (fn [c] (let [t (text c)] (when-not (blank-text? t) [c t])))) candidates)]
      (if (empty? with-text)
        {:status :ok :ranked []}
        (let [{:keys [scores]} (score-texts model query (mapv second with-text))]
          {:status :ok
           :ranked (->> (map (fn [[c _] s] {:uri (:uri c) :score s}) with-text scores)
                        (sort-by :score #(compare %2 %1))
                        vec)})))))

(defn reranker
  "A Reranker over a model: it scores each candidate's text, as (text candidate), against the
   query by MaxSim and ranks by that score, ties keeping the candidates' order. A candidate
   without text is left out. Options: :id a non-blank string naming the reranker, :text a
   function of a candidate returning a string or nil."
  [model {:keys [id text]}]
  (check-shape! :id (and (string? id) (not (str/blank? id))) id)
  (check-shape! :text (ifn? text) text)
  (->ColbertReranker model id text))
