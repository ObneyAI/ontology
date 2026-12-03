(ns ai.obney.ontology.schema-evolution-test
  "Changing class declarations, property rules and ontology metadata after they are first
   written, checked against the whole graph. Derived from SchemaEvolutionValidated,
   UpdateClassDeclaration, UpdatePredicatePolicy and UpdateOntologyMetadata."
  (:require [clojure.test :refer [deftest is testing]]
            [ai.obney.grain.event-store-v3.interface :as es]
            [ai.obney.ontology.grain :as grain]
            [ai.obney.ontology.interface :as o]
            [ai.obney.ontology.support :as h]))

(defn- category [result] (:cognitect.anomalies/category result))
(defn- thing [uri class] (assoc (h/concept uri) :entity-type class))
(defn- add! [ctx graph uri class] (h/ok! (o/create-concept! ctx graph (thing uri class))))
(defn- edge [graph subject predicate object]
  {:source-ontology-id graph :source-uri subject :target-ontology-id graph :target-uri object :predicate predicate})
(defn- link [ctx graph subject predicate object] (o/create-relationship! ctx (edge graph subject predicate object)))
(defn- declare! [ctx graph class & {:as axioms}] (h/ok! (o/declare-class! ctx graph (merge {:class class} axioms))))
(defn- property! [ctx graph predicate policy] (h/ok! (o/register-predicate! ctx graph {:predicate predicate :policy policy})))
(defn- id [ctx graph uri] (:concept-id (o/get-concept-by-uri ctx graph uri)))
(defn- relationship-id [ctx graph subject object]
  (:relationship-id (first (filter #(and (= subject (:source-uri %)) (= object (:target-uri %)))
                                   (o/get-relationships ctx graph)))))
(defn- commit! [ctx prepared]
  (es/append (:event-store ctx) {:tenant-id (:tenant-id ctx)
                                 :events (vec (:command-result/events prepared))
                                 :cas (:command-result/cas prepared)}))
