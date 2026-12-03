(ns ai.obney.ontology.colbert-test
  "The colbert companion: a ColBERT late-interaction model and a reranker for the core's protocols,
   reproducing the reference implementation on its checkpoint. Derived from ColbertCompanion,
   OptionalCompanions and LateInteractionIndexes."
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [ai.obney.ontology.colbert :as colbert]
            [ai.obney.ontology.index-store :as index-store]
            [ai.obney.ontology.interface :as o]
            [ai.obney.ontology.late-interaction :as li]
            [ai.obney.ontology.reranker :as reranker]
            [ai.obney.grain.event-store-v3.interface :as es]))

(defn- fixture [file-name] (json/read-str (slurp (io/file "test/resources/colbert" file-name))))

(def ^:private shared
  "One encoder of the default checkpoint for the suite, resolved the real way: the default cache,
   downloaded once when it is empty."
  (delay (colbert/encoder {})))

(defn- model [opts] (colbert/model @shared opts))

(defn- warm!
  "Load the shared encoder, so the default cache holds every file of the checkpoint."
  []
  (li/encode-query (model {}) "warm"))

(defn- anomaly-category [e] (:cognitect.anomalies/category (ex-data e)))

(defn- thrown [f] (try (f) nil (catch clojure.lang.ExceptionInfo e e)))

(defn- ok! [result]
  (when (:cognitect.anomalies/category result) (throw (ex-info "Fixture command failed" result)))
  result)

