(ns ai.obney.ontology.schema-constraints-test
  "Declared classes and properties, and the rules every write is checked against.
   Derived from SchemaConstraintsCheckedOnWrite, DeclareClass and RegisterPredicate."
  (:require [clojure.test :refer [deftest is testing]]
            [ai.obney.grain.event-store-v3.interface :as es]
            ai.obney.grain.event-store-sqlite-v3.interface
            [ai.obney.ontology.grain :as grain]
            [ai.obney.ontology.interface :as o]
            [ai.obney.ontology.support :as h]))

(defn- start [backend]
  {:tenant-id (random-uuid)
   :event-store
   (case backend
     :memory (es/start {:conn {:type :in-memory} :event-pubsub nil :logger nil})
     :sqlite (es/start {:conn {:type :sqlite
                               :database-file (.getAbsolutePath
                                               (.toFile (java.nio.file.Files/createTempFile
                                                         "ontology-schema-" ".sqlite"
                                                         (make-array java.nio.file.attribute.FileAttribute 0))))}
                        :event-pubsub nil :logger nil}))})

(defmacro ^:private on-each-backend [[ctx] & body]
  `(doseq [backend# [:memory :sqlite]]
     (testing (name backend#)
       (let [~ctx (start backend#)]
         (try ~@body (finally (es/stop (:event-store ~ctx))))))))

(defn- category [result] (:cognitect.anomalies/category result))
(defn- rejected? [result] (some? (category result)))
(defn- thing [uri class] (assoc (h/concept uri) :entity-type class))
(defn- add! [ctx graph uri class] (h/ok! (o/create-concept! ctx graph (thing uri class))))
(defn- edge [graph subject predicate object]
  {:source-ontology-id graph :source-uri subject :target-ontology-id graph :target-uri object :predicate predicate})
(defn- link [ctx graph subject predicate object] (o/create-relationship! ctx (edge graph subject predicate object)))
(defn- declare! [ctx graph class & {:as axioms}] (h/ok! (o/declare-class! ctx graph (merge {:class class} axioms))))
(defn- property! [ctx graph predicate policy] (h/ok! (o/register-predicate! ctx graph {:predicate predicate :policy policy})))
(defn- id [ctx graph uri] (:concept-id (o/get-concept-by-uri ctx graph uri)))
(defn- commit! [ctx prepared]
  (es/append (:event-store ctx) {:tenant-id (:tenant-id ctx)
                                 :events (vec (:command-result/events prepared))
                                 :cas (:command-result/cas prepared)}))

(defn- unchanged?
  "Whether f is rejected and records nothing."
  [ctx f]
  (let [before (count (h/graph-events ctx))
        result (f)]
    (and (rejected? result) (= before (count (h/graph-events ctx))))))

(defn- catalogue
  "A library catalogue. Books are works and authors are people; works and people are disjoint.
   A work is created by a person, and a book is written by an author. A work has at most one
   editor, series editors included. A library card has at most one holder."
  [ctx]
  (let [graph (h/graph ctx)]
    (declare! ctx graph "Work")
    (declare! ctx graph "Person" :disjoint-with ["Work"])
    (declare! ctx graph "Book" :super-classes ["Work"])
    (declare! ctx graph "Author" :super-classes ["Person"])
    (declare! ctx graph "Card")
    (property! ctx graph "cat:createdBy" {:domain "Work" :range "Person"})
    (property! ctx graph "cat:writtenBy" {:refines ["cat:createdBy"] :domain "Book" :range "Author"})
    (property! ctx graph "cat:ghostwrittenBy" {:refines ["cat:createdBy"]})
    (property! ctx graph "cat:editedBy" {:functional? true})
    (property! ctx graph "cat:seriesEditedBy" {:refines ["cat:editedBy"]})
    (property! ctx graph "cat:holdsCard" {:domain "Person" :range "Card" :inverse-functional? true})
    graph))

(deftest declared-classes-and-properties-are-readable
  (h/with-context [ctx]
    (let [graph (catalogue ctx)
          ontology (o/get-ontology ctx graph)]
      (is (= {:class "Book" :super-classes ["Work"] :disjoint-with [] :equivalent-to [] :exactly-once []
              :write-once [] :identity-stable? false :uri-stable? false}
             (get-in ontology [:classes "Book"])))
      (is (= ["Work"] (get-in ontology [:classes "Person" :disjoint-with])))
      (is (= {:refines ["cat:createdBy"] :domain "Book" :range "Author"}
             (get-in ontology [:predicate-policies "cat:writtenBy"])))
      (is (= {:functional? true} (get-in ontology [:predicate-policies "cat:editedBy"]))
          "domain and range are optional")
      (is (= {:class "Shelf" :super-classes [] :disjoint-with [] :exactly-once []}
             (select-keys (h/ok! (o/declare-class! ctx graph {:class "Shelf"}))
                          [:class :super-classes :disjoint-with :exactly-once]))
          "declaring returns the declaration"))))

(deftest class-declarations-are-checked
  (h/with-context [ctx]
    (let [graph (catalogue ctx)]
      (is (= :cognitect.anomalies/incorrect (category (o/declare-class! ctx graph {:class " "}))))
      (is (= :cognitect.anomalies/conflict (category (o/declare-class! ctx graph {:class "Book"})))
          "a class is declared once")
      (is (= :cognitect.anomalies/incorrect
             (category (o/declare-class! ctx graph {:class "Pamphlet" :super-classes ["Leaflet"]}))))
      (is (= :cognitect.anomalies/incorrect
             (category (o/declare-class! ctx graph {:class "Robot" :disjoint-with ["Machine"]}))))
      (testing "a class whose instances would belong to two disjoint classes"
        (is (unchanged? ctx #(o/declare-class! ctx graph {:class "Hybrid" :super-classes ["Book" "Author"]})))
        (add! ctx graph "urn:odd" "Cyborg")
        (is (unchanged? ctx #(o/declare-class! ctx graph {:class "Cyborg" :super-classes ["Work" "Person"]})))
        (is (some? (h/ok! (o/declare-class! ctx graph {:class "Cyborg" :super-classes ["Person"]})))
            "a consistent declaration of the same class commits"))
      (is (nil? (get-in (o/get-ontology ctx graph) [:classes "Hybrid"]))))))

(deftest property-registrations-are-checked
  (h/with-context [ctx]
    (let [graph (catalogue ctx)
          register #(o/register-predicate! ctx graph {:predicate "cat:translatedBy" :policy %})]
      (is (= :cognitect.anomalies/incorrect (category (register {:refines ["cat:madeBy"]}))))
      (is (= :cognitect.anomalies/incorrect (category (register {:domain "Leaflet"}))))
      (is (= :cognitect.anomalies/incorrect (category (register {:range "Translator"}))))
      (is (some? (h/ok! (register {:refines ["cat:createdBy"] :domain "Book" :range "Person"})))
          "a consistent registration commits"))))

(deftest relationships-respect-domain-and-range-across-refinements
  (h/with-context [ctx]
    (let [graph (catalogue ctx)]
      (doseq [[uri class] [["urn:novel" "Book"] ["urn:essay" "Work"] ["urn:ann" "Author"]
                           ["urn:bob" "Person"] ["urn:plain" "Note"]]]
        (add! ctx graph uri class))
      (is (nil? (category (link ctx graph "urn:novel" "cat:writtenBy" "urn:ann"))) "a book written by an author")
      (is (nil? (category (link ctx graph "urn:essay" "cat:createdBy" "urn:ann")))
          "superclasses count: an author is a person")
      (is (unchanged? ctx #(link ctx graph "urn:essay" "cat:writtenBy" "urn:bob")) "an essay is not a book")
      (is (unchanged? ctx #(link ctx graph "urn:novel" "cat:writtenBy" "urn:bob")) "a person who is not an author")
      (is (unchanged? ctx #(link ctx graph "urn:plain" "cat:ghostwrittenBy" "urn:ann"))
          "a refinement keeps its general property's domain")
      (is (unchanged? ctx #(link ctx graph "urn:essay" "cat:ghostwrittenBy" "urn:novel"))
          "and its range")
      (is (nil? (category (link ctx graph "urn:essay" "cat:ghostwrittenBy" "urn:bob"))))
      (testing "a change of class is checked against the concept's relationships"
        (is (unchanged? ctx #(o/update-concept! ctx graph (id ctx graph "urn:ann") {:changes {:entity-type "Note"}})))
        (is (= "Author" (:entity-type (o/get-concept-by-uri ctx graph "urn:ann"))))
        (is (nil? (category (o/update-concept! ctx graph (id ctx graph "urn:bob") {:changes {:entity-type "Author"}})))
            "a person may become an author")))))

(deftest functional-properties-allow-one-value-across-refinements
  (h/with-context [ctx]
    (let [graph (catalogue ctx)]
      (doseq [[uri class] [["urn:novel" "Book"] ["urn:atlas" "Book"] ["urn:guide" "Book"]
                           ["urn:cy" "Person"] ["urn:di" "Person"]]]
        (add! ctx graph uri class))
      (is (nil? (category (link ctx graph "urn:novel" "cat:editedBy" "urn:cy"))))
      (is (unchanged? ctx #(link ctx graph "urn:novel" "cat:editedBy" "urn:di")))
      (is (unchanged? ctx #(link ctx graph "urn:novel" "cat:seriesEditedBy" "urn:di"))
          "a refinement is another value of the functional property")
      (is (nil? (category (link ctx graph "urn:atlas" "cat:seriesEditedBy" "urn:di")))
          "another subject may take the same value")
      (testing "one batch holding two values"
        (is (rejected? (grain/prepare ctx [[:create-relationship (edge graph "urn:guide" "cat:editedBy" "urn:cy")]
                                           [:create-relationship (edge graph "urn:guide" "cat:seriesEditedBy" "urn:di")]]))))
      (testing "an import"
        (is (unchanged? ctx #(o/import-contribution!
                               ctx graph
                               (assoc (dissoc (h/request ctx graph [(thing "urn:atlas" "Book") (thing "urn:cy" "Person")])
                                              :expected-revision)
                                      :relationships [{:subject "urn:atlas" :predicate "cat:editedBy" :object "urn:cy"}]))))))))

(deftest inverse-functional-properties-allow-one-subject
  (h/with-context [ctx]
    (let [graph (catalogue ctx)]
      (doseq [[uri class] [["urn:ann" "Author"] ["urn:bob" "Person"] ["urn:card-1" "Card"] ["urn:card-2" "Card"]]]
        (add! ctx graph uri class))
      (is (nil? (category (link ctx graph "urn:ann" "cat:holdsCard" "urn:card-1"))))
      (is (nil? (category (link ctx graph "urn:ann" "cat:holdsCard" "urn:card-2"))) "one person may hold several cards")
      (is (unchanged? ctx #(link ctx graph "urn:bob" "cat:holdsCard" "urn:card-1")) "a card has one holder"))))

(deftest a-batch-may-declare-the-schema-its-data-needs
  (h/with-context [ctx]
    (let [graph (h/graph ctx)
          batch (grain/prepare ctx [[:declare-class {:ontology-id graph :class "Recipe"}]
                                    [:declare-class {:ontology-id graph :class "Ingredient" :disjoint-with ["Recipe"]}]
                                    [:register-predicate {:ontology-id graph :predicate "food:uses"
                                                          :policy {:domain "Recipe" :range "Ingredient"}}]
                                    [:create-concept (assoc (thing "urn:soup" "Recipe") :ontology-id graph)]
                                    [:create-concept (assoc (thing "urn:leek" "Ingredient") :ontology-id graph)]
                                    [:create-relationship (edge graph "urn:soup" "food:uses" "urn:leek")]])]
      (is (nil? (category batch)))
      (is (nil? (category (commit! ctx batch))))
      (is (= ["Recipe"] (get-in (o/get-ontology ctx graph) [:classes "Ingredient" :disjoint-with])))
      (is (unchanged? ctx #(link ctx graph "urn:leek" "food:uses" "urn:soup")) "the declared rules hold after the batch"))))

(deftest concurrent-writes-that-break-a-rule-together-conflict
  (on-each-backend [ctx]
    (let [graph (catalogue ctx)]
      (doseq [[uri class] [["urn:novel" "Book"] ["urn:atlas" "Book"] ["urn:cy" "Person"] ["urn:di" "Person"]
                           ["urn:ann" "Author"] ["urn:bob" "Person"] ["urn:card" "Card"]]]
        (add! ctx graph uri class))
      (testing "two editors for one book"
        (let [one (grain/prepare ctx [[:create-relationship (edge graph "urn:novel" "cat:editedBy" "urn:cy")]])
              two (grain/prepare ctx [[:create-relationship (edge graph "urn:novel" "cat:seriesEditedBy" "urn:di")]])]
          (is (nil? (category (commit! ctx one))))
          (is (= :cognitect.anomalies/conflict (category (commit! ctx two))))))
      (testing "two holders for one card"
        (let [one (grain/prepare ctx [[:create-relationship (edge graph "urn:ann" "cat:holdsCard" "urn:card")]])
              two (grain/prepare ctx [[:create-relationship (edge graph "urn:bob" "cat:holdsCard" "urn:card")]])]
          (is (nil? (category (commit! ctx one))))
          (is (= :cognitect.anomalies/conflict (category (commit! ctx two))))))
      (testing "writes counting different subjects both commit"
        (let [one (grain/prepare ctx [[:create-relationship (edge graph "urn:atlas" "cat:editedBy" "urn:cy")]])
              two (grain/prepare ctx [[:create-relationship (edge graph "urn:novel" "cat:writtenBy" "urn:ann")]])]
          (is (nil? (category (commit! ctx one))))
          (is (nil? (category (commit! ctx two))))))
      (testing "a class declaration conflicts with any concurrent change to its ontology"
        (let [declaration (grain/prepare ctx [[:declare-class {:ontology-id graph :class "Map" :super-classes ["Work"]}]])]
          (add! ctx graph "urn:late" "Note")
          (is (= :cognitect.anomalies/conflict (category (commit! ctx declaration))))))
      (testing "every write conflicts with a concurrent class declaration"
        (let [creation (grain/prepare ctx [[:create-concept (assoc (thing "urn:later" "Book") :ontology-id graph)]])]
          (declare! ctx graph "Atlas" :super-classes ["Book"])
          (is (= :cognitect.anomalies/conflict (category (commit! ctx creation)))))))))

(deftest imported-schema-records-are-not-checked
  (h/with-context [ctx]
    (let [graph (h/graph ctx)]
      (h/ok! (o/import-contribution!
               ctx graph
               (assoc (dissoc (h/request ctx graph [(thing "urn:x" "Note") (thing "urn:y" "Note")]) :expected-revision)
                      :tbox {:classes [{:uri "urn:Recipe"}]
                             :object-properties [{:uri "skos:related" :domain "urn:Recipe" :range "urn:Recipe"}]}
                      :relationships [{:subject "urn:x" :predicate "skos:related" :object "urn:y"}])))
      (is (some #(and (= "urn:x" (:source-uri %)) (= "urn:y" (:target-uri %))) (o/get-relationships ctx graph))
          "today's behaviour: imported domain and range only describe the schema"))))
