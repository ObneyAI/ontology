(ns ai.obney.ontology.late-interaction-test
  "Late-interaction indexes: token rows from a host-supplied model, ranked by exact MaxSim, kept
   fresh like any derived index. Derived from LateInteractionIndexes."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [ai.obney.ontology.index-store :as index-store]
            [ai.obney.ontology.interface :as o]
            [ai.obney.ontology.late-interaction :as li]
            [ai.obney.ontology.support :as h]))

(defn- row ^floats [word]
  (let [cs (map int (str word))]
    (float-array [(reduce + 0 (map #(Math/sin (double %)) cs))
                  (reduce + 0 (map #(Math/cos (double %)) cs))
                  (/ (count cs) 10.0)
                  (if (str/includes? (str word) "a") 1.0 -0.5)])))

(defn- words [text] (remove str/blank? (str/split (str/lower-case (str text)) #"\s+")))

(defn- word-model
  "Each word a row; passages of at most three words; a word that is only punctuation is a
   skipped position. `encoded` counts document texts encoded."
  [model-name encoded]
  (reify li/LateInteractionModel
    (model-id [_] model-name)
    (encode-documents [_ texts]
      (swap! encoded + (count texts))
      (mapv (fn [text]
              (mapv (fn [chunk] {:rows (mapv row chunk)
                                 :skip (boolean-array (map #(boolean (re-matches #"\p{Punct}+" %)) chunk))})
                    (partition-all 3 (words text))))
            texts))
    (encode-query [_ text] {:rows (mapv row (words text))})))

(defn- dot ^double [^floats a ^floats b] (reduce + 0.0 (map #(* (double %1) (double %2)) a b)))

(defn- reference-score
  "The specification's MaxSim, written plainly: per query row, the best dot over a passage's rows
   with skipped positions counting zero, summed; a concept scores its best passage."
  [query-rows passages]
  (apply max (map (fn [{:keys [rows skip]}]
                    (if (empty? rows)
                      0.0
                      (reduce + 0.0 (for [q query-rows]
                                      (apply max (map-indexed (fn [i d] (if (aget ^booleans skip i) 0.0 (dot q d))) rows))))))
                  passages)))

(defn- temp-root []
  (.toFile (java.nio.file.Files/createTempDirectory "ontology-late-interaction-" (make-array java.nio.file.attribute.FileAttribute 0))))

(defn- indexed [ctx model & {:keys [root store-id] :or {root (temp-root) store-id (random-uuid)}}]
  (assoc ctx :ontology/store-id store-id
         :ontology/index-store (index-store/directory-index-store root)
         :ontology/indexes {:tokens {:kind :late-interaction :fields [:label :description] :model model}}))

(def ^:private corpus
  [["urn:saw" "Saw" "a hand saw cuts timber"]
   ["urn:glue" "Glue" "an adhesive , bonds parts"]
   ["urn:nail" "Nail" "a metal pin driven in"]
   ["urn:plane" "Plane" "a tool that shaves wood flat and smooth"]])

(defn- add-corpus! [ctx graph]
  (doseq [[uri label description] corpus]
    (h/ok! (o/create-concept! ctx graph {:uri uri :label label :description description}))))

(defn- ranked [ctx graph query & {:as extra}]
  (o/search ctx graph (merge {:query-text query :signals #{:late-interaction} :limit 10} extra)))

(deftest the-signal-ranks-by-exact-maxsim-over-the-best-passage
  (h/with-context [base]
    (let [model (word-model "words" (atom 0))
          ctx (indexed base model)
          graph (h/graph ctx)
          query "hand tool for wood"]
      (add-corpus! ctx graph)
      (let [query-rows (:rows (li/encode-query model query))
            expected (->> corpus
                          (map (fn [[uri label description]]
                                 {:uri uri :score (reference-score query-rows (first (li/encode-documents model [(str label " " description)])))}))
                          (sort-by (juxt (comp - :score) :uri))
                          (mapv :uri))]
        (is (= expected (mapv :uri (ranked ctx graph query))))))))

(defn- fixed-model
  "A model whose document rows and query rows are given outright."
  [documents query]
  (reify li/LateInteractionModel
    (model-id [_] "fixed")
    (encode-documents [_ texts] (mapv #(get documents % [{:rows [] :skip (boolean-array 0)}]) texts))
    (encode-query [_ _] {:rows query})))

(deftest skipped-positions-count-zero-and-an-empty-passage-scores-zero
  (h/with-context [base]
    (let [q [(float-array [1.0 0.0])]
          docs {"Negative d" [{:rows [(float-array [-1.0 0.0]) (float-array [-2.0 0.0])] :skip (boolean-array [false false])}]
                "Skipped d" [{:rows [(float-array [-1.0 0.0]) (float-array [9.0 0.0])] :skip (boolean-array [false true])}]
                "Empty d" [{:rows [] :skip (boolean-array 0)}]}
          ctx (indexed base (fixed-model docs q))
          graph (h/graph ctx)]
      (doseq [label ["Negative" "Skipped" "Empty"]]
        (h/ok! (o/create-concept! ctx graph {:uri (str "urn:" label) :label label :description "d"})))
      (is (= ["urn:Empty" "urn:Skipped" "urn:Negative"] (mapv :uri (ranked ctx graph "q")))
          "a skipped position offers 0.0, never its own dot, so the skipped document scores 0.0 like the
           empty one (tied, broken by URI), and the all-negative document stays negative"))))

(deftest a-concept-scores-its-best-passage
  (h/with-context [base]
    (let [q [(float-array [1.0 0.0])]
          docs {"Long d" [{:rows [(float-array [0.1 0.0])] :skip (boolean-array [false])}
                          {:rows [(float-array [5.0 0.0])] :skip (boolean-array [false])}]
                "Short d" [{:rows [(float-array [3.0 0.0])] :skip (boolean-array [false])}]}
          ctx (indexed base (fixed-model docs q))
          graph (h/graph ctx)]
      (doseq [label ["Long" "Short"]]
        (h/ok! (o/create-concept! ctx graph {:uri (str "urn:" label) :label label :description "d"})))
      (is (= ["urn:Long" "urn:Short"] (mapv :uri (ranked ctx graph "q")))))))

(deftest rows-are-encoded-once-per-text
  (h/with-context [base]
    (let [encoded (atom 0)
          ctx (indexed base (word-model "words" encoded))
          graph (h/graph ctx)]
      (add-corpus! ctx graph)
      (h/ok! (o/catch-up-index! ctx graph :tokens))
      (is (= 4 @encoded))
      (h/ok! (o/create-concept! ctx graph {:uri "urn:saw-two" :label "Saw" :description "a hand saw cuts timber"}))
      (h/ok! (o/catch-up-index! ctx graph :tokens))
      (is (= 4 @encoded) "a concept whose text is already indexed reuses its rows"))))

(deftest stored-rows-keep-full-precision-across-processes
  (h/with-context [base]
    (let [root (temp-root) store-id (random-uuid)
          a (indexed base (word-model "words" (atom 0)) :root root :store-id store-id)
          b (indexed base (word-model "words" (atom 0)) :root root :store-id store-id)
          graph (h/graph a)]
      (add-corpus! a graph)
      (let [live (ranked a graph "hand tool for wood")]
        (is (= (mapv (juxt :uri :score) live)
               (mapv (juxt :uri :score) (ranked b graph "hand tool for wood" :freshness :available)))
            "another store instance reads the same rows, so the same scores, exactly")))))

(deftest the-signal-fuses-and-fails-loudly
  (h/with-context [base]
    (let [broken (reify li/LateInteractionModel
                   (model-id [_] "broken")
                   (encode-documents [_ texts] (mapv (fn [_] [{:rows [(float-array [1.0])] :skip (boolean-array [false])}]) texts))
                   (encode-query [_ _] (throw (ex-info "the encoder is down" {}))))
          ctx (indexed base broken)
          graph (h/graph ctx)]
      (add-corpus! ctx graph)
      (testing "a failed signal fails the search"
        (let [r (o/search ctx graph {:query-text "saw" :signals #{:lexical :late-interaction}})]
          (is (= :cognitect.anomalies/fault (:cognitect.anomalies/category r)))
          (is (re-find #"late-interaction" (str (:cognitect.anomalies/message r))))))
      (testing "unless partial results are chosen"
        (let [r (o/search ctx graph {:query-text "saw" :signals #{:lexical :late-interaction} :on-signal-failure :partial})]
          (is (= :failed (get-in r [:signals :late-interaction :status])))
          (is (= "urn:saw" (:uri (first (:results r))))))))))

(deftest the-signal-fuses-with-lexical-ranking
  (h/with-context [base]
    (let [ctx (indexed base (word-model "words" (atom 0)))
          graph (h/graph ctx)]
      (add-corpus! ctx graph)
      (let [lexical (mapv :uri (o/search ctx graph {:query-text "saw" :signals #{:lexical}}))
            fused (mapv :uri (o/search ctx graph {:query-text "saw" :signals #{:lexical :late-interaction}}))]
        (is (= "urn:saw" (first lexical)))
        (is (= (set (map first corpus)) (set fused)) "both signals contribute candidates")))))

(deftest a-late-interaction-index-needs-a-model-and-the-signal-needs-an-index
  (h/with-context [base]
    (let [ctx (assoc (indexed base (word-model "words" (atom 0))) :ontology/indexes {:tokens {:kind :late-interaction :fields [:label]}})
          graph (h/graph ctx)]
      (h/ok! (o/create-concept! ctx graph {:uri "urn:saw" :label "Saw" :description "d"}))
      (is (= :cognitect.anomalies/incorrect (:cognitect.anomalies/category (o/catch-up-index! ctx graph :tokens))))
      (is (= :cognitect.anomalies/incorrect
             (:cognitect.anomalies/category (o/search (dissoc ctx :ontology/indexes) graph {:query-text "saw" :signals #{:late-interaction}}))))
      (is (re-find #"late-interaction"
                   (str (:cognitect.anomalies/message (o/search (dissoc ctx :ontology/indexes) graph {:query-text "saw" :signals #{:late-interaction}}))))))))