(defn- row-sums [rows]
  {"sum" (reduce + 0.0 (map (fn [^floats r] (reduce + 0.0 (map double r))) rows))
   "sumsq" (reduce + 0.0 (map (fn [^floats r] (reduce + 0.0 (map #(* (double %) (double %)) r))) rows))})

(defn- close? [a b tolerance] (<= (Math/abs (- (double a) (double b))) tolerance))

(defn- relatively-close?
  "Within one part in a million: the rows come from a native runtime, which may round differently
   on another processor."
  [a b]
  (<= (Math/abs (- (double a) (double b))) (* 1e-6 (max 1.0 (Math/abs (double a))))))

(defn- skipped-positions [^booleans skip] (vec (keep-indexed (fn [i s] (when s i)) (vec skip))))

(def ^:private checkpoint-files
  #{"model.onnx" "tokenizer.json" "config.json" "tokenizer_config.json" "special_tokens_map.json"
    "artifact.metadata" "onnx_config.json"})

(defn- temp-dir [prefix]
  (.toFile (java.nio.file.Files/createTempDirectory prefix (make-array java.nio.file.attribute.FileAttribute 0))))

(defn- link! [^java.io.File dest ^java.io.File source]
  (java.nio.file.Files/createSymbolicLink (.toPath dest) (.toPath (.getAbsoluteFile source))
                                          (make-array java.nio.file.attribute.FileAttribute 0)))

(defn- linked-copy
  "A directory holding the checkpoint files of `source`, each linked, except those named in
   `rewrites`, which are written as (rewrite original-text)."
  [source rewrites]
  (let [dir (temp-dir "colbert-dir-")]
    (doseq [file-name checkpoint-files]
      (if-let [rewrite (get rewrites file-name)]
        (spit (io/file dir file-name) (rewrite (slurp (io/file source file-name))))
        (link! (io/file dir file-name) (io/file source file-name))))
    dir))

(defn- indexed-context [store tenant-id root store-id m]
  {:event-store store
   :tenant-id tenant-id
   :ontology/store-id store-id
   :ontology/index-store (index-store/directory-index-store root)
   :ontology/indexes {:passages {:kind :late-interaction :fields [:description] :model m}}})

(defmacro ^:private with-store [[store] & body]
  `(let [~store (es/start {:conn {:type :in-memory} :event-pubsub nil :logger nil})]
     (try ~@body (finally (es/stop ~store)))))

(defn- contracts! [ctx & {:keys [ontology-id]}]
  (:ontology-id (ok! (o/create-ontology! ctx (cond-> {:name "Contracts" :scope :domain :base-uri "urn:contracts:"}
                                                ontology-id (assoc :ontology-id ontology-id))))))

(defn- golden-order [golden qid]
  (mapv #(get % "doc") (sort-by #(get % "rank") (get-in golden ["scores" qid]))))

(deftest the-core-library-carries-no-onnx-runtime
  (let [classpath (fn [dir] (let [{:keys [exit out err]} (shell/sh "clojure" "-Spath" :dir dir)]
                              (is (zero? exit) err)
                              (str/lower-case out)))]
    (is (not (re-find #"djl|onnx" (classpath "../.."))) "a host using only the core resolves no model runtime")
    (is (re-find #"onnxruntime" (classpath ".")) "while the companion brings its own")))

(deftest scores-reproduce-the-reference-colbert-rerank
  (let [golden (fixture "python_scores.json")
        docs (get golden "documents")
        ids (vec (sort (keys docs)))
        m (model {})]
    (is (= (get (fixture "token_ids.json") "query_maxlen") (colbert/maximum-query-tokens m))
        "by default a query has the checkpoint's own rows, the rows the reference used")
    (doseq [[qid q] (get golden "queries")]
      (let [{:keys [scores]} (colbert/score-texts m q (mapv docs ids))
            by-doc (zipmap ids scores)]
        (is (= (golden-order golden qid) (vec (sort-by (comp - by-doc) ids))) (str qid " ranks as the reference does"))
        (doseq [{doc "doc" score "score"} (get-in golden ["scores" qid])]
          (is (close? score (by-doc doc) 1e-3) (str qid " " doc ": reference " score ", companion " (by-doc doc))))
        (is (every? #(<= % (colbert/maximum-query-tokens m)) scores) "unit rows bound a score by the query's rows")))))

(deftest passages-reproduce-the-earlier-implementation
  (let [parity (fixture "jvm_reference_parity.json")]
    (doseq [[setting opts passages-key] [["split at 256 tokens" {:passage-tokens 256} "passages_split_256"]
                                         ["kept whole" {:split? false} "passages_whole"]]]
      (let [m (model opts)]
        (doseq [[text-key text] (get parity "texts")]
          (testing (str setting ", " text-key)
            (let [expected (get-in parity [passages-key text-key])
                  passages (first (li/encode-documents m [text]))]
              (is (= (count expected) (count passages)) "the same passages")
              (doseq [[e {:keys [rows skip] :as passage}] (map vector expected passages)]
                (is (= (get e "n_rows") (count rows) (alength ^booleans skip)) "the same rows, each with its mask")
                (is (every? #(= 96 (alength ^floats %)) rows) "rows of the checkpoint's dimension")
                (is (= (get e "skip_positions") (skipped-positions skip)) "the same positions skipped")
                (is (= (get e "text") (:text passage)) "each passage's text, verbatim")
                (let [sums (row-sums rows)]
                  (is (close? (get e "sum") (sums "sum") 1e-4))
                  (is (relatively-close? (get e "sumsq") (sums "sumsq"))))))))))))

(defn- as-report [e]
  {:query-token-count (get e "query_token_count")
   :maximum-query-tokens (get e "maximum_query_tokens")
   :truncated? (get e "truncated")
   :discarded-token-count (get e "discarded_token_count")})

(deftest queries-and-their-truncation-reproduce-the-earlier-implementation
  (let [parity (fixture "jvm_reference_parity.json")]
    (doseq [[query-key q] (get parity "queries")
            n [32 464]]
      (let [k (str query-key "@" n)
            m (model {:maximum-query-tokens n})
            expected (as-report (get-in parity ["truncation" k]))]
        (testing k
          (let [{:keys [rows truncation]} (li/encode-query m q)
                sums (row-sums rows)]
            (is (= n (count rows)) "a query has exactly its rows, padded with mask rows")
            (is (close? (get-in parity ["query_rows" k "sum"]) (sums "sum") 1e-4))
            (is (relatively-close? (get-in parity ["query_rows" k "sumsq"]) (sums "sumsq")))
            (is (= expected truncation) "the encoding reports its truncation")
            (is (= expected (colbert/query-truncation m q)) "and so does the report alone")))))))

(deftest truncation-starts-one-row-past-the-limit
  (let [q "consolidate the claims of one tree class"
        needed (:query-token-count (colbert/query-truncation (model {}) q))
        report (fn [rows] (colbert/query-truncation (model {:maximum-query-tokens rows}) q))
        at (report needed)
        over (report (inc needed))
        under (report (dec needed))]
    (testing "a query that fills its rows exactly is not truncated"
      (is (false? (:truncated? at)))
      (is (zero? (:discarded-token-count at))))
    (testing "one row of headroom is not truncated"
      (is (false? (:truncated? over))))
    (testing "one row short is truncated by exactly one token"
      (is (true? (:truncated? under)))
      (is (= 1 (:discarded-token-count under))))))
(deftest scores-reproduce-the-earlier-implementation
  (let [parity (fixture "jvm_reference_parity.json")
        texts (get parity "texts")
        text-keys (vec (sort (keys texts)))]
    (doseq [[query-key q] (get parity "queries")
            n [32 464]
            [suffix opts] [["/split256" {:passage-tokens 256}] ["/whole" {:split? false}]]]
      (let [k (str query-key "@" n suffix)
            {:keys [scores truncation]} (colbert/score-texts (model (assoc opts :maximum-query-tokens n)) q (mapv texts text-keys))]
        (testing k
          (is (= n (:maximum-query-tokens truncation)))
          (doseq [[text-key score] (map vector text-keys scores)]
            (is (relatively-close? (get-in parity ["scores" k text-key]) score) (str k " " text-key))))))))

(deftest a-search-names-the-passage-the-earlier-implementation-found-best
  (with-store [store]
    (let [parity (fixture "jvm_reference_parity.json")
          texts (get parity "texts")]
      (doseq [[query-key q] (get parity "queries")
              n [32 464]]
        (let [k (str query-key "@" n)
              ctx (indexed-context store (random-uuid) (temp-dir "colbert-passages-") (random-uuid) (model {:maximum-query-tokens n}))
              graph (contracts! ctx)]
          (doseq [[text-key text] texts]
            (ok! (o/create-concept! ctx graph {:uri (str "urn:" text-key) :label text-key :description text})))
          (testing k
            (doseq [{:keys [uri best-passage]} (o/search ctx graph {:query-text q :signals #{:late-interaction} :limit 10})]
              (let [expected (get-in parity ["best_passage_split256" k (subs uri 4)])]
                (is (= {:index (get expected "index") :text (get expected "text")} best-passage) uri)))))))))

(deftest splitting-keeps-the-end-of-a-long-text-searchable
  (let [parity (fixture "jvm_reference_parity.json")
        {long-text "t-long" with-ending "t-tail"} (get parity "texts")
        q (get-in parity ["queries" "q-medium"])
        split (:scores (colbert/score-texts (model {}) q [long-text with-ending]))
        whole (:scores (colbert/score-texts (model {:split? false}) q [long-text with-ending]))]
    (is (> (second split) (first split)) "split, the ending that answers the query lifts its text")
    (is (= (first whole) (second whole)) "kept whole, the ending is cut off and the two texts score alike")))

(deftest documents-are-encoded-in-order-one-value-per-text
  (let [out (li/encode-documents (model {}) ["glue" "a saw" "glue"])]
    (is (= [[4] [5] [4]] (mapv #(mapv (comp count :rows) %) out)) "each text its tokens between the document markers")
    (is (= (row-sums (:rows (ffirst out))) (row-sums (:rows (first (nth out 2))))) "the same text, the same rows")))

(deftest the-late-interaction-signal-ranks-concepts-through-the-companion
  (with-store [store]
    (let [golden (fixture "python_scores.json")
          ctx (indexed-context store (random-uuid) (temp-dir "colbert-index-") (random-uuid) (model {}))
          graph (contracts! ctx)]
      (doseq [[id text] (get golden "documents")]
        (ok! (o/create-concept! ctx graph {:uri (str "urn:" id) :label id :description text})))
      (doseq [[qid q] (get golden "queries")]
        (let [hits (o/search ctx graph {:query-text q :signals #{:late-interaction} :limit 10})]
          (is (= (mapv #(str "urn:" %) (golden-order golden qid)) (mapv :uri hits)) (str qid " ranks as the reference does"))
          (doseq [{doc "doc" score "score"} (get-in golden ["scores" qid])]
            (is (close? score (get-in (first (filter #(= (str "urn:" doc) (:uri %)) hits)) [:signal-scores :late-interaction]) 1e-3)))))
      (testing "fused with the lexical signal"
        (let [[top] (o/search ctx graph {:query-text "binding arbitration" :signals #{:late-interaction :lexical} :limit 10})]
          (is (= "urn:d1" (:uri top)))
          (is (= #{:late-interaction :lexical} (set (keys (:signal-scores top))))))))))

(deftest each-tenant-searches-only-its-own-concepts
  (with-store [store]
    (let [root (temp-dir "colbert-tenants-")
          store-id (random-uuid)
          shared-id "contracts"
          m (model {})
          a (indexed-context store (random-uuid) root store-id m)
          b (indexed-context store (random-uuid) root store-id m)
          ga (contracts! a :ontology-id shared-id)
          gb (contracts! b :ontology-id shared-id)]
      (ok! (o/create-concept! a ga {:uri "urn:arbitration" :label "a" :description "Disputes are settled by binding arbitration."}))
      (ok! (o/create-concept! b gb {:uri "urn:oven" :label "b" :description "Bake the loaf in a hot oven."}))
      (is (= ["urn:arbitration"] (mapv :uri (o/search a ga {:query-text "arbitration" :signals #{:late-interaction}}))))
      (is (= ["urn:oven"] (mapv :uri (o/search b gb {:query-text "arbitration" :signals #{:late-interaction}})))))))

(deftest the-reranker-ranks-candidates-by-maxsim-against-the-query
  (let [golden (fixture "python_scores.json")
        r (colbert/reranker (model {}) {:id "colbert" :text :description})
        candidates (mapv (fn [[id text]] {:uri (str "urn:" id) :description text}) (sort (get golden "documents")))]
    (is (= "colbert" (reranker/reranker-id r)))
    (doseq [[qid q] (get golden "queries")]
      (let [{:keys [status ranked]} (reranker/rerank r q candidates)
            by-uri (into {} (map (juxt :uri :score)) ranked)]
        (is (= :ok status))
        (is (= (mapv #(str "urn:" %) (golden-order golden qid)) (mapv :uri ranked)))
        (doseq [{doc "doc" score "score"} (get-in golden ["scores" qid])]
          (is (close? score (by-uri (str "urn:" doc)) 1e-3)))))))

(deftest a-candidate-without-text-is-left-out-of-the-ranking
  (let [r (colbert/reranker (model {}) {:id "colbert" :text :description})
        {:keys [status ranked]} (reranker/rerank r "arbitration" [{:uri "urn:x" :description "binding arbitration"}
                                                                   {:uri "urn:blank" :description "   "}
                                                                   {:uri "urn:none"}])]
    (is (= :ok status))
    (is (= ["urn:x"] (mapv :uri ranked)))))

(deftest a-search-reranks-its-fused-candidates-through-the-companion
  (with-store [store]
    (let [docs (get (fixture "python_scores.json") "documents")
          m (model {})
          ctx (assoc (indexed-context store (random-uuid) (temp-dir "colbert-rerank-") (random-uuid) m)
                     :ontology/rerankers {:colbert (colbert/reranker m {:id "colbert" :text :description})})
          graph (contracts! ctx)
          q "either party may end this agreement"]
      (doseq [[id text] docs]
        (ok! (o/create-concept! ctx graph {:uri (str "urn:" id) :label id :description text})))
      (let [hits (o/search ctx graph {:query-text q :signals #{:lexical} :rerank :colbert :limit 10})
            reranked (filter :rerank-score hits)
            text-of (into {} (map (fn [[id text]] [(str "urn:" id) text])) docs)
            expected (zipmap (map :uri reranked) (:scores (colbert/score-texts m q (mapv (comp text-of :uri) reranked))))]
        (is (<= 2 (count reranked)) "the lexical signal offers several candidates")
        (is (= (map :rerank-score reranked) (sort > (map :rerank-score reranked))) "in the reranker's order")
        (doseq [{:keys [uri rerank-score]} reranked]
          (is (= (expected uri) rerank-score) (str uri " scored by MaxSim against the query")))))))

(deftest the-model-id-names-the-checkpoint-and-passage-settings
  (let [id-of (fn [opts] (li/model-id (model opts)))]
    (is (str/includes? (id-of {}) colbert/default-checkpoint))
    (is (= (id-of {}) (id-of {:passage-tokens 256})) "256 tokens is the default passage size")
    (is (= (id-of {}) (id-of {:maximum-query-tokens 464})) "a query's rows do not change a document's")
    (is (not= (id-of {}) (id-of {:passage-tokens 128})))
    (is (not= (id-of {}) (id-of {:split? false})))
    (is (= (id-of {:split? false}) (id-of {:split? false :passage-tokens 128})) "a whole text has no passage size")))

(deftest settings-the-checkpoint-cannot-carry-are-rejected-naming-the-setting
  (doseq [[opts setting] [[{:maximum-query-tokens 3} "maximum-query-tokens"]
                          [{:maximum-query-tokens 513} "maximum-query-tokens"]
                          [{:maximum-query-tokens "32"} "maximum-query-tokens"]
                          [{:passage-tokens 298} "passage-tokens"]
                          [{:passage-tokens 0} "passage-tokens"]]]
    (testing (pr-str opts)
      (let [e (thrown #(li/encode-query (model opts) "a query"))]
        (is (= :cognitect.anomalies/incorrect (some-> e anomaly-category)))
        (is (str/includes? (str (ex-message e)) setting)))))
  (testing "the limits themselves are carried"
    (is (= 512 (count (:rows (li/encode-query (model {:maximum-query-tokens 512}) "a query")))))
    (is (= 1 (count (first (li/encode-documents (model {:passage-tokens 297}) ["a short text"])))))))

(deftest model-files-are-downloaded-once-into-the-cache-and-verified
  (warm!)
  (let [source (colbert/default-cache-dir)
        cache (temp-dir "colbert-cache-")
        fetched (atom [])
        fetch (fn [url dest]
                (swap! fetched conj url)
                (link! (io/file dest) (io/file source (last (str/split url #"/")))))]
    (with-open [e ^java.lang.AutoCloseable (colbert/encoder {:cache-dir cache :fetch fetch})]
      (is (= 32 (count (:rows (li/encode-query (colbert/model e {}) "a query"))))))
    (is (= checkpoint-files (set (map #(last (str/split % #"/")) @fetched))) "each file fetched")
    (is (= (count checkpoint-files) (count @fetched)) "once")
    (is (every? #(str/starts-with? % (str "https://huggingface.co/" colbert/default-checkpoint "/")) @fetched))
    (reset! fetched [])
    (with-open [e ^java.lang.AutoCloseable (colbert/encoder {:cache-dir cache :fetch fetch})]
      (li/encode-query (colbert/model e {}) "a query"))
    (is (= [] @fetched) "a complete cache is used without fetching")))

(deftest a-cached-file-of-the-wrong-size-is-fetched-again
  (warm!)
  (let [source (colbert/default-cache-dir)
        cache (linked-copy source {"tokenizer_config.json" (constantly "{}")})
        fetched (atom [])
        fetch (fn [url dest]
                (swap! fetched conj url)
                (io/delete-file (io/file dest) true)
                (link! (io/file dest) (io/file source (last (str/split url #"/")))))]
    (with-open [e ^java.lang.AutoCloseable (colbert/encoder {:cache-dir cache :fetch fetch})]
      (is (= 32 (count (:rows (li/encode-query (colbert/model e {}) "a query"))))))
    (is (= ["tokenizer_config.json"] (mapv #(last (str/split % #"/")) @fetched))
        "only the file whose size is not its pinned size, as after an interrupted download")))

(deftest a-truncated-download-is-an-error-naming-the-file
  (let [cache (temp-dir "colbert-truncated-")
        fetch (fn [_ dest] (io/make-parents (io/file dest)) (spit (io/file dest) "short"))
        e (thrown #(with-open [enc ^java.lang.AutoCloseable (colbert/encoder {:cache-dir cache :fetch fetch})]
                     (li/encode-query (colbert/model enc {}) "a query")))
        {:keys [file expected-bytes actual-bytes]} (ex-data e)]
    (is (= :cognitect.anomalies/fault (some-> e anomaly-category)))
    (is (contains? checkpoint-files file))
    (is (str/includes? (ex-message e) file))
    (is (= 5 actual-bytes))
    (is (pos-int? expected-bytes))
    (is (not= expected-bytes actual-bytes))))

(deftest a-named-directory-must-hold-every-file-and-is-never-downloaded-into
  (let [dir (temp-dir "colbert-partial-")
        fetched (atom 0)
        _ (spit (io/file dir "config.json") "{}")
        e (thrown #(with-open [enc ^java.lang.AutoCloseable (colbert/encoder {:model-dir dir :fetch (fn [_ _] (swap! fetched inc))})]
                     (li/encode-query (colbert/model enc {}) "a query")))]
    (is (= :cognitect.anomalies/fault (some-> e anomaly-category)))
    (is (zero? @fetched))
    (is (= (disj checkpoint-files "config.json") (set (:missing (ex-data e)))))
    (is (str/includes? (ex-message e) "model.onnx"))))

(deftest a-directory-holding-another-checkpoint-is-an-error
  (warm!)
  (let [renamed (fn [] (linked-copy (colbert/default-cache-dir)
                                    {"onnx_config.json" #(str/replace % colbert/default-checkpoint "someone/other-colbert")}))
        e (thrown #(with-open [enc ^java.lang.AutoCloseable (colbert/encoder {:model-dir (renamed)})]
                     (li/encode-query (colbert/model enc {}) "a query")))]
    (is (= :cognitect.anomalies/fault (some-> e anomaly-category)))
    (is (str/includes? (ex-message e) "someone/other-colbert"))
    (is (str/includes? (ex-message e) colbert/default-checkpoint))
    (testing "named as that checkpoint, the directory loads, and the model carries its name"
      (with-open [enc ^java.lang.AutoCloseable (colbert/encoder {:model-dir (renamed) :checkpoint "someone/other-colbert"})]
        (let [m (colbert/model enc {})]
          (is (str/includes? (li/model-id m) "someone/other-colbert"))
          (is (= 32 (count (:rows (li/encode-query m "a query"))))))))))

(deftest only-the-default-checkpoint-is-downloaded
  (let [e (thrown #(colbert/encoder {:checkpoint "someone/other-colbert"}))]
    (is (= :cognitect.anomalies/incorrect (some-> e anomaly-category)))
    (is (str/includes? (str (ex-message e)) ":model-dir"))))

(deftest a-checkpoint-that-cannot-load-is-an-error-naming-it-once
  (warm!)
  (let [dir (linked-copy (colbert/default-cache-dir) {"model.onnx" (constantly "not an onnx graph")})
        e (thrown #(with-open [enc ^java.lang.AutoCloseable (colbert/encoder {:model-dir dir})]
                     (li/encode-documents (colbert/model enc {}) ["a text"])))]
    (is (= :cognitect.anomalies/fault (some-> e anomaly-category)))
    (is (= colbert/default-checkpoint (:checkpoint (ex-data e))))
    (is (= 1 (count (re-seq (re-pattern (java.util.regex.Pattern/quote colbert/default-checkpoint)) (ex-message e))))
        "named once, never wrapped twice")))

(deftest closing-the-encoder-releases-the-checkpoint
  (let [enc (colbert/encoder {})
        m (colbert/model enc {})]
    (is (= 32 (count (:rows (li/encode-query m "a query")))))
    (.close ^java.lang.AutoCloseable enc)
    (let [e (thrown #(li/encode-query m "a query"))]
      (is (= :cognitect.anomalies/fault (some-> e anomaly-category)))
      (is (str/includes? (str (ex-message e)) "the encoder is closed")
          "refused by the encoder, never by a native resource used after it was released"))
    (testing "closing an encoder that never loaded does nothing"
      (is (nil? (.close ^java.lang.AutoCloseable (colbert/encoder {})))))))

(deftest concurrent-encodings-agree
  (let [m (model {})
        text "Either party may terminate this agreement with thirty days written notice."
        expected (row-sums (:rows (ffirst (li/encode-documents m [text]))))]
    (is (every? #(= expected %)
                (pmap (fn [_] (row-sums (:rows (ffirst (li/encode-documents m [text]))))) (range 16))))))
