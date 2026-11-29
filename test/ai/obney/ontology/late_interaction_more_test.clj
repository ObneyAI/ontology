(ns ai.obney.ontology.late-interaction-more-test
  "Late-interaction indexes beyond the orchestrator's tests: the primitive MaxSim against a plain
   reference, lossless binary storage and its format version, bounded catch-up, isolation by
   model, and loud failure. Derived from LateInteractionIndexes."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check.clojure-test :refer [defspec]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [ai.obney.ontology.core.max-sim :as max-sim]
            [ai.obney.ontology.embedder :as embedder]
            [ai.obney.ontology.index-store :as index-store]
            [ai.obney.ontology.interface :as o]
            [ai.obney.ontology.late-interaction :as li]
            [ai.obney.ontology.support :as h]))

;; --- MaxSim against a plain reference ---

(defn- dot ^double [a b] (reduce + 0.0 (map #(* (double %1) (double %2)) a b)))

(defn- reference-passage [query rows skip]
  (if (empty? rows)
    0.0
    (reduce + 0.0 (for [q query]
                    (apply max (map (fn [r s] (if s 0.0 (dot q r))) rows skip))))))

(defn- reference-entry [query passages]
  (if (empty? passages) 0.0 (apply max (map (fn [{:keys [rows skip]}] (reference-passage query rows skip)) passages))))

(defn- float-gen [] (gen/fmap float (gen/double* {:min -10.0 :max 10.0 :NaN? false :infinite? false})))

(def ^:private scenario-gen
  (gen/bind (gen/choose 1 5)
            (fn [dim]
              (let [row (gen/vector (float-gen) dim)
                    passage (gen/bind (gen/vector row 0 5)
                                      (fn [rows] (gen/fmap (fn [skip] {:rows rows :skip skip})
                                                           (gen/vector gen/boolean (count rows)))))]
                (gen/tuple (gen/vector row 0 5) (gen/vector passage 0 4))))))

(defspec the-primitive-maxsim-equals-the-plain-reference 200
  (prop/for-all [[query passages] scenario-gen]
    (let [packed-query (max-sim/pack-rows (map float-array query))
          packed (mapv (fn [{:keys [rows skip]}] (max-sim/pack-passage {:rows (map float-array rows) :skip (boolean-array skip)})) passages)]
      (and (= (reference-entry query passages) (max-sim/entry-score packed-query packed))
           (every? true? (map (fn [{:keys [rows skip]} p] (= (reference-passage query rows skip) (max-sim/passage-score packed-query p)))
                              passages packed))))))

(deftest maxsim-compiles-without-reflection-or-boxing-warnings
  (let [err (java.io.StringWriter.)]
    (binding [*err* err]
      (require 'ai.obney.ontology.core.max-sim :reload))
    (is (= "" (str err)) "the compiler warns of reflection, and of an auto-boxed loop local")))

(deftest rows-of-mixed-width-and-a-misaligned-mask-are-faults
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"one dimension"
                        (max-sim/pack-rows [(float-array [1 2]) (float-array [1])])))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"aligned"
                        (max-sim/pack-passage {:rows [(float-array [1 2])] :skip (boolean-array 2)})))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"boolean-array"
                        (max-sim/pack-passage {:rows [(float-array [1 2])] :skip nil}))))

;; --- Storage ---

(defn- temp-root []
  (.toFile (java.nio.file.Files/createTempDirectory "ontology-late-interaction-more-" (make-array java.nio.file.attribute.FileAttribute 0))))

