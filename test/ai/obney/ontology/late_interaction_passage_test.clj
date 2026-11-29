(ns ai.obney.ontology.late-interaction-passage-test
  "Each result the late-interaction signal ranks names its best passage, by position and, when
   the model gives its passages their text, by that text. Derived from LateInteractionIndexes."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [ai.obney.ontology.index-store :as index-store]
            [ai.obney.ontology.interface :as o]
            [ai.obney.ontology.late-interaction :as li]
            [ai.obney.ontology.reranker :as reranker]
            [ai.obney.ontology.support :as h]))

(defn- word-row ^floats [word]
  (float-array [(if (= word "saw") 1.0 0.0) (if (= word "glue") 1.0 0.0) (if (= word "nail") 1.0 0.0) 0.05]))

(defn- words [text] (remove str/blank? (str/split (str/lower-case (str text)) #"\s+")))

(defn- sentence-model
  "Each sentence of a text (split at \". \") is a passage, each word a row. With `texts?` every
   passage carries its sentence as :text."
  [texts?]
  (reify li/LateInteractionModel
    (model-id [_] (str "sentences" (when texts? "+text")))
    (encode-documents [_ texts]
      (mapv (fn [text]
              (mapv (fn [sentence]
                      (cond-> {:rows (mapv word-row (words sentence))
                               :skip (boolean-array (count (words sentence)))}
                        texts? (assoc :text sentence)))
                    (str/split text #"\. ")))
            texts))
    (encode-query [_ text] {:rows (mapv word-row (words text))})))

(defn- temp-root []
  (.toFile (java.nio.file.Files/createTempDirectory "ontology-passage-" (make-array java.nio.file.attribute.FileAttribute 0))))

(defn- indexed [ctx model root store-id]
  (assoc ctx
         :ontology/store-id store-id
         :ontology/index-store (index-store/directory-index-store root)
         :ontology/indexes {:passages {:kind :late-interaction :fields [:description] :model model}}))

(def ^:private corpus
  {"urn:a" "a quiet start. the saw cuts. then glue sets"
   "urn:b" "glue glue everywhere. nothing else"
   "urn:c" "nail it down. a saw too. and a nail"})

(defn- add-corpus! [ctx graph]
  (doseq [[uri text] corpus]
    (h/ok! (o/create-concept! ctx graph {:uri uri :label uri :description text}))))

(defn- by-uri [hits] (into {} (map (juxt :uri identity)) hits))

(deftest a-result-names-its-best-passage-and-its-text
  (h/with-context [base]
    (let [ctx (indexed base (sentence-model true) (temp-root) (random-uuid))
          graph (h/graph ctx)]
      (add-corpus! ctx graph)
      (let [hits (by-uri (o/search ctx graph {:query-text "saw" :signals #{:late-interaction} :limit 10}))]
        (is (= {:index 1 :text "the saw cuts"} (get-in hits ["urn:a" :best-passage])))
        (is (= {:index 1 :text "a saw too"} (get-in hits ["urn:c" :best-passage])))
        (is (= 0 (get-in hits ["urn:b" :best-passage :index])) "with no passage better than another, the first"))
      (let [hits (by-uri (o/search ctx graph {:query-text "glue" :signals #{:late-interaction} :limit 10}))]
        (is (= {:index 2 :text "then glue sets"} (get-in hits ["urn:a" :best-passage])))
        (is (= {:index 0 :text "glue glue everywhere"} (get-in hits ["urn:b" :best-passage])))))))

(deftest without-passage-texts-the-best-passage-is-named-by-position
  (h/with-context [base]
    (let [ctx (indexed base (sentence-model false) (temp-root) (random-uuid))
          graph (h/graph ctx)]
      (add-corpus! ctx graph)
      (let [hits (by-uri (o/search ctx graph {:query-text "nail" :signals #{:late-interaction} :limit 10}))]
        (is (= {:index 0} (get-in hits ["urn:c" :best-passage])))))))

(deftest only-results-the-signal-ranked-name-a-passage
  (h/with-context [base]
    (let [ctx (-> (indexed base (sentence-model true) (temp-root) (random-uuid))
                  (assoc-in [:ontology/indexes :passages :fields] [[:attributes :body]]))
          graph (h/graph ctx)]
      (doseq [[uri text] corpus]
        (h/ok! (o/create-concept! ctx graph {:uri uri :label uri :description text :attributes {:body text}})))
      (h/ok! (o/create-concept! ctx graph {:uri "urn:lexical-only" :label "saw" :description "plain words"}))
      (let [hits (by-uri (o/search ctx graph {:query-text "saw" :signals #{:late-interaction :lexical} :limit 10}))]
        (is (contains? hits "urn:lexical-only") "the lexical signal ranks a concept the index does not cover")
        (is (not (contains? (get hits "urn:lexical-only") :best-passage)))
        (is (= "the saw cuts" (get-in hits ["urn:a" :best-passage :text])))))))

(deftest a-reranked-result-keeps-its-best-passage
  (h/with-context [base]
    (let [reverse-uris (reify reranker/Reranker
                         (reranker-id [_] "reverse")
                         (rerank [_ _ candidates]
                           {:status :ok :ranked (mapv (fn [c i] {:uri (:uri c) :score (double i)})
                                                      (reverse candidates) (range (count candidates) 0 -1))}))
          ctx (assoc (indexed base (sentence-model true) (temp-root) (random-uuid))
                     :ontology/rerankers {:reverse reverse-uris})
          graph (h/graph ctx)]
      (add-corpus! ctx graph)
      (let [hits (by-uri (o/search ctx graph {:query-text "saw" :signals #{:late-interaction} :rerank :reverse :limit 10}))]
        (is (every? :rerank-score (vals hits)))
        (is (= "the saw cuts" (get-in hits ["urn:a" :best-passage :text])))))))

(deftest passage-texts-are-stored-with-the-index
  (h/with-context [base]
    (let [root (temp-root)
          store-id (random-uuid)
          encoded (atom 0)
          model (sentence-model true)
          counting (reify li/LateInteractionModel
                     (model-id [_] (li/model-id model))
                     (encode-documents [_ texts] (swap! encoded + (count texts)) (li/encode-documents model texts))
                     (encode-query [_ text] (li/encode-query model text)))
          ctx (indexed base counting root store-id)
          graph (h/graph ctx)]
      (add-corpus! ctx graph)
      (h/ok! (o/catch-up-index! ctx graph :passages))
      (testing "a fresh store over the same directory reads the passages' texts back"
        (let [reopened (indexed base counting root store-id)
              before @encoded
              hits (by-uri (o/search reopened graph {:query-text "glue" :signals #{:late-interaction} :freshness :available :limit 10}))]
          (is (= "then glue sets" (get-in hits ["urn:a" :best-passage :text])))
          (is (= before @encoded) "nothing was encoded again")))
      (testing "an unrelated change reuses the stored passages with their texts"
        (h/ok! (o/create-concept! ctx graph {:uri "urn:d" :label "urn:d" :description "a nail"}))
        (let [hits (by-uri (o/search ctx graph {:query-text "glue" :signals #{:late-interaction} :limit 10}))]
          (is (= "then glue sets" (get-in hits ["urn:a" :best-passage :text]))))))))

(deftest a-passage-text-that-is-not-a-string-is-a-fault
  (h/with-context [base]
    (let [bad (reify li/LateInteractionModel
                (model-id [_] "bad")
                (encode-documents [_ texts] (mapv (fn [_] [{:rows [(float-array [1 0])] :skip (boolean-array 1) :text 42}]) texts))
                (encode-query [_ _] {:rows [(float-array [1 0])]}))
          ctx (indexed base bad (temp-root) (random-uuid))
          graph (h/graph ctx)]
      (h/ok! (o/create-concept! ctx graph {:uri "urn:a" :label "a" :description "a"}))
      (let [r (o/search ctx graph {:query-text "a" :signals #{:late-interaction}})]
        (is (= :cognitect.anomalies/fault (:cognitect.anomalies/category r)) "the signal fails, and with it the search")
        (is (re-find #"late-interaction" (str (:cognitect.anomalies/message r))))))))
