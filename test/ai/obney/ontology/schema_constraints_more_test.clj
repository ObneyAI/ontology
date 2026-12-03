(ns ai.obney.ontology.schema-constraints-more-test
  "More behaviour of declared classes and properties: merges, keyword entity types, classes of
   other ontologies, ontologies that declare nothing, and the projection generation.
   Derived from SchemaConstraintsCheckedOnWrite."
  (:require [clojure.test :refer [deftest is testing]]
            [ai.obney.grain.event-store-v3.interface :as es]
            ai.obney.grain.event-store-sqlite-v3.interface
            [ai.obney.ontology.core.projection :as projection]
            [ai.obney.ontology.grain :as grain]
            [ai.obney.ontology.interface :as o]
            [ai.obney.ontology.support :as h]))

(defn- category [result] (:cognitect.anomalies/category result))
(defn- thing [uri class] (assoc (h/concept uri) :entity-type class))
(defn- add! [ctx graph uri class] (h/ok! (o/create-concept! ctx graph (thing uri class))))
(defn- edge [graph subject predicate object]
  {:source-ontology-id graph :source-uri subject :target-ontology-id graph :target-uri object :predicate predicate})
(defn- link [ctx graph subject predicate object] (o/create-relationship! ctx (edge graph subject predicate object)))
(defn- id [ctx graph uri] (:concept-id (o/get-concept-by-uri ctx graph uri)))
(defn- unchanged?
  "Whether f is rejected and records nothing."
  [ctx f]
  (let [before (count (h/graph-events ctx))
        result (f)]
    (and (some? (category result)) (= before (count (h/graph-events ctx))))))

(deftest a-merge-that-gives-a-subject-two-values-of-a-functional-property-is-rejected
  (h/with-context [ctx]
    (let [graph (h/graph ctx)]
      (h/ok! (o/declare-class! ctx graph {:class "Book"}))
      (h/ok! (o/declare-class! ctx graph {:class "Person"}))
      (h/ok! (o/register-predicate! ctx graph {:predicate "cat:editedBy" :policy {:functional? true}}))
      (doseq [[uri class] [["urn:novel" "Book"] ["urn:novel-copy" "Book"] ["urn:atlas" "Book"]
                           ["urn:cy" "Person"] ["urn:di" "Person"]]]
        (add! ctx graph uri class))
      (h/ok! (link ctx graph "urn:novel" "cat:editedBy" "urn:cy"))
      (h/ok! (link ctx graph "urn:novel-copy" "cat:editedBy" "urn:di"))
      (h/ok! (link ctx graph "urn:atlas" "cat:editedBy" "urn:cy"))
      (is (unchanged? ctx #(o/merge-concepts! ctx graph (id ctx graph "urn:novel-copy")
                                              {:target-concept-id (id ctx graph "urn:novel")}))
          "two editors would meet on the survivor")
      (is (some? (o/get-concept-by-uri ctx graph "urn:novel-copy")) "nothing was merged")
      (testing "a merge that leaves one value commits"
        (h/ok! (o/merge-concepts! ctx graph (id ctx graph "urn:atlas")
                                  {:target-concept-id (id ctx graph "urn:novel")}))
        (is (nil? (o/get-concept-by-uri ctx graph "urn:atlas")))))))