(defn- bits [^floats a] (mapv #(Float/floatToRawIntBits %) a))

(deftest rows-survive-the-store-bit-for-bit
  (let [root (temp-root)
        key {:store-id "s" :index-id :i}
        awkward (float-array [0.1 -0.0 Float/MIN_VALUE Float/MAX_VALUE (/ 1.0 3.0) Float/NaN Float/NEGATIVE_INFINITY])
        passage (max-sim/pack-passage {:rows [awkward awkward] :skip (boolean-array [false true])})
        entry-key [(random-uuid) "urn:a"]
        checkpoint (random-uuid)]
    (index-store/write-generation! (index-store/directory-index-store root) key
                                   {:checkpoint checkpoint :entries {entry-key {:text "t" :passages [passage]}}})
    (let [read (index-store/read-snapshot (index-store/directory-index-store root) key)
          [k entry] (first (:entries read))
          p (first (:passages entry))]
      (is (= checkpoint (:checkpoint read)))
      (is (= entry-key k) "an entry key is a vector again, so it finds its entry")
      (is (contains? (:entries read) entry-key))
      (is (= (bits (:data passage)) (bits (:data p))))
      (is (= (vec (:skip passage)) (vec (:skip p))))
      (is (= [(:n passage) (:dim passage)] [(:n p) (:dim p)]))
      (is (= ["t"] [(:text entry)])))))

(deftest vector-entries-are-stored-in-the-binary-form-too
  (let [root (temp-root)
        key {:k 1}
        entry-key [(random-uuid) "urn:v"]]
    (index-store/write-generation! (index-store/directory-index-store root) key
                                   {:checkpoint (random-uuid) :entries {entry-key {:text "t" :vector [0.1 (/ 1.0 3.0) 2.5]}}})
    (let [entry (get-in (index-store/read-snapshot (index-store/directory-index-store root) key) [:entries entry-key])]
      (is (= [0.1 0.3333333333333333 2.5] (:vector entry)) "a vector reads back as the numbers it held")
      (is (vector? (:vector entry))))))

(defn- sha256 [^String s]
  (format "%064x" (java.math.BigInteger. 1 (.digest (java.security.MessageDigest/getInstance "SHA-256") (.getBytes s "UTF-8")))))

(deftest an-edn-era-directory-is-never-read
  "A directory where an earlier version, keying it by the digest of the bare key, left EDN."
  (let [root (temp-root)
        key {:a 1}
        old-dir (io/file root (sha256 (pr-str (sorted-map :a 1))))
        generation (io/file old-dir "gen-0000000001")]
    (.mkdirs generation)
    (spit (io/file generation "snapshot.edn") (pr-str {:checkpoint nil :entries {["o" "urn:x"] {:text "t" :vector [1.0]}}}))
    (spit (io/file old-dir "current") "gen-0000000001 0 0 1")
    (let [store (index-store/directory-index-store root)]
      (is (nil? (index-store/read-snapshot store key)) "the new format builds a fresh index")
      (is (string? index-store/storage-format))
      (index-store/write-generation! store key {:checkpoint (random-uuid) :entries {}})
      (is (= 2 (count (.listFiles root))) "the new index lives beside the old directory, which is left alone"))))

;; --- The index layer ---

(defn- row [word] (float-array [(double (count word)) (double (first (map int word)))]))

(defn- word-model [model-name encoded]
  (reify li/LateInteractionModel
    (model-id [_] model-name)
    (encode-documents [_ texts]
      (swap! encoded + (count texts))
      (mapv (fn [text] [{:rows (mapv row (str/split text #"\s+")) :skip (boolean-array (count (str/split text #"\s+")))}]) texts))
    (encode-query [_ text] {:rows (mapv row (str/split text #"\s+"))})))

(defn- recording-store [root writes]
  (let [store (index-store/directory-index-store root)]
    (reify index-store/IndexStore
      (read-snapshot [_ key] (index-store/read-snapshot store key))
      (write-generation! [_ key snapshot]
        (swap! writes conj [:generation (count (:entries snapshot))])
        (index-store/write-generation! store key snapshot))
      (append-changes! [_ key changes]
        (swap! writes conj [:changes (count (:upserts changes)) (count (:removals changes))])
        (index-store/append-changes! store key changes))
      (with-key-lock [_ key f] (index-store/with-key-lock store key f)))))

(defn- indexed [ctx store model store-id]
  (assoc ctx :ontology/store-id store-id :ontology/index-store store
         :ontology/indexes {:tokens {:kind :late-interaction :fields [:label] :model model}}))

(defn- add! [ctx graph uri label]
  (h/ok! (o/create-concept! ctx graph {:uri uri :label label :description "d"})))

(deftest a-catch-up-after-one-change-encodes-and-writes-only-that-concept
  (h/with-context [base]
    (let [encoded (atom 0) writes (atom [])
          ctx (indexed base (recording-store (temp-root) writes) (word-model "m" encoded) (random-uuid))
          graph (h/graph ctx)]
      (dotimes [i 50] (add! ctx graph (str "urn:c" i) (str "concept number" i)))
      (h/ok! (o/catch-up-index! ctx graph :tokens))
      (is (= 50 @encoded))
      (reset! writes [])
      (reset! encoded 0)
      (add! ctx graph "urn:new" "brand new")
      (h/ok! (o/catch-up-index! ctx graph :tokens))
      (is (= 1 @encoded))
      (is (= [[:changes 1 0]] @writes))
      (is (= 51 (:indexed (o/index-status ctx graph :tokens)))))))

(deftest indexes-are-isolated-by-model
  (h/with-context [base]
    (let [root (temp-root) store-id (random-uuid)
          store (index-store/directory-index-store root)
          a-count (atom 0) b-count (atom 0)
          a (indexed base store (word-model "model-a" a-count) store-id)
          b (indexed base store (word-model "model-b" b-count) store-id)
          graph (h/graph a)]
      (add! a graph "urn:x" "alpha beta")
      (h/ok! (o/catch-up-index! a graph :tokens))
      (is (= {:indexed 0 :model "model-b"} (select-keys (o/index-status b graph :tokens) [:indexed :model]))
          "another model starts empty")
      (h/ok! (o/catch-up-index! b graph :tokens))
      (is (= [1 1] [@a-count @b-count]) "each model encoded the text itself, none reused the other's rows")
      (is (= "model-a" (:model (o/index-status a graph :tokens)))))))

(deftest two-late-interaction-indexes-need-the-signal-to-name-one
  (h/with-context [base]
    (let [model (word-model "m" (atom 0))
          ctx (-> (indexed base (index-store/directory-index-store (temp-root)) model (random-uuid))
                  (assoc :ontology/indexes {:one {:kind :late-interaction :fields [:label] :model model}
                                            :two {:kind :late-interaction :fields [:description] :model model}}))
          graph (h/graph ctx)]
      (add! ctx graph "urn:x" "alpha")
      (let [r (o/search ctx graph {:query-text "alpha" :signals #{:late-interaction}})]
        (is (= :cognitect.anomalies/incorrect (:cognitect.anomalies/category r)))
        (is (re-find #"late-interaction" (str (:cognitect.anomalies/message r)))))
      (is (= ["urn:x"] (mapv :uri (o/search ctx graph {:query-text "alpha" :signals #{:late-interaction} :late-interaction-index :one})))))))

(deftest the-embedding-signal-does-not-read-a-late-interaction-index
  (h/with-context [base]
    (let [ctx (indexed base (index-store/directory-index-store (temp-root)) (word-model "m" (atom 0)) (random-uuid))
          graph (h/graph ctx)
          r (o/search ctx graph {:query-text "alpha" :signals #{:embedding} :index :tokens})]
      (is (= :cognitect.anomalies/incorrect (:cognitect.anomalies/category r))))))

(deftest rows-of-the-wrong-width-fail-the-signal-loudly
  (h/with-context [base]
    (let [model (reify li/LateInteractionModel
                  (model-id [_] "wide")
                  (encode-documents [_ texts] (mapv (fn [_] [{:rows [(float-array [1 2 3])] :skip (boolean-array 1)}]) texts))
                  (encode-query [_ _] {:rows [(float-array [1 2])]}))
          ctx (indexed base (index-store/directory-index-store (temp-root)) model (random-uuid))
          graph (h/graph ctx)]
      (add! ctx graph "urn:x" "alpha")
      (let [r (o/search ctx graph {:query-text "alpha" :signals #{:late-interaction}})]
        (is (= :cognitect.anomalies/fault (:cognitect.anomalies/category r)))
        (is (re-find #"one dimension" (str (:cognitect.anomalies/message r))))))))

(deftest a-vector-index-still-serves-the-embedding-signal-from-binary-storage
  (h/with-context [base]
    (let [root (temp-root) store-id (random-uuid)
          emb (reify embedder/Embedder
                (model-id [_] "e")
                (embed-texts [_ texts] (mapv (fn [t] [(/ 1.0 3.0) (double (count t))]) texts)))
          mk (fn [] (assoc base :ontology/store-id store-id :ontology/index-store (index-store/directory-index-store root)
                           :ontology/indexes {:v {:kind :vector :fields [:label] :embedder emb}}))
          a (mk) b (mk)
          graph (h/graph a)]
      (add! a graph "urn:x" "alpha")
      (add! a graph "urn:y" "alpha beta")
      (let [live (o/search a graph {:query-text "alpha" :signals #{:embedding}})]
        (is (= (mapv :uri live) (mapv :uri (o/search b graph {:query-text "alpha" :signals #{:embedding} :freshness :available}))))
        (is (= 2 (:indexed (o/index-status b graph :v))))))))

(deftest tenants-sharing-an-ontology-id-keep-separate-late-interaction-indexes
  (h/with-context [base]
    (let [root (temp-root) store-id (random-uuid) shared-id (random-uuid)
          make (fn [ctx]
                 (let [c (indexed ctx (index-store/directory-index-store root) (word-model "m" (atom 0)) store-id)]
                   (h/ok! (o/create-ontology! c {:name "Shared" :ontology-id shared-id}))
                   c))
          a (make base)
          b (make (assoc base :tenant-id (random-uuid)))]
      (h/ok! (o/create-concept! a shared-id {:uri "urn:saw" :label "Saw" :description "d"}))
      (h/ok! (o/create-concept! b shared-id {:uri "urn:glue" :label "Glue" :description "d"}))
      (h/ok! (o/create-concept! b shared-id {:uri "urn:nail" :label "Nail" :description "d"}))
      (h/ok! (o/catch-up-index! a shared-id :tokens))
      (h/ok! (o/catch-up-index! b shared-id :tokens))
      (is (= 1 (:indexed (o/index-status a shared-id :tokens))) "a's index was not replaced by b's")
      (is (= 2 (:indexed (o/index-status b shared-id :tokens))))
      (is (= ["urn:saw"] (mapv :uri (o/search a shared-id {:query-text "saw" :signals #{:late-interaction}}))))
      (is (= #{"urn:glue" "urn:nail"} (set (map :uri (o/search b shared-id {:query-text "saw" :signals #{:late-interaction}}))))))))