(defn- violation?
  "Whether a rejection lists a violation with at least these fields."
  [result fields]
  (some #(= fields (select-keys % (keys fields))) (:violations result)))

(defn- unchanged?
  "Whether f is rejected and records nothing."
  [ctx f]
  (let [before (count (h/graph-events ctx))
        result (f)]
    (and (some? (category result)) (= before (count (h/graph-events ctx))))))

(defn- catalogue
  "Works, people and items. Books are works and authors are people; works and people are
   disjoint. A work is created by a person; editors have no rules yet, and series editors
   refine editors."
  [ctx]
  (let [graph (h/graph ctx)]
    (declare! ctx graph "Work")
    (declare! ctx graph "Person" :disjoint-with ["Work"])
    (declare! ctx graph "Item")
    (declare! ctx graph "Book" :super-classes ["Work"])
    (declare! ctx graph "Author" :super-classes ["Person"])
    (property! ctx graph "cat:createdBy" {:domain "Work" :range "Person"})
    (property! ctx graph "cat:editedBy" {})
    (property! ctx graph "cat:seriesEditedBy" {:refines ["cat:editedBy"]})
    graph))

(deftest class-declarations-can-change
  (h/with-context [ctx]
    (let [graph (catalogue ctx)]
      (is (= ["Work" "Item"] (:super-classes (h/ok! (o/update-class! ctx graph {:class "Book" :super-classes ["Work" "Item"]})))))
      (is (= {:class "Book" :super-classes ["Work" "Item"] :disjoint-with [] :equivalent-to [] :exactly-once [] :write-once []
              :identity-stable? false :uri-stable? false}
             (get-in (o/get-ontology ctx graph) [:classes "Book"]))
          "the keys a change does not name stay as they were")
      (add! ctx graph "urn:novel" "Book")
      (h/ok! (o/update-class! ctx graph {:class "Book" :identity-stable? true}))
      (is (unchanged? ctx #(o/delete-concept! ctx graph (id ctx graph "urn:novel") {})) "the changed rule binds later writes")
      (is (= :cognitect.anomalies/not-found (category (o/update-class! ctx graph {:class "Leaflet" :super-classes []}))))
      (is (= :cognitect.anomalies/incorrect
             (category (o/update-class! ctx graph {:class "Book" :super-classes ["Pamphlet"]})))
          "an undeclared superclass"))))

(deftest property-rules-can-change
  (h/with-context [ctx]
    (let [graph (catalogue ctx)
          policy #(get-in (o/get-ontology ctx graph) [:predicate-policies "cat:editedBy"])]
      (h/ok! (o/update-predicate! ctx graph {:predicate "cat:editedBy" :policy {:domain "Work" :functional? true}}))
      (is (= {:domain "Work" :functional? true} (policy)))
      (h/ok! (o/update-predicate! ctx graph {:predicate "cat:editedBy" :policy {:domain nil}}))
      (is (= {:functional? true} (policy)) "nil removes a rule; unnamed rules stay")
      (add! ctx graph "urn:novel" "Book")
      (add! ctx graph "urn:cy" "Person")
      (add! ctx graph "urn:di" "Person")
      (is (nil? (category (link ctx graph "urn:novel" "cat:editedBy" "urn:cy"))))
      (is (unchanged? ctx #(link ctx graph "urn:novel" "cat:seriesEditedBy" "urn:di")) "the changed rule binds later writes")
      (is (nil? (category (o/update-predicate! ctx graph {:predicate "cat:editedBy" :policy {:symmetric? true}})))
          "a property's characteristics change like its other rules")
      (is (= :cognitect.anomalies/incorrect
             (category (o/update-predicate! ctx graph {:predicate "cat:editedBy" :policy {:refines ["cat:madeBy"]}}))))
      (is (= :cognitect.anomalies/not-found
             (category (o/update-predicate! ctx graph {:predicate "cat:unknown" :policy {:functional? true}})))))))

(deftest a-change-the-graph-breaks-is-rejected-with-every-violation
  (h/with-context [ctx]
    (let [graph (catalogue ctx)]
      (doseq [[uri class] [["urn:novel" "Book"] ["urn:atlas" "Book"] ["urn:cy" "Person"] ["urn:di" "Person"]
                           ["urn:note" "Note"] ["urn:ch-1" "Chapter"] ["urn:ch-2" "Chapter"]]]
        (add! ctx graph uri class))
      (doseq [book ["urn:novel" "urn:atlas"] person ["urn:cy" "urn:di"]]
        (h/ok! (link ctx graph book "cat:editedBy" person)))
      (h/ok! (link ctx graph "urn:note" "cat:editedBy" "urn:cy"))
      (testing "making a property functional"
        (let [result (o/update-predicate! ctx graph {:predicate "cat:editedBy" :policy {:functional? true}})]
          (is (= :cognitect.anomalies/incorrect (category result)))
          (is (violation? result {:rule :functional :uri "urn:novel"}))
          (is (violation? result {:rule :functional :uri "urn:atlas"}) "every violation is listed")
          (is (nil? (get-in (o/get-ontology ctx graph) [:predicate-policies "cat:editedBy" :functional?])) "nothing is recorded")))
      (testing "giving a property a domain"
        (is (violation? (o/update-predicate! ctx graph {:predicate "cat:editedBy" :policy {:domain "Work"}})
                        {:rule :domain :uri "urn:note"})))
      (testing "restricting a class its instances break"
        (declare! ctx graph "Chapter")
        (property! ctx graph "cat:hasChapter" {})
        (let [result (o/update-class! ctx graph {:class "Chapter" :exactly-once [{:property "cat:hasChapter" :direction :incoming}]})]
          (is (violation? result {:rule :exactly-once :uri "urn:ch-1"}))
          (is (violation? result {:rule :exactly-once :uri "urn:ch-2"}))))
      (testing "making disjoint two classes that share a subclass"
        (declare! ctx graph "Hybrid" :super-classes ["Book" "Item"])
        (is (violation? (o/update-class! ctx graph {:class "Item" :disjoint-with ["Work"]}) {:rule :disjoint :class "Hybrid"})))
      (testing "moving a class under one disjoint from its other superclass"
        (is (violation? (o/update-class! ctx graph {:class "Book" :super-classes ["Work" "Person"]}) {:rule :disjoint :class "Book"}))))))

(deftest hierarchies-cannot-cycle-through-a-change
  (h/with-context [ctx]
    (let [graph (catalogue ctx)]
      (is (violation? (o/update-class! ctx graph {:class "Work" :super-classes ["Book"]}) {:rule :cycle}))
      (is (violation? (o/update-class! ctx graph {:class "Work" :super-classes ["Work"]}) {:rule :cycle}))
      (is (violation? (o/update-predicate! ctx graph {:predicate "cat:editedBy" :policy {:refines ["cat:seriesEditedBy"]}})
                      {:rule :cycle}))
      (is (empty? (get-in (o/get-ontology ctx graph) [:classes "Work" :super-classes]))))))

(deftest a-batch-may-change-the-schema-and-fix-the-data-together
  (h/with-context [ctx]
    (let [graph (catalogue ctx)]
      (doseq [[uri class] [["urn:novel" "Book"] ["urn:cy" "Person"] ["urn:di" "Person"]]] (add! ctx graph uri class))
      (h/ok! (link ctx graph "urn:novel" "cat:editedBy" "urn:cy"))
      (h/ok! (link ctx graph "urn:novel" "cat:editedBy" "urn:di"))
      (let [batch (grain/prepare ctx [[:update-predicate {:ontology-id graph :predicate "cat:editedBy" :policy {:functional? true}}]
                                      [:retract-relationship {:ontology-id graph
                                                              :relationship-id (relationship-id ctx graph "urn:novel" "urn:di")}]])]
        (is (nil? (category batch)) "the change may come first: the graph the append leaves satisfies it")
        (is (nil? (category (commit! ctx batch)))))
      (is (true? (get-in (o/get-ontology ctx graph) [:predicate-policies "cat:editedBy" :functional?])))
      (is (unchanged? ctx #(link ctx graph "urn:novel" "cat:editedBy" "urn:di"))))))

(deftest ontology-metadata-can-change
  (h/with-context [ctx]
    (let [graph (h/graph ctx)
          fields #((juxt :name :description :scope :base-uri) (o/get-ontology ctx graph))]
      (h/ok! (o/update-ontology! ctx graph {:name "Renamed" :description "A new description"}))
      (is (= ["Renamed" "A new description" :domain "urn:fixture:"] (fields))
          "the fields a change does not name stay as they were")
      (is (= :cognitect.anomalies/incorrect (category (o/update-ontology! ctx graph {:name " "}))))
      (is (nil? (category (commit! ctx (grain/prepare ctx [[:update-ontology {:ontology-id graph :base-uri "urn:moved:"}]])))))
      (is (= "urn:moved:" (:base-uri (o/get-ontology ctx graph)))))))

(deftest an-ontology-update-naming-no-field-is-rejected
  (h/with-context [ctx]
    (let [graph (h/graph ctx)
          revision (o/get-revision ctx graph)]
      (is (= :cognitect.anomalies/incorrect (category (o/update-ontology! ctx graph {}))))
      (is (= :cognitect.anomalies/incorrect (category (o/update-ontology! ctx graph {:name nil :scope nil})))
          "a field named as nil leaves it as it was, so the request names no change")
      (is (= :cognitect.anomalies/incorrect (category (grain/prepare ctx [[:update-ontology {:ontology-id graph}]])))
          "the batch form is rejected as the single form is")
      (is (= revision (o/get-revision ctx graph)) "nothing is recorded"))))

(deftest changes-conflict-with-concurrent-changes-to-their-ontology
  (h/with-context [ctx]
    (let [graph (catalogue ctx)]
      (testing "a prepared write and a concurrent class change"
        (let [creation (grain/prepare ctx [[:create-concept (assoc (thing "urn:late" "Book") :ontology-id graph)]])]
          (h/ok! (o/update-class! ctx graph {:class "Book" :super-classes ["Work" "Item"]}))
          (is (= :cognitect.anomalies/conflict (category (commit! ctx creation))))))
      (testing "a prepared property change and a concurrent write"
        (let [change (grain/prepare ctx [[:update-predicate {:ontology-id graph :predicate "cat:editedBy" :policy {:functional? true}}]])]
          (add! ctx graph "urn:later" "Book")
          (is (= :cognitect.anomalies/conflict (category (commit! ctx change))))))
      (testing "a prepared metadata change and a concurrent write"
        (let [change (grain/prepare ctx [[:update-ontology {:ontology-id graph :name "Elsewhere"}]])]
          (add! ctx graph "urn:latest" "Book")
          (is (= :cognitect.anomalies/conflict (category (commit! ctx change)))))))))