(deftest a-keyword-entity-type-is-an-instance-of-the-class-of-its-name
  (h/with-context [ctx]
    (let [graph (h/graph ctx)]
      (h/ok! (o/declare-class! ctx graph {:class "domain"}))
      (h/ok! (o/declare-class! ctx graph {:class "Place"}))
      (h/ok! (o/register-predicate! ctx graph {:predicate "geo:in" :policy {:domain "domain" :range "Place"}}))
      (testing "an import stores the scope :domain as the entity type"
        (h/ok! (o/import-contribution! ctx graph (h/request ctx graph [(h/concept "urn:x") (thing "urn:y" "Place")])))
        (is (= :domain (:entity-type (o/get-concept-by-uri ctx graph "urn:x"))))
        (is (nil? (category (link ctx graph "urn:x" "geo:in" "urn:y"))) "a keyword entity type is the class of its name")
        (is (unchanged? ctx #(link ctx graph "urn:y" "geo:in" "urn:x")) "a place is not in the domain class"))
      (testing "a concept without an entity type is an instance of the class of its scope"
        (h/add! ctx graph "urn:z")
        (is (nil? (category (link ctx graph "urn:z" "geo:in" "urn:y"))))))))

(deftest a-cross-ontology-relationship-checks-the-object-against-its-own-ontology
  (h/with-context [ctx]
    (let [citing (h/graph ctx)
          cited (h/graph ctx)]
      (doseq [graph [citing cited]] (h/ok! (o/declare-class! ctx graph {:class "Paper"})))
      (h/ok! (o/declare-class! ctx cited {:class "Article" :super-classes ["Paper"]}))
      (h/ok! (o/register-predicate! ctx citing {:predicate "x:cites" :policy {:cross-ontology? true :range "Paper"}}))
      (add! ctx citing "urn:review" "Paper")
      (add! ctx cited "urn:article" "Article")
      (add! ctx cited "urn:memo" "Memo")
      (let [cite (fn [object] (o/create-relationship! ctx {:source-ontology-id citing :source-uri "urn:review"
                                                          :target-ontology-id cited :target-uri object
                                                          :predicate "x:cites"}))]
        (is (nil? (category (cite "urn:article")))
            "an article is a paper by the declarations of the ontology that holds it")
        (is (unchanged? ctx #(cite "urn:memo")) "a memo is not")))))

(deftest an-ontology-that-declares-nothing-accepts-what-it-always-accepted
  (h/with-context [ctx]
    (let [graph (h/graph ctx)]
      (h/ok! (o/register-predicate! ctx graph {:predicate "app:peer" :policy {:symmetric? true}}))
      (h/ok! (o/register-predicate! ctx graph {:predicate "app:uses" :policy {}}))
      (doseq [[uri class] [["urn:a" "Tool"] ["urn:b" "Person"] ["urn:c" "Robot"]]] (add! ctx graph uri class))
      (h/ok! (link ctx graph "urn:a" "app:uses" "urn:b"))
      (h/ok! (link ctx graph "urn:a" "app:uses" "urn:c"))
      (h/ok! (link ctx graph "urn:b" "app:peer" "urn:c"))
      (h/ok! (o/update-concept! ctx graph (id ctx graph "urn:a") {:changes {:entity-type "Gadget"}}))
      (h/ok! (o/merge-concepts! ctx graph (id ctx graph "urn:c") {:target-concept-id (id ctx graph "urn:b")}))
      (is (nil? (:classes (o/get-ontology ctx graph))) "no declarations, no :classes")
      (is (= {:symmetric? true} (get-in (o/get-ontology ctx graph) [:predicate-policies "app:peer"]))))))

(deftest projections-cached-before-class-declarations-are-never-served
  (is (<= 2 projection/projection-generation)
      "the reducers now output class declarations"))

(defn- people! [ctx graph & uris] (doseq [uri uris] (add! ctx graph uri "Person")))

(deftest a-functional-symmetric-property-rejects-a-second-value-in-either-direction
  (h/with-context [ctx]
    (let [graph (h/graph ctx)]
      (h/ok! (o/register-predicate! ctx graph {:predicate "rel:marriedTo" :policy {:symmetric? true :functional? true}}))
      (people! ctx graph "urn:a" "urn:b" "urn:c" "urn:d" "urn:e")
      (h/ok! (link ctx graph "urn:a" "rel:marriedTo" "urn:b"))
      (is (unchanged? ctx #(link ctx graph "urn:a" "rel:marriedTo" "urn:c")) "written in the same direction")
      (is (unchanged? ctx #(link ctx graph "urn:c" "rel:marriedTo" "urn:a")) "written in the reverse direction")
      (is (unchanged? ctx #(link ctx graph "urn:c" "rel:marriedTo" "urn:b")) "the other partner counts too")
      (is (nil? (category (link ctx graph "urn:c" "rel:marriedTo" "urn:d"))) "two other people may marry")
      (is (= #{"urn:b"} (into #{} (comp (filter #(= "urn:a" (:source-uri %))) (map :target-uri))
                              (o/get-relationships ctx graph)))
          "a read shows one partner"))))

(deftest a-functional-property-declared-as-an-inverse-counts-the-stored-edges-of-its-inverse
  (h/with-context [ctx]
    (let [graph (h/graph ctx)]
      (h/ok! (o/register-predicate! ctx graph {:predicate "rel:hasBoss" :policy {:functional? true}}))
      (h/ok! (o/register-predicate! ctx graph {:predicate "rel:bossOf" :policy {:inverse "rel:hasBoss"}}))
      (people! ctx graph "urn:ann" "urn:bo" "urn:cy" "urn:di")
      (h/ok! (link ctx graph "urn:ann" "rel:hasBoss" "urn:bo"))
      (is (unchanged? ctx #(link ctx graph "urn:cy" "rel:bossOf" "urn:ann"))
          "cy as ann's boss is a second value of hasBoss, seen through the inverse")
      (is (unchanged? ctx #(link ctx graph "urn:ann" "rel:hasBoss" "urn:cy")))
      (is (nil? (category (link ctx graph "urn:ann" "rel:bossOf" "urn:di"))) "ann being di's boss is another subject"))))

(deftest a-symmetric-propertys-domain-is-checked-on-both-endpoints
  (h/with-context [ctx]
    (let [graph (h/graph ctx)]
      (h/ok! (o/declare-class! ctx graph {:class "Author"}))
      (h/ok! (o/register-predicate! ctx graph {:predicate "rel:near" :policy {:symmetric? true :domain "Author"}}))
      (add! ctx graph "urn:a1" "Author") (add! ctx graph "urn:a2" "Author") (add! ctx graph "urn:r" "Reader")
      (is (nil? (category (link ctx graph "urn:a1" "rel:near" "urn:a2"))))
      (is (unchanged? ctx #(link ctx graph "urn:a1" "rel:near" "urn:r")) "the reverse view has a reader as its subject")
      (is (unchanged? ctx #(link ctx graph "urn:r" "rel:near" "urn:a1"))))))

(deftest a-change-of-class-checks-the-views-of-the-concepts-relationships
  (h/with-context [ctx]
    (let [graph (h/graph ctx)]
      (h/ok! (o/declare-class! ctx graph {:class "Author"}))
      (h/ok! (o/register-predicate! ctx graph {:predicate "rel:near" :policy {:symmetric? true :domain "Author"}}))
      (add! ctx graph "urn:a1" "Author") (add! ctx graph "urn:a2" "Author")
      (h/ok! (link ctx graph "urn:a1" "rel:near" "urn:a2"))
      (is (unchanged? ctx #(o/update-concept! ctx graph (id ctx graph "urn:a2") {:changes {:entity-type "Reader"}}))
          "a2 is the object of the stored edge but the subject of its view"))))

(defn- start-sqlite []
  {:tenant-id (random-uuid)
   :event-store (es/start {:conn {:type :sqlite
                                  :database-file (.getAbsolutePath
                                                  (.toFile (java.nio.file.Files/createTempFile
                                                            "ontology-views-" ".sqlite"
                                                            (make-array java.nio.file.attribute.FileAttribute 0))))}
                           :event-pubsub nil :logger nil})})

(defn- commit! [ctx prepared]
  (es/append (:event-store ctx) {:tenant-id (:tenant-id ctx) :events (vec (:command-result/events prepared))
                                 :cas (:command-result/cas prepared)}))

(deftest concurrent-writes-in-opposite-directions-of-a-symmetric-functional-property-conflict
  (doseq [backend [:memory :sqlite]]
    (testing (name backend)
      (let [ctx (if (= :sqlite backend) (start-sqlite) (h/context))]
        (try
          (let [graph (h/graph ctx)
                marry (fn [x y] (grain/prepare ctx [[:create-relationship (edge graph x "rel:marriedTo" y)]]))]
            (h/ok! (o/register-predicate! ctx graph {:predicate "rel:marriedTo" :policy {:symmetric? true :functional? true}}))
            (people! ctx graph "urn:a" "urn:c" "urn:d" "urn:e" "urn:f" "urn:g" "urn:h" "urn:i" "urn:j")
            (testing "the reverse write comes second"
              (let [one (marry "urn:a" "urn:d") two (marry "urn:c" "urn:a")]
                (is (nil? (category (commit! ctx one))))
                (is (= :cognitect.anomalies/conflict (category (commit! ctx two))))))
            (testing "the reverse write comes first"
              (let [one (marry "urn:e" "urn:f") two (marry "urn:g" "urn:e")]
                (is (nil? (category (commit! ctx two))))
                (is (= :cognitect.anomalies/conflict (category (commit! ctx one))))))
            (testing "unrelated pairs both commit"
              (let [one (marry "urn:h" "urn:c") two (marry "urn:i" "urn:j")]
                (is (nil? (category (commit! ctx one))))
                (is (nil? (category (commit! ctx two)))))))
          (finally (es/stop (:event-store ctx))))))))

(deftest initial-predicate-policies-follow-the-registration-rules
  (h/with-context [ctx]
    (let [create #(o/create-ontology! ctx {:name "X" :predicate-policies %})]
      (is (= :cognitect.anomalies/incorrect (category (create {"p:x" {:domain "Nope" :refines ["p:missing"]}}))))
      (is (= :cognitect.anomalies/incorrect (category (create {"p:x" {:domain "Nope"}}))) "a new ontology has no classes")
      (is (= :cognitect.anomalies/incorrect (category (create {"p:x" {:range "Nope"}}))))
      (is (= :cognitect.anomalies/incorrect (category (create {"p:x" {:refines ["p:missing"]}}))))
      (is (= :cognitect.anomalies/incorrect (category (create {"p:x" {:refines ["p:y"]} "p:y" {:refines ["p:x"]}})))
          "refinements have no cycles")
      (let [created (h/ok! (create {"p:general" {:functional? true}
                                    "p:specific" {:refines ["p:general" "skos:related"]}}))]
        (is (= {:refines ["p:general" "skos:related"]}
               (get-in (o/get-ontology ctx (:ontology-id created)) [:predicate-policies "p:specific"]))
            "a refinement may name an initial or a default predicate")))))
