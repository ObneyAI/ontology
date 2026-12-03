(ns ai.obney.ontology.search-filters-test
  "A search may leave out the instances of classes (:exclude-classes), require relationships
   (:related) and require attribute values (:attributes). Each filter acts on every signal's
   candidates before its floor and window, before fusion and before the limit, so ranks run
   1..k among the filtered candidates. Runs on the in-memory and SQLite stores always, and on
   Postgres when ONTOLOGY_TEST_POSTGRES names a server as host:port:database:user:password.
   Derived from SignalSelection and SearchValidityAndDeterminism."
  (:require [clojure.set :as set]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [ai.obney.grain.event-store-v3.interface :as es]
            [ai.obney.grain.event-store-postgres-v3.interface]
            [ai.obney.grain.event-store-sqlite-v3.interface]
            [ai.obney.ontology.interface :as o]
            [ai.obney.ontology.late-interaction :as li]
            [ai.obney.ontology.support :as h]))

(defn- postgres-conn []
  (when-let [spec (not-empty (System/getenv "ONTOLOGY_TEST_POSTGRES"))]
    (let [[host port database user password] (str/split spec #":")]
      {:type :postgres :server-name host :port-number (parse-long port) :database-name database
       :username user :password password})))

(defn- backends []
  (cond-> [[:in-memory (fn [] {:type :in-memory})]
           [:sqlite (fn [] {:type :sqlite
                            :database-file (.getAbsolutePath (doto (java.io.File/createTempFile "search-filters" ".db")
                                                               (.deleteOnExit)))})]]
    (postgres-conn) (conj [:postgres postgres-conn])))

(defmacro ^:private on-every-store [[ctx] & body]
  `(doseq [[backend# conn#] (backends)]
     (testing (name backend#)
       (let [raw# (es/start {:conn (conn#) :event-pubsub nil :logger nil})
             ~ctx (workshop-context {:event-store raw# :tenant-id (random-uuid)})]
         (try ~@body (finally (es/stop raw#)))))))

(defn- uris [results] (mapv :uri results))
(defn- category [result] (:cognitect.anomalies/category result))

(def ^:private order
  "The labels in the order every ranking signal gives them, best first."
  ["Oak" "Pine" "Drill" "Plane" "Saw" "Chisel" "Hammer"])

(def ^:private vectors-of
  (into {"timber" [1.0 0.0 0.0]}
        (map-indexed (fn [i label] [label [(- 1.0 (* 0.1 i)) (* 0.1 i) 0.0]])) order))

(def ^:private li-values
  (into {} (map-indexed (fn [i label] [label (- 0.9 (* 0.1 i))])) order))

(defn- li-model []
  (reify li/LateInteractionModel
    (model-id [_] "search-filters")
    (encode-documents [_ texts]
      (mapv (fn [t] [{:rows [(float-array [(double (li-values t))])] :skip (boolean-array 1)}]) texts))
    (encode-query [_ _] {:rows [(float-array [1.0])]})))

(defn- workshop-context [base]
  (assoc-in (h/with-vector-index base vectors-of)
            [:ontology/indexes :tokens] {:kind :late-interaction :fields [:label] :model (li-model)}))

(defn- workshop
  "Tools (a saw and a chisel are hand tools, which are tools) and materials, all about timber.
   Saw and chisel cut (a kind of working) oak and pine; the drill works oak; the saw pairs with
   the chisel (symmetric). Grades are attributes; the plane has none and only some tools have a
   nested kind."
  [ctx]
  (let [graph (h/graph ctx)
        add! (fn [label type attributes]
               (h/ok! (o/create-concept! ctx graph (cond-> {:uri (str "urn:" (str/lower-case label)) :label label
                                                           :description "about timber" :entity-type type}
                                                      attributes (assoc :attributes attributes)))))
        relate! (fn [from predicate to]
                  (h/ok! (o/create-relationship! ctx {:source-ontology-id graph :source-uri (str "urn:" from)
                                                      :target-ontology-id graph :target-uri (str "urn:" to)
                                                      :predicate predicate})))]
    (h/ok! (o/declare-class! ctx graph {:class "Tool"}))
    (h/ok! (o/declare-class! ctx graph {:class "HandTool" :super-classes ["Tool"]}))
    (h/ok! (o/declare-class! ctx graph {:class "Material"}))
    (h/ok! (o/register-predicate! ctx graph {:predicate "urn:fixture:works" :policy {}}))
    (h/ok! (o/register-predicate! ctx graph {:predicate "urn:fixture:cuts" :policy {:refines ["urn:fixture:works"]}}))
    (h/ok! (o/register-predicate! ctx graph {:predicate "urn:fixture:pairsWith" :policy {:symmetric? true}}))
    (add! "Oak" "Material" {:grade 1})
    (add! "Pine" "Material" nil)
    (add! "Drill" "Tool" {:grade 3})
    (add! "Plane" "Tool" nil)
    (add! "Saw" "HandTool" {:grade 3 :meta {:kind "steel"}})
    (add! "Chisel" "HandTool" {:grade 2 :meta {:kind "steel"}})
    (add! "Hammer" "Tool" {:grade 1 :meta {:kind "iron"}})
    (relate! "saw" "urn:fixture:cuts" "oak")
    (relate! "chisel" "urn:fixture:cuts" "pine")
    (relate! "drill" "urn:fixture:works" "oak")
    (relate! "saw" "urn:fixture:pairsWith" "chisel")
    graph))

(defn- signal-requests
  "A request for each signal alone, ranking every concept the signal can reach."
  []
  {:lexical {:query-text "timber" :signals #{:lexical}}
   :bm25 {:query-text "timber" :signals #{:lexical} :lexical-method :bm25}
   :graph {:seed-uris ["urn:oak" "urn:pine" "urn:plane"] :signals #{:graph} :max-depth 3}
   :embedding {:query-text "timber" :signals #{:embedding}}
   :late-interaction {:query-text "timber" :signals #{:late-interaction}}})

(defn- ranks-one-to-k [results]
  (every? true? (map-indexed (fn [i r] (< (Math/abs (- (:score r) (/ 1.0 (+ 61 i)))) 1e-12)) results)))

(deftest excluded-classes-remove-instances-of-those-classes-and-their-subclasses
  (on-every-store [ctx]
    (let [graph (workshop ctx)
          search (fn [request] (o/search ctx graph (merge {:query-text "timber" :signals #{:embedding} :limit 10} request)))]
      (is (= ["urn:oak" "urn:pine" "urn:drill" "urn:plane" "urn:saw" "urn:chisel" "urn:hammer"] (uris (search {}))) "unfiltered")
      (testing "a class named with one of its sub-classes left out"
        (let [results (search {:classes ["Tool"] :exclude-classes ["HandTool"]})]
          (is (= ["urn:drill" "urn:plane" "urn:hammer"] (uris results)))
          (is (ranks-one-to-k results) "ranks are 1..k among what remains")))
      (testing "the top k of what remains fills k"
        (let [results (search {:classes ["Tool"] :exclude-classes ["HandTool"] :limit 2})]
          (is (= ["urn:drill" "urn:plane"] (uris results)))
          (is (ranks-one-to-k results))))
      (testing "excluding a class excludes its sub-classes"
        (is (= ["urn:oak" "urn:pine"] (uris (search {:exclude-classes ["Tool"]})))))
      (testing "without :classes"
        (is (= ["urn:oak" "urn:pine" "urn:drill" "urn:plane" "urn:hammer"] (uris (search {:exclude-classes ["HandTool"]})))))
      (testing "several excluded classes"
        (is (= ["urn:oak" "urn:pine"] (uris (search {:exclude-classes ["HandTool" "Tool"]}))))))))

(deftest a-relationship-requirement-keeps-candidates-with-such-a-relationship-in-the-direction-named
  (on-every-store [ctx]
    (let [graph (workshop ctx)
          search (fn [related] (uris (o/search ctx graph {:query-text "timber" :signals #{:embedding} :limit 10 :related related})))]
      (testing "outgoing: the candidate is the subject"
        (is (= ["urn:saw" "urn:chisel"] (search [{:property "urn:fixture:cuts" :direction :outgoing}]))))
      (testing "incoming: the candidate is the object"
        (is (= ["urn:oak" "urn:pine"] (search [{:property "urn:fixture:cuts" :direction :incoming}]))))
      (testing "a relationship through a sub-property counts for its property"
        (is (= ["urn:drill" "urn:saw" "urn:chisel"] (search [{:property "urn:fixture:works" :direction :outgoing}]))
            "the drill works directly; the saw and chisel cut, and cutting refines working")
        (is (= ["urn:oak" "urn:pine"] (search [{:property "urn:fixture:works" :direction :incoming}]))))
      (testing "a symmetric property counts in both directions, as reads report it"
        (is (= ["urn:saw" "urn:chisel"] (search [{:property "urn:fixture:pairsWith" :direction :outgoing}])))
        (is (= ["urn:saw" "urn:chisel"] (search [{:property "urn:fixture:pairsWith" :direction :incoming}]))))
      (testing "several requirements must all hold"
        (is (= ["urn:saw"] (search [{:property "urn:fixture:cuts" :direction :outgoing}
                                    {:property "urn:fixture:cuts" :direction :outgoing :concepts ["urn:oak"]}])))
        (is (= ["urn:saw" "urn:chisel"] (search [{:property "urn:fixture:cuts" :direction :outgoing}
                                                 {:property "urn:fixture:pairsWith" :direction :outgoing}])))
        (is (= [] (search [{:property "urn:fixture:cuts" :direction :incoming}
                           {:property "urn:fixture:cuts" :direction :outgoing}]))))
      (testing "no candidate has such a relationship"
        (is (= [] (search [{:property "urn:fixture:cuts" :direction :outgoing :concepts ["urn:plane"]}])))))))

(deftest a-relationship-requirement-may-name-the-concepts-at-the-other-end
  (on-every-store [ctx]
    (let [graph (workshop ctx)
          search (fn [related] (uris (o/search ctx graph {:query-text "timber" :signals #{:embedding} :limit 10 :related related})))]
      (testing "the tools that work on oak (through a sub-property too)"
        (is (= ["urn:drill" "urn:saw"] (search [{:property "urn:fixture:works" :direction :outgoing :concepts ["urn:oak"]}]))))
      (testing "only what cuts oak"
        (is (= ["urn:saw"] (search [{:property "urn:fixture:cuts" :direction :outgoing :concepts ["urn:oak"]}]))))
      (testing "any of several concepts"
        (is (= ["urn:drill" "urn:saw" "urn:chisel"]
               (search [{:property "urn:fixture:works" :direction :outgoing :concepts ["urn:oak" "urn:pine"]}]))))
      (testing "incoming: what is cut by the saw"
        (is (= ["urn:oak"] (search [{:property "urn:fixture:cuts" :direction :incoming :concepts ["urn:saw"]}]))))
      (testing "a concept that is not at the other end"
        (is (= [] (search [{:property "urn:fixture:cuts" :direction :outgoing :concepts ["urn:hammer"]}])))))))

(deftest an-attribute-requirement-keeps-candidates-whose-value-at-the-path-is-allowed
  (on-every-store [ctx]
    (let [graph (workshop ctx)
          search (fn [attributes] (uris (o/search ctx graph {:query-text "timber" :signals #{:embedding} :limit 10 :attributes attributes})))]
      (is (= ["urn:drill" "urn:saw"] (search [{:path [:grade] :values [3]}])))
      (is (= ["urn:oak" "urn:drill" "urn:saw" "urn:hammer"] (search [{:path [:grade] :values [1 3]}])) "any of several values")
      (testing "a nested path"
        (is (= ["urn:saw" "urn:chisel"] (search [{:path [:meta :kind] :values ["steel"]}])))
        (is (= ["urn:hammer"] (search [{:path [:meta :kind] :values ["iron"]}]))))
      (testing "a string key names the same attribute"
        (is (= ["urn:saw" "urn:chisel"] (search [{:path ["meta" "kind"] :values ["steel"]}]))))
      (testing "an absent value counts as nil: it matches only when nil is allowed"
        (is (= ["urn:pine" "urn:plane"] (search [{:path [:grade] :values [nil]}])) "no attributes, or no grade")
        (is (= ["urn:oak" "urn:pine" "urn:plane" "urn:hammer"] (search [{:path [:grade] :values [nil 1]}])))
        (is (= ["urn:oak" "urn:pine" "urn:drill" "urn:plane" "urn:hammer"]
               (search [{:path [:meta :kind] :values [nil "iron"]}]))
            "a nested path absent at any step is nil"))
      (testing "several requirements must all hold"
        (is (= ["urn:saw"] (search [{:path [:grade] :values [3]} {:path [:meta :kind] :values ["steel"]}])))))))

(def ^:private filters
  "Each filter and the concepts it keeps."
  {:exclude-classes [{:exclude-classes ["HandTool"]} #{"urn:oak" "urn:pine" "urn:drill" "urn:plane" "urn:hammer"}]
   :related [{:related [{:property "urn:fixture:works" :direction :outgoing}]} #{"urn:drill" "urn:saw" "urn:chisel"}]
   :attributes [{:attributes [{:path [:grade] :values [1 3]}]} #{"urn:oak" "urn:drill" "urn:saw" "urn:hammer"}]})

(deftest filters-apply-in-every-signal-before-the-floor-the-window-and-fusion
  (on-every-store [ctx]
    (let [graph (workshop ctx)
          search (fn [request] (o/search ctx graph (merge {:limit 10} request)))]
      (doseq [[signal request] (signal-requests)
              [filter-name [filter-request kept]] filters
              :let [unfiltered (uris (search request))
                    expected (filterv kept unfiltered)]]
        (testing (str (name signal) " / " (name filter-name))
          (is (seq expected) "the fixture leaves something to rank")
          (is (< (count expected) (count unfiltered)) "the filter removes something")
          (let [filtered (search (merge request filter-request))]
            (is (= (set expected) (set (uris filtered))) "exactly the kept candidates")
            (when-not (= :bm25 signal)
              (is (= expected (uris filtered)) "in the order the signal gave them (BM25 weighs terms over the candidates, so its order may differ)")))
          (testing "a window of 1 enters the best filtered candidate, not the best candidate"
            (let [signal-key (first (:signals request))
                  windowed (search (merge request filter-request {:windows {signal-key 1}}))]
              (is (= 1 (count windowed)))
              (is (kept (:uri (first windowed))))
              (when-not (= :bm25 signal)
                (is (= (first expected) (:uri (first windowed)))))))
          (testing "ranks run 1..k among the filtered candidates"
            (when (#{:embedding :late-interaction :lexical} signal)
              (let [results (search (merge request filter-request {:limit 2}))]
                (is (= 2 (count results)) "the top k of what remains fills k")
                (is (ranks-one-to-k results)))))))
      (testing "the floor applies after the filter, then the window: Drill 0.7, Plane 0.6, Saw 0.5, Chisel 0.4, Hammer 0.3, so the floor drops Hammer and the window keeps two"
        (let [request (merge (:late-interaction (signal-requests))
                             {:exclude-classes ["Material"]
                              :min-scores {:late-interaction 0.35} :windows {:late-interaction 2}})]
          (is (= ["urn:drill" "urn:plane"] (uris (search request))))))
      (testing "a filter that removes everything a signal ranks leaves that signal empty"
        (is (= [] (search (merge (:late-interaction (signal-requests)) {:classes ["Material"] :exclude-classes ["Material"]})))))
      (testing "fused, a filter leaves the same candidates in each signal"
        (let [results (search {:query-text "timber" :seed-uris ["urn:oak"] :exclude-classes ["HandTool"]
                               :signals #{:lexical :graph :embedding :late-interaction}})]
          (is (= #{"urn:oak" "urn:pine" "urn:drill" "urn:plane" "urn:hammer"} (set (uris results))))
          (is (every? (fn [r] (every? #{:lexical :graph :embedding :late-interaction} (keys (:signal-scores r)))) results)))))))

(deftest every-invalid-filter-is-rejected-by-name
  (on-every-store [ctx]
    (let [graph (workshop ctx)
          refused (fn [request] (o/search ctx graph (merge {:query-text "timber" :signals #{:lexical}} request)))
          rejects (fn [request & fragments]
                    (let [result (refused request)]
                      (and (= :cognitect.anomalies/incorrect (category result))
                           (every? #(str/includes? (pr-str result) %) fragments))))]
      (testing ":exclude-classes"
        (is (rejects {:exclude-classes ["Nothing"]} "exclude-classes" "Nothing") "an unknown class")
        (is (rejects {:exclude-classes ["Tool" "Gadget"]} "exclude-classes" "Gadget") "one unknown among known")
        (is (rejects {:exclude-classes []} "exclude-classes") "empty")
        (is (rejects {:exclude-classes [""]} "exclude-classes") "blank")
        (is (rejects {:exclude-classes "Tool"} "exclude-classes") "not a collection")
        (is (nil? (category (refused {:exclude-classes ["Tool"]}))) "a declared class"))
      (testing ":related"
        (is (rejects {:related [{:property "urn:fixture:unknown" :direction :outgoing}]} "related" "urn:fixture:unknown") "an unknown property")
        (is (rejects {:related [{:property "urn:fixture:cuts" :direction :sideways}]} "related" "direction" ":sideways") "an invalid direction")
        (is (rejects {:related [{:property "urn:fixture:cuts" :direction :both}]} "related" "direction") "both is not a direction here")
        (is (rejects {:related [{:property "urn:fixture:cuts"}]} "related" "direction") "no direction")
        (is (rejects {:related [{:direction :outgoing}]} "related" "property") "no property")
        (is (rejects {:related []} "related") "empty")
        (is (rejects {:related {:property "urn:fixture:cuts" :direction :outgoing}} "related") "not a vector")
        (is (rejects {:related ["urn:fixture:cuts"]} "related") "not a map")
        (is (rejects {:related [{:property "urn:fixture:cuts" :direction :outgoing :concepts []}]} "related" "concepts") "empty concepts")
        (is (rejects {:related [{:property "urn:fixture:cuts" :direction :outgoing :concepts [""]}]} "related" "concepts") "blank concept")
        (is (rejects {:related [{:property "urn:fixture:cuts" :direction :outgoing :extra 1}]} "related" "extra") "an unknown key")
        (is (nil? (category (refused {:related [{:property "skos:related" :direction :outgoing}]}))) "a built-in property")
        (is (nil? (category (refused {:related [{:property "urn:fixture:cuts" :direction :outgoing :concepts ["urn:nowhere"]}]})))
            "an unknown concept at the far end is a requirement nothing meets"))
      (testing ":attributes"
        (is (rejects {:attributes []} "attributes") "empty")
        (is (rejects {:attributes {:path [:grade] :values [1]}} "attributes") "not a vector")
        (is (rejects {:attributes [{:values [1]}]} "attributes" "path") "no path")
        (is (rejects {:attributes [{:path [] :values [1]}]} "attributes" "path") "empty path")
        (is (rejects {:attributes [{:path :grade :values [1]}]} "attributes" "path") "path not a vector")
        (is (rejects {:attributes [{:path [1] :values [1]}]} "attributes" "path") "a step that is no key")
        (is (rejects {:attributes [{:path [:grade]}]} "attributes" "values") "no values")
        (is (rejects {:attributes [{:path [:grade] :values []}]} "attributes" "values") "empty values")
        (is (rejects {:attributes [{:path [:grade] :values [1] :extra 1}]} "attributes" "extra") "an unknown key")
        (is (nil? (category (refused {:attributes [{:path [:grade] :values [nil]}]}))))))))

(deftest a-relationship-requirement-may-name-several-properties-any-of-which-counts
  (on-every-store [ctx]
    (let [graph (workshop ctx)
          search (fn [related] (uris (o/search ctx graph {:query-text "timber" :signals #{:embedding} :limit 10 :related related})))
          any-of (fn [properties & {:as more}] [(merge {:properties properties :direction :outgoing} more)])]
      (testing "a candidate with a relationship through any named property stays"
        (is (= ["urn:saw" "urn:chisel"] (search (any-of ["urn:fixture:cuts" "urn:fixture:pairsWith"]))))
        (is (= ["urn:drill" "urn:saw" "urn:chisel"] (search (any-of ["urn:fixture:pairsWith" "urn:fixture:works"])))
            "the second property, and its sub-property, count too")
        (is (= ["urn:drill" "urn:saw" "urn:chisel"] (search (any-of ["urn:fixture:works" "urn:fixture:cuts"]))) "in any order"))
      (testing "one property in a collection is that property"
        (is (= (search [{:property "urn:fixture:cuts" :direction :outgoing}])
               (search (any-of ["urn:fixture:cuts"])))))
      (testing "the direction and the far end apply to every property named"
        (is (= ["urn:oak" "urn:pine"] (search (any-of ["urn:fixture:cuts" "urn:fixture:works"] :direction :incoming))))
        (is (= ["urn:drill" "urn:saw"]
               (search (any-of ["urn:fixture:cuts" "urn:fixture:works"] :concepts ["urn:oak"])))))
      (testing "every requirement must still hold"
        (is (= ["urn:saw" "urn:chisel"]
               (search (into (any-of ["urn:fixture:cuts" "urn:fixture:works"])
                             (any-of ["urn:fixture:pairsWith"])))))))))

(deftest a-requirement-names-its-properties-in-one-way-and-every-name-must-be-declared
  (on-every-store [ctx]
    (let [graph (workshop ctx)
          refused (fn [requirement] (o/search ctx graph {:query-text "timber" :signals #{:lexical} :related [requirement]}))
          rejects (fn [requirement & fragments]
                    (let [result (refused requirement)]
                      (and (= :cognitect.anomalies/incorrect (category result))
                           (every? #(str/includes? (pr-str result) %) fragments))))]
      (is (rejects {:properties ["urn:fixture:cuts" "urn:fixture:unknown"] :direction :outgoing} "related" "urn:fixture:unknown")
          "one unknown name among known ones")
      (is (rejects {:properties [] :direction :outgoing} "related" "properties") "empty")
      (is (rejects {:properties "urn:fixture:cuts" :direction :outgoing} "related" "properties") "not a collection")
      (is (rejects {:properties [""] :direction :outgoing} "related" "properties") "blank name")
      (is (rejects {:property "urn:fixture:cuts" :properties ["urn:fixture:works"] :direction :outgoing} "related" "property" "properties")
          "both forms at once")
      (is (rejects {:direction :outgoing} "related" "property") "neither form")
      (is (nil? (category (refused {:properties ["urn:fixture:cuts" "skos:related"] :direction :outgoing}))) "declared and built-in names"))))
