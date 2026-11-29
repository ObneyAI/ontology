(ns ai.obney.ontology.index-field-paths-test
  "An index field may be a path into a concept, such as a value held in its attributes. Derived
   from DerivedIndexes."
  (:require [clojure.set :as set]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [ai.obney.ontology.embedder :as embedder]
            [ai.obney.ontology.index-store :as index-store]
            [ai.obney.ontology.interface :as o]
            [ai.obney.ontology.late-interaction :as li]
            [ai.obney.ontology.support :as h]))

(defn- category [result] (:cognitect.anomalies/category result))

(defn- marker-vector [text]
  (let [t (str/lower-case (str text))
        n #(double (+ 0.1 (count (re-seq (re-pattern %) t))))]
    [(n "saw") (n "glue") (n "nail")]))

(defn- recording-embedder
  "A text's vector is its counts of a few marker words. `seen` receives every text embedded."
  [seen]
  (reify embedder/Embedder
    (model-id [_] "markers")
    (embed-texts [_ texts]
      (swap! seen into texts)
      (mapv marker-vector texts))))

(defn- temp-root []
  (.toFile (java.nio.file.Files/createTempDirectory "ontology-field-paths-" (make-array java.nio.file.attribute.FileAttribute 0))))

(defn- indexed [ctx definition]
  (assoc ctx
         :ontology/store-id (random-uuid)
         :ontology/index-store (index-store/directory-index-store (temp-root))
         :ontology/indexes {:notes definition}))

(defn- top [ctx graph q signal]
  (mapv :uri (o/search ctx graph {:query-text q :signals #{signal}})))

(deftest a-field-may-be-a-path-into-the-concept
  (h/with-context [base]
    (let [seen (atom [])
          ctx (indexed base {:kind :vector :fields [:label [:attributes :notes :summary]] :embedder (recording-embedder seen)})
          graph (h/graph ctx)]
      (h/ok! (o/create-concept! ctx graph {:uri "urn:a" :label "Fixing" :description "no marker here"
                                           :attributes {:notes {:summary "glue glue"}}}))
      (h/ok! (o/create-concept! ctx graph {:uri "urn:b" :label "Cutting" :description "glue glue glue"
                                           :attributes {:notes {:summary "saw"}}}))
      (h/ok! (o/create-concept! ctx graph {:uri "urn:c" :label "Plain" :description "glue"}))
      (is (= "urn:a" (first (top ctx graph "glue" :embedding))) "the attribute's text is indexed, the description is not")
      (is (set/subset? #{"Fixing glue glue" "Cutting saw" "Plain"} (set @seen))
          "the fields' text joined in order; a value absent at a path gives none")
      (is (not-any? #(str/includes? % "marker") @seen)))))

(deftest a-path-may-name-string-keys
  (h/with-context [base]
    (let [seen (atom [])
          ctx (indexed base {:kind :vector :fields [[:attributes "notes" "summary"]] :embedder (recording-embedder seen)})
          graph (h/graph ctx)]
      (h/ok! (o/create-concept! ctx graph {:uri "urn:a" :description "plain" :label "A" :attributes {"notes" {"summary" "nail nail"}}}))
      (h/ok! (o/create-concept! ctx graph {:uri "urn:b" :description "plain" :label "B" :attributes {"notes" {"summary" "saw"}}}))
      (is (= "urn:a" (first (top ctx graph "nail" :embedding))))
      (is (set/subset? #{"nail nail" "saw"} (set @seen))))))

(deftest a-changed-value-at-a-path-is-caught-up
  (h/with-context [base]
    (let [seen (atom [])
          ctx (indexed base {:kind :vector :fields [[:attributes :notes :summary]] :embedder (recording-embedder seen)})
          graph (h/graph ctx)
          {:keys [concept-id]} (h/ok! (o/create-concept! ctx graph {:uri "urn:a" :description "plain" :label "A" :attributes {:notes {:summary "saw"}}}))]
      (h/ok! (o/create-concept! ctx graph {:uri "urn:b" :description "plain" :label "B" :attributes {:notes {:summary "glue"}}}))
      (is (= "urn:a" (first (top ctx graph "saw" :embedding))))
      (h/ok! (o/update-concept! ctx graph concept-id {:changes {:attributes {:notes {:summary "nail nail"}}}}))
      (is (= "urn:a" (first (top ctx graph "nail" :embedding))) "the next search sees the new value")
      (is (some #{"nail nail"} @seen)))))

(deftest a-concept-with-no-value-at-any-field-is-not-covered
  (h/with-context [base]
    (let [ctx (indexed base {:kind :vector :fields [[:attributes :notes :summary]] :embedder (recording-embedder (atom []))})
          graph (h/graph ctx)]
      (h/ok! (o/create-concept! ctx graph {:uri "urn:a" :description "plain" :label "A" :attributes {:notes {:summary "saw"}}}))
      (h/ok! (o/create-concept! ctx graph {:uri "urn:b" :description "plain" :label "B"}))
      (h/ok! (o/create-concept! ctx graph {:uri "urn:c" :description "plain" :label "C" :attributes {:notes {}}}))
      (h/ok! (o/create-concept! ctx graph {:uri "urn:d" :description "plain" :label "D" :attributes {:notes {:summary "   "}}}))
      (is (= ["urn:a"] (top ctx graph "saw" :embedding))))))

(defn- word-row ^floats [word]
  (float-array [(if (= word "saw") 1.0 0.0) (if (= word "glue") 1.0 0.0) 0.1]))

(defn- recording-model
  "Each word a row, one passage per text. `seen` receives every document text encoded."
  [seen]
  (reify li/LateInteractionModel
    (model-id [_] "words")
    (encode-documents [_ texts]
      (swap! seen into texts)
      (mapv (fn [text]
              (let [ws (str/split (str/lower-case text) #"\s+")]
                [{:rows (mapv word-row ws) :skip (boolean-array (count ws))}]))
            texts))
    (encode-query [_ text] {:rows (mapv word-row (str/split (str/lower-case text) #"\s+"))})))

(deftest a-late-interaction-index-reads-a-path-too
  (h/with-context [base]
    (let [seen (atom [])
          ctx (indexed base {:kind :late-interaction :fields [:label [:attributes :notes :summary]] :model (recording-model seen)})
          graph (h/graph ctx)]
      (h/ok! (o/create-concept! ctx graph {:uri "urn:a" :label "Fixing" :description "saw" :attributes {:notes {:summary "glue"}}}))
      (h/ok! (o/create-concept! ctx graph {:uri "urn:b" :label "Cutting" :description "glue" :attributes {:notes {:summary "saw"}}}))
      (is (= "urn:a" (first (top ctx graph "glue" :late-interaction))))
      (is (set/subset? #{"Fixing glue" "Cutting saw"} (set @seen))))))

(deftest an-ill-formed-field-is-rejected
  (h/with-context [base]
    (let [ok (indexed base {:kind :vector :fields [:label] :embedder (recording-embedder (atom []))})
          graph (h/graph ok)]
      (h/ok! (o/create-concept! ok graph {:uri "urn:a" :description "plain" :label "saw"}))
      (doseq [fields [[[]] [["attributes" :notes]] [[:attributes 3]] [[:attributes {:k 1}]] [3] ["label"]]]
        (testing (pr-str fields)
          (let [ctx (assoc-in ok [:ontology/indexes :notes :fields] fields)]
            (is (= :cognitect.anomalies/incorrect (category (o/catch-up-index! ctx graph :notes))))
            (is (= :cognitect.anomalies/incorrect (category (o/search ctx graph {:query-text "saw" :signals #{:embedding}}))))))))))
