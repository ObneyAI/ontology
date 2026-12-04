(ns ai.obney.ontology.search-cost-test
  "A search draws its candidates from its signals and the graph's indexes and builds full concept
   records only for the results it returns; a collection read with a class and a limit builds
   only the records it returns. The answers do not change: every request below returns what it
   returned before the change, recorded in search_cost_oracle.edn from the code of the time.
   Derived from SearchCostFollowsItsAnswer."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [clojure.walk :as walk]
            [ai.obney.ontology.core.state :as state]
            [ai.obney.ontology.interface :as o]
            [ai.obney.ontology.support :as h]))

(def ^:private oracle-file "test/ai/obney/ontology/search_cost_oracle.edn")

(def ^:private books
  [["history-of-science" "A History of Science" "science past discoveries" 1999 ["urn:cat:science" "urn:cat:history"]]
   ["cooking-basics" "Cooking Basics" "recipes and kitchen technique" 2010 ["urn:cat:cooking"]]
   ["garden-year" "The Garden Year" "growing vegetables through the seasons" 2005 ["urn:cat:gardening"]]
   ["roman-empire" "The Roman Empire" "a history of rome and its emperors" 1985 ["urn:cat:history"]]
   ["cell-biology" "Cell Biology" "science of the living cell" 2015 ["urn:cat:science"]]
   ["bread-book" "The Bread Book" "baking bread at home" 2012 ["urn:cat:cooking"]]
   ["herb-garden" "Herb Garden" "growing herbs and cooking with them" 2008 ["urn:cat:gardening" "urn:cat:cooking"]]
   ["war-and-peace" "War and Peace" "a novel of napoleonic russia" 1869 []]])

(def ^:private authors
  [["curie" "Marie Curie" ["history-of-science" "cell-biology"]]
   ["child" "Julia Child" ["cooking-basics" "bread-book"]]
   ["gibbon" "Edward Gibbon" ["roman-empire"]]
   ["tolstoy" "Leo Tolstoy" ["war-and-peace"]]])

(def ^:private vectors-of
  {"science" [1.0 0.0 0.0] "A History of Science" [0.9 0.1 0.0] "Cell Biology" [0.8 0.2 0.0]
   "The Roman Empire" [0.5 0.5 0.0] "Cooking Basics" [0.0 1.0 0.0] "The Bread Book" [0.1 0.9 0.0]
   "Herb Garden" [0.2 0.7 0.1] "The Garden Year" [0.0 0.3 0.7]})

(defn- uuid-of [name] (java.util.UUID/nameUUIDFromBytes (.getBytes (str "catalogue:" name) "UTF-8")))

(defn- catalogue!
  "A library catalogue under a fixed ontology id and fixed concept ids, so that its reads are the
   same on every run: books, authors and subjects, with authors writing books and books about
   subjects. `padding` more books about nothing make the ontology larger without changing any
   answer."
  ([ctx] (catalogue! ctx 0))
  ([ctx padding]
   (let [oid (h/ok! (o/create-ontology! ctx {:name "Catalogue" :scope :domain :base-uri "urn:cat:" :ontology-id "catalogue"}))
         oid (:ontology-id oid)
         add! (fn [uri label description type attributes]
                (h/ok! (o/create-concept! ctx oid (cond-> {:uri uri :label label :description description :scope :domain
                                                          :entity-type type :concept-id (uuid-of uri)}
                                                   attributes (assoc :attributes attributes)))))
         relate! (fn [from predicate to]
                   (h/ok! (o/create-relationship! ctx {:source-ontology-id oid :source-uri from :target-ontology-id oid
                                                       :target-uri to :predicate predicate :relationship-id (uuid-of (str from predicate to))})))]
     (h/ok! (o/declare-class! ctx oid {:class "Book"}))
     (h/ok! (o/declare-class! ctx oid {:class "Author"}))
     (h/ok! (o/declare-class! ctx oid {:class "Subject"}))
     (h/ok! (o/register-predicate! ctx oid {:predicate "urn:cat:wrote" :policy {}}))
     (h/ok! (o/register-predicate! ctx oid {:predicate "urn:cat:about" :policy {}}))
     (doseq [[id label description year _] books]
       (add! (str "urn:cat:" id) label description "Book" {:year year :shelf {:floor (if (< year 2000) 1 2)}}))
     (doseq [[id label description] [["science" "Science" "natural knowledge"] ["history" "History" "the past"]
                                     ["cooking" "Cooking" "food preparation"] ["gardening" "Gardening" "growing plants"]]]
       (add! (str "urn:cat:" id) label description "Subject" nil))
     (doseq [[id label _] authors] (add! (str "urn:cat:" id) label (str label " writes") "Author" nil))
     (doseq [[id _ _ _ subjects] books, subject subjects] (relate! (str "urn:cat:" id) "urn:cat:about" subject))
     (doseq [[id _ written] authors, book written] (relate! (str "urn:cat:" id) "urn:cat:wrote" (str "urn:cat:" book)))
     (relate! "urn:cat:history" "skos:broader" "urn:cat:science")
     (doseq [n (range padding)]
       (add! (format "urn:cat:pad-%04d" n) (str "Padding " n) "filler volume" "Book" {:year 1900}))
     oid)))

