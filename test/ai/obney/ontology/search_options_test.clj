(ns ai.obney.ontology.search-options-test
  "A search may be limited to the instances of some classes, and its graph signal may be given
   the options expand takes. The class filter applies to every signal before fusion, reranking and
   the limit, on every supported store: the in-memory and SQLite stores always, and Postgres when
   ONTOLOGY_TEST_POSTGRES names a server as host:port:database:user:password. The graph signal
   with options ranks exactly as expand with the same options. Derived from SignalSelection and
   SearchValidityAndDeterminism."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [ai.obney.grain.event-store-v3.interface :as es]
            [ai.obney.grain.event-store-postgres-v3.interface]
            [ai.obney.grain.event-store-sqlite-v3.interface]
            [ai.obney.ontology.interface :as o]
            [ai.obney.ontology.support :as h]))

(defn- postgres-conn []
  (when-let [spec (not-empty (System/getenv "ONTOLOGY_TEST_POSTGRES"))]
    (let [[host port database user password] (str/split spec #":")]
      {:type :postgres :server-name host :port-number (parse-long port) :database-name database
       :username user :password password})))

(defn- backends []
  (cond-> [[:in-memory (fn [] {:type :in-memory})]
           [:sqlite (fn [] {:type :sqlite
                            :database-file (.getAbsolutePath (doto (java.io.File/createTempFile "search-options" ".db")
                                                               (.deleteOnExit)))})]]
    (postgres-conn) (conj [:postgres postgres-conn])))

(defn- category [result] (:cognitect.anomalies/category result))
(defn- uris [results] (mapv :uri results))

(def ^:private vectors-of
  {"timber" [1.0 0.0 0.0] "Oak" [1.0 0.0 0.0] "Pine" [0.9 0.1 0.0] "Drill" [0.8 0.2 0.0]
   "Plane" [0.5 0.5 0.0] "Saw" [0.1 0.9 0.0]})

(defn- workshop
  "Tools (a saw is a hand tool, which is a tool), and materials, all about timber. Oak is near the
   plane and the pine; the plane is near the saw."
  [ctx]
  (let [graph (h/graph ctx)
        add! (fn [uri label type description]
               (h/ok! (o/create-concept! ctx graph {:uri uri :label label :description description :entity-type type})))]
    (h/ok! (o/declare-class! ctx graph {:class "Tool"}))
    (h/ok! (o/declare-class! ctx graph {:class "HandTool" :super-classes ["Tool"]}))
    (h/ok! (o/declare-class! ctx graph {:class "Material"}))
    (h/ok! (o/register-predicate! ctx graph {:predicate "urn:fixture:near" :policy {}}))
    (add! "urn:saw" "Saw" "HandTool" "Cuts timber")
    (add! "urn:drill" "Drill" "Tool" "Drills timber")
    (add! "urn:plane" "Plane" "Tool" "Shapes timber")
    (add! "urn:oak" "Oak" "Material" "Hard timber")
    (add! "urn:pine" "Pine" "Material" "Soft timber")
    (doseq [[from to] [["urn:oak" "urn:plane"] ["urn:oak" "urn:pine"] ["urn:plane" "urn:saw"]]]
      (h/ok! (o/create-relationship! ctx {:source-ontology-id graph :source-uri from :target-ontology-id graph
                                          :target-uri to :predicate "urn:fixture:near"})))
    graph))

(deftest classes-limit-every-signal-to-those-classes-and-their-subclasses-before-the-limit-on-every-store
  (doseq [[backend conn] (backends)]
    (testing (name backend)
      (let [raw (es/start {:conn (conn) :event-pubsub nil :logger nil})
            base {:event-store raw :tenant-id (random-uuid)}]
        (try
          (let [ctx (h/with-vector-index base vectors-of)
                graph (workshop ctx)
                search (fn [request] (o/search ctx graph request))]
            (testing "lexical"
              (is (= ["urn:drill" "urn:oak"] (uris (search {:query-text "timber" :signals #{:lexical} :limit 2}))) "unfiltered")
              (is (= ["urn:drill" "urn:plane"] (uris (search {:query-text "timber" :signals #{:lexical} :limit 2 :classes ["Tool"]})))
                  "the limit counts after the filter")
              (is (= ["urn:drill" "urn:plane" "urn:saw"] (uris (search {:query-text "timber" :signals #{:lexical} :classes ["Tool"]})))
                  "a subclass's instances are instances of the class")
              (is (= ["urn:saw"] (uris (search {:query-text "timber" :signals #{:lexical} :classes ["HandTool"]}))))
              (is (= ["urn:oak" "urn:pine" "urn:saw"]
                     (uris (search {:query-text "timber" :signals #{:lexical} :classes ["HandTool" "Material"]})))
                  "any of several classes")
              (is (= [] (uris (search {:query-text "timber" :signals #{:lexical} :classes ["Nothing"]})))))
            (testing "graph"
              (is (= ["urn:oak" "urn:pine" "urn:plane" "urn:saw"]
                     (uris (search {:seed-uris ["urn:oak"] :signals #{:graph} :max-depth 2}))) "unfiltered")
              (is (= ["urn:plane" "urn:saw"] (uris (search {:seed-uris ["urn:oak"] :signals #{:graph} :classes ["Tool"]})))
                  "a seed of another class still seeds the walk, and is not itself a result")
              (is (= ["urn:plane"] (uris (search {:seed-uris ["urn:oak"] :signals #{:graph} :classes ["Tool"] :limit 1})))))
            (testing "embedding"
              (is (= ["urn:oak" "urn:pine"] (uris (search {:query-text "timber" :signals #{:embedding} :limit 2}))) "unfiltered")
              (let [filtered (search {:query-text "timber" :signals #{:embedding} :limit 2 :classes ["Tool"]})]
                (is (= ["urn:drill" "urn:plane"] (uris filtered)))
                (is (< (Math/abs (- (/ 1.0 61) (:score (first filtered)))) 1e-12)
                    "the filter acts before fusion: the first Tool ranks first in the signal")))
            (testing "fused"
              (let [filtered (search {:query-text "timber" :seed-uris ["urn:oak"] :limit 3 :classes ["Tool"]})]
                (is (= #{"urn:drill" "urn:plane" "urn:saw"} (set (uris filtered))))
                (is (every? #{"Tool" "HandTool"} (map :entity-type filtered))))))
          (finally (es/stop raw)))))))

(deftest a-class-filter-leaves-searches-without-one-unchanged
  (h/with-context [ctx]
    (let [graph (workshop ctx)
          request {:query-text "timber" :seed-uris ["urn:oak"] :limit 4}]
      (is (= (o/search ctx graph request) (o/search ctx graph (assoc request :graph-options {})))
          "an empty :graph-options changes nothing"))))

(defn- graph-fixture
  "a reaches b and e; b reaches c; d reaches a; e reaches f; each over p1 except a-e (skos:related)."
  [ctx]
  (let [graph (h/graph ctx)]
    (h/ok! (o/register-predicate! ctx graph {:predicate "urn:fixture:p1" :policy {}}))
    (h/ok! (o/register-predicate! ctx graph {:predicate "urn:fixture:p2" :policy {}}))
    (doseq [uri ["a" "b" "c" "d" "e" "f"]] (h/add! ctx graph (str "urn:" uri)))
    (doseq [[from to predicate] [["a" "b" "urn:fixture:p1"] ["b" "c" "urn:fixture:p2"] ["d" "a" "urn:fixture:p1"]
                                 ["a" "e" "skos:related"] ["e" "f" "urn:fixture:p1"]]]
      (h/ok! (o/create-relationship! ctx {:source-ontology-id graph :source-uri (str "urn:" from) :target-ontology-id graph
                                          :target-uri (str "urn:" to) :predicate predicate})))
    graph))

(deftest the-graph-signal-with-options-ranks-exactly-as-expand-with-the-same-options
  (h/with-context [ctx]
    (let [graph (graph-fixture ctx)
          defaults {:direction :both :decay 0.5 :max-depth 2 :min-activation 0.0}]
      (doseq [options [{:properties ["urn:fixture:p1"]}
                       {:direction :outgoing}
                       {:direction :incoming}
                       {:decay 0.9}
                       {:max-depth 1}
                       {:max-depth 3}
                       {:min-activation 0.4}
                       {:weights {"urn:fixture:p1" 0.3}}
                       {:properties ["urn:fixture:p1" "skos:related"] :direction :outgoing :decay 0.8 :max-depth 3
                        :min-activation 0.2 :weights {"skos:related" 0.5}}]]
        (testing (pr-str options)
          (let [expanded (o/expand ctx graph (merge defaults {:seeds ["urn:a"] :max-results 1000} options))
                searched (o/search ctx graph {:seed-uris ["urn:a"] :signals #{:graph} :limit 100 :graph-options options})]
            (is (= (uris expanded) (uris searched)) "the same order")
            (is (= (mapv :score expanded) (mapv (comp :graph :signal-scores) searched)) "the same scores")
            (is (< 1 (count expanded)) "the fixture reaches something"))))
      (testing "the options change what the default would rank"
        (is (not= (uris (o/search ctx graph {:seed-uris ["urn:a"] :signals #{:graph} :limit 100}))
                  (uris (o/search ctx graph {:seed-uris ["urn:a"] :signals #{:graph} :limit 100
                                             :graph-options {:direction :incoming}})))))
      (testing "a search's own :max-depth and :weights are not the graph options"
        (is (= (uris (o/search ctx graph {:seed-uris ["urn:a"] :signals #{:graph} :max-depth 1}))
               (uris (o/search ctx graph {:seed-uris ["urn:a"] :signals #{:graph} :graph-options {:max-depth 1}}))))
        (is (= (uris (o/search ctx graph {:seed-uris ["urn:a"] :signals #{:graph} :max-depth 1}))
               (uris (o/search ctx graph {:seed-uris ["urn:a"] :signals #{:graph} :max-depth 3 :graph-options {:max-depth 1}})))
            "the nested option wins")))))

(deftest invalid-class-and-graph-options-are-rejected-naming-the-option
  (h/with-context [ctx]
    (let [graph (workshop ctx)]
      (doseq [[request option] [[{:classes []} "classes"]
                                [{:classes "Tool"} "classes"]
                                [{:classes [""]} "classes"]
                                [{:classes [:Tool]} "classes"]
                                [{:graph-options {:colour :red}} "colour"]
                                [{:graph-options {:direction :sideways}} "direction"]
                                [{:graph-options {:decay -1}} "decay"]
                                [{:graph-options {:max-depth -1}} "max-depth"]
                                [{:graph-options {:min-activation -0.5}} "min-activation"]
                                [{:graph-options {:weights {"urn:fixture:near" -1}}} "weights"]
                                [{:graph-options {:properties "urn:fixture:near"}} "properties"]
                                [{:graph-options [:decay 0.5]} "graph-options"]]]
        (testing (pr-str request)
          (let [refused (o/search ctx graph (merge {:query-text "timber" :seed-uris ["urn:oak"]} request))]
            (is (= :cognitect.anomalies/incorrect (category refused)))
            (is (str/includes? (pr-str refused) option) "naming the option")))))))

(deftest get-concepts-and-get-concept-map-take-classes-as-the-plural-of-class
  (h/with-context [ctx]
    (let [graph (workshop ctx)
          read (fn [filters] (o/get-concepts ctx (assoc filters :ontology-id graph)))]
      (is (= ["urn:drill" "urn:plane" "urn:saw"] (uris (read {:classes ["Tool"]}))) "sub-class instances are included")
      (is (= (uris (read {:class "HandTool"})) (uris (read {:classes ["HandTool"]}))))
      (is (= (sort (distinct (concat (uris (read {:class "HandTool"})) (uris (read {:class "Material"})))))
             (uris (read {:classes ["HandTool" "Material"]})))
          "the union of the single :class reads")
      (is (= [] (read {:classes ["Nothing"]})))
      (is (= (set (map (juxt :ontology-id :uri) (read {:classes ["Material"]})))
             (set (keys (o/get-concept-map ctx {:ontology-id graph :classes ["Material"]}))))
          "get-concept-map too")
      (doseq [[filters option] [[{:classes []} "classes"] [{:classes "Tool"} "classes"] [{:classes [""]} "classes"]
                                [{:classes [:Tool]} "classes"] [{:classes ["Tool"] :class "Tool"} "classes"]]
              f [read #(o/get-concept-map ctx (assoc % :ontology-id graph))]]
        (let [refused (f filters)]
          (is (= :cognitect.anomalies/incorrect (category refused)) (pr-str filters))
          (is (str/includes? (pr-str refused) option) (pr-str filters)))))))