(defn- context [] (h/with-vector-index (h/context) vectors-of))

(def ^:private requests
  {:keyword {:query-text "history of science" :signals #{:lexical}}
   :bm25 {:query-text "history of science" :signals #{:lexical} :lexical-method :bm25}
   :graph {:seed-uris ["urn:cat:curie" "urn:cat:child"] :signals #{:graph} :max-depth 2}
   :graph-weighted {:seed-uris ["urn:cat:curie"] :signals #{:graph} :max-depth 3
                    :graph-options {:weights {"urn:cat:wrote" 0.5 "urn:cat:about" 0.25} :decay 0.8}}
   :embedding {:query-text "science" :signals #{:embedding}}
   :every-signal {:query-text "cooking" :seed-uris ["urn:cat:child"] :limit 5}
   :limited {:query-text "history of science" :seed-uris ["urn:cat:gibbon"] :limit 2}
   :classes {:query-text "history science cooking" :classes ["Book"] :signals #{:lexical :embedding}}
   :exclude-classes {:query-text "history science cooking" :exclude-classes ["Author"] :signals #{:lexical}}
   :related {:query-text "history science cooking" :signals #{:lexical}
             :related [{:property "urn:cat:about" :direction :outgoing :concepts ["urn:cat:cooking"]}]}
   :attributes {:query-text "history science cooking garden" :signals #{:lexical}
                :attributes [{:path [:shelf :floor] :values [1]}]}
   :filtered-graph {:seed-uris ["urn:cat:curie"] :signals #{:graph} :max-depth 3 :classes ["Book"]}
   :floors-and-windows {:query-text "history of science cooking" :signals #{:lexical :embedding}
                        :min-scores {:lexical 2} :windows {:embedding 3}}
   :partial {:query-text "history of science" :seed-uris ["urn:cat:curie"] :on-signal-failure :partial}
   :nothing {:query-text "zebra" :signals #{:lexical}}})

(defn- normalized
  "A search answer without the timestamps a run stamps its concepts with."
  [answer]
  (walk/postwalk #(if (map? %) (dissoc % :created-at :updated-at) %) answer))

(defn- answers [ctx oid]
  (into (sorted-map) (map (fn [[name request]] [name (normalized (o/search ctx oid request))])) requests))

(defn record-oracle!
  "Write today's answers to the oracle file. Run once, against the code whose answers are to be kept."
  []
  (h/with-context [ctx0]
    (let [ctx (merge ctx0 (select-keys (context) [:ontology/store-id :ontology/index-store :ontology/indexes]))
          oid (catalogue! ctx)]
      (spit oracle-file (with-out-str (binding [*print-length* nil] (prn (answers ctx oid))))))))

(defn- records-built [f]
  (let [built (atom 0)]
    (binding [state/*record-built* (fn [_] (swap! built inc))] (f))
    @built))

(defmacro ^:private with-catalogue [[ctx oid & [padding]] & body]
  `(h/with-context [ctx0#]
     (let [~ctx (merge ctx0# (select-keys (context) [:ontology/store-id :ontology/index-store :ontology/indexes]))
           ~oid (catalogue! ~ctx ~(or padding 0))]
       ~@body)))

(deftest every-request-returns-what-it-returned-before
  (with-catalogue [ctx oid]
    (let [recorded (edn/read-string (slurp oracle-file))
          now (answers ctx oid)]
      (is (= (set (keys requests)) (set (keys recorded))))
      (doseq [[name answer] recorded]
        (is (= answer (get now name)) (str name)))
      (is (every? seq (map recorded [:keyword :bm25 :graph :graph-weighted :embedding :every-signal :classes :related :attributes]))
          "the requests reach something, so the comparison compares something"))))

(deftest a-search-builds-records-only-for-its-results
  "The first search through an embedding index builds the index's coverage of the whole ontology,
   once; that is the index's cost, not the search's, so it is warmed first."
  (with-catalogue [ctx oid 200]
    (o/search ctx oid (:embedding requests))
    (doseq [[name request] (dissoc requests :partial)]
      (let [results (atom nil)
            built (records-built #(reset! results (o/search ctx oid request)))]
        (is (= (count @results) built) (str name " builds a record for each result and no other"))))
    (let [results (atom nil)
          built (records-built #(reset! results (:results (o/search ctx oid (:partial requests)))))]
      (is (= (count @results) built) "a search that reports its signals too"))))

(deftest a-collection-read-with-a-class-and-a-limit-builds-only-the-records-it-returns
  (with-catalogue [ctx oid 200]
    (let [page (atom nil)
          built (records-built #(reset! page (o/get-concepts ctx {:ontology-id oid :class "Book" :limit 5})))]
      (is (= 5 (count @page)))
      (is (= 5 built)))))


