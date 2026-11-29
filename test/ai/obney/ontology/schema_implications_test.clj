(ns ai.obney.ontology.schema-implications-test
  "Implying rules applied on read: property reads include refinements and views, class reads
   include subclasses, and transitive properties read with their closure on request.
   Derived from SchemaImplicationsAppliedOnRead."
  (:require [clojure.test :refer [deftest is testing]]
            [ai.obney.ontology.interface :as o]
            [ai.obney.ontology.support :as h]))

(defn- category [result] (:cognitect.anomalies/category result))
(defn- thing [uri class] (assoc (h/concept uri) :entity-type class))
(defn- add! [ctx graph uri class] (h/ok! (o/create-concept! ctx graph (thing uri class))))
(defn- link! [ctx graph subject predicate object]
  (h/ok! (o/create-relationship! ctx {:source-ontology-id graph :source-uri subject :target-ontology-id graph
                                      :target-uri object :predicate predicate})))
(defn- declare! [ctx graph class & {:as axioms}] (h/ok! (o/declare-class! ctx graph (merge {:class class} axioms))))
(defn- property! [ctx graph predicate policy] (h/ok! (o/register-predicate! ctx graph {:predicate predicate :policy policy})))
(defn- ends [records] (into #{} (map (juxt :source-uri :predicate :target-uri)) records))
(defn- uris [concepts] (into #{} (map :uri) concepts))

(defn- library
  "A library. Novels are books and books are works. Writing refines creating, and co-writing
   refines writing. Pairing is symmetric and refines relating. Part-of is transitive, with
   has-part as its inverse."
  [ctx]
  (let [graph (h/graph ctx)]
    (declare! ctx graph "Work")
    (declare! ctx graph "Book" :super-classes ["Work"])
    (declare! ctx graph "Novel" :super-classes ["Book"])
    (property! ctx graph "cat:createdBy" {})
    (property! ctx graph "cat:writtenBy" {:refines ["cat:createdBy"]})
    (property! ctx graph "cat:coWrittenBy" {:refines ["cat:writtenBy"]})
    (property! ctx graph "cat:citedBy" {})
    (property! ctx graph "cat:relatedTo" {})
    (property! ctx graph "cat:pairedWith" {:symmetric? true :refines ["cat:relatedTo"]})
    (property! ctx graph "cat:partOf" {:transitive? true :inverse "cat:hasPart"})
    (property! ctx graph "cat:hasPart" {:inverse "cat:partOf"})
    graph))

(deftest reading-a-property-returns-its-refinements
  (h/with-context [ctx]
    (let [graph (library ctx)]
      (doseq [uri ["urn:novel" "urn:ann" "urn:bob" "urn:cy" "urn:dee"]] (add! ctx graph uri "Thing"))
      (link! ctx graph "urn:novel" "cat:writtenBy" "urn:ann")
      (link! ctx graph "urn:novel" "cat:coWrittenBy" "urn:bob")
      (link! ctx graph "urn:novel" "cat:createdBy" "urn:cy")
      (link! ctx graph "urn:novel" "cat:citedBy" "urn:dee")
      (is (= #{["urn:novel" "cat:writtenBy" "urn:ann"] ["urn:novel" "cat:coWrittenBy" "urn:bob"]
               ["urn:novel" "cat:createdBy" "urn:cy"]}
             (ends (o/get-relationships ctx graph {:property "cat:createdBy" :concept "urn:novel"})))
          "every refinement, transitively, each with its own property")
      (is (= #{["urn:novel" "cat:writtenBy" "urn:ann"] ["urn:novel" "cat:coWrittenBy" "urn:bob"]}
             (ends (o/get-relationships ctx graph {:property "cat:writtenBy"})))
          "a narrower property returns only its own refinements, across the ontology")
      (is (= #{} (ends (o/get-relationships ctx graph {:property "cat:createdBy" :concept "urn:ann"})))
          "the default direction is outgoing")
      (is (= #{["urn:novel" "cat:writtenBy" "urn:ann"]}
             (ends (o/get-relationships ctx graph {:property "cat:createdBy" :concept "urn:ann" :direction :incoming})))))))

(deftest property-reads-follow-symmetric-and-inverse-views
  (h/with-context [ctx]
    (let [graph (library ctx)]
      (doseq [uri ["urn:x" "urn:y" "urn:chapter" "urn:book"]] (add! ctx graph uri "Thing"))
      (link! ctx graph "urn:x" "cat:pairedWith" "urn:y")
      (link! ctx graph "urn:chapter" "cat:partOf" "urn:book")
      (is (= #{["urn:y" "cat:pairedWith" "urn:x"]}
             (ends (o/get-relationships ctx graph {:property "cat:relatedTo" :concept "urn:y"})))
          "the symmetric view of a refinement")
      (is (= #{["urn:book" "cat:hasPart" "urn:chapter"]}
             (ends (o/get-relationships ctx graph {:property "cat:hasPart" :concept "urn:book"})))
          "the inverse view")
      (is (every? :relationship-id (o/get-relationships ctx graph {:property "cat:hasPart" :concept "urn:book"}))
          "a view carries the identifier of the relationship it shows"))))

(deftest reading-a-class-returns-its-subclass-instances
  (h/with-context [ctx]
    (let [graph (library ctx)]
      (add! ctx graph "urn:essay" "Work")
      (add! ctx graph "urn:atlas" "Book")
      (add! ctx graph "urn:saga" "Novel")
      (add! ctx graph "urn:note" "Note")
      (is (= #{"urn:essay" "urn:atlas" "urn:saga"} (uris (o/get-concepts ctx {:ontology-id graph :class "Work"}))))
      (is (= #{"urn:atlas" "urn:saga"} (uris (o/get-concepts ctx {:ontology-id graph :class "Book"}))))
      (is (= #{"urn:note"} (uris (o/get-concepts ctx {:ontology-id graph :class "Note"})))
          "an undeclared class has its own instances only")
      (is (= #{} (uris (o/get-concepts ctx {:ontology-id graph :class "Pamphlet"})))))))

(deftest a-transitive-property-reads-with-its-closure-on-request
  (h/with-context [ctx]
    (let [graph (library ctx)
          before (count (:relationships (o/export-snapshot ctx graph)))]
      (doseq [uri ["urn:ch-1" "urn:book-1" "urn:series-1" "urn:shelf-1"]] (add! ctx graph uri "Thing"))
      (link! ctx graph "urn:ch-1" "cat:partOf" "urn:book-1")
      (link! ctx graph "urn:book-1" "cat:partOf" "urn:series-1")
      (link! ctx graph "urn:series-1" "cat:partOf" "urn:shelf-1")
      (link! ctx graph "urn:shelf-1" "cat:partOf" "urn:book-1")
      (is (= #{["urn:ch-1" "cat:partOf" "urn:book-1"]}
             (ends (o/get-relationships ctx graph {:property "cat:partOf" :concept "urn:ch-1"})))
          "without the closure, only stored relationships and views")
      (let [closure (o/get-relationships ctx graph {:property "cat:partOf" :concept "urn:ch-1" :transitive? true})]
        (is (= #{["urn:ch-1" "cat:partOf" "urn:book-1"] ["urn:ch-1" "cat:partOf" "urn:series-1"]
                 ["urn:ch-1" "cat:partOf" "urn:shelf-1"]}
               (ends closure))
            "the closure follows the chain and terminates on a cycle")
        (is (= #{"urn:series-1" "urn:shelf-1"} (into #{} (comp (filter :inferred?) (map :target-uri)) closure))
            "inferred relationships are marked")
        (is (not-any? :inferred? (filter #(= "urn:book-1" (:target-uri %)) closure)) "a stored one is not"))
      (is (= (+ before 8) (count (:relationships (o/export-snapshot ctx graph))))
          "inferred relationships are never stored: four stored relationships and their four inverse views")
      (is (= :cognitect.anomalies/incorrect
             (category (o/get-relationships ctx graph {:property "cat:citedBy" :concept "urn:ch-1" :transitive? true})))
          "asking for the closure of a property that is not transitive"))))

(deftest transitivity-can-be-declared-later
  (h/with-context [ctx]
    (let [graph (library ctx)]
      (doseq [uri ["urn:a" "urn:b" "urn:c"]] (add! ctx graph uri "Thing"))
      (link! ctx graph "urn:a" "cat:citedBy" "urn:b")
      (link! ctx graph "urn:b" "cat:citedBy" "urn:c")
      (h/ok! (o/update-predicate! ctx graph {:predicate "cat:citedBy" :policy {:transitive? true}}))
      (is (true? (get-in (o/get-ontology ctx graph) [:predicate-policies "cat:citedBy" :transitive?])))
      (is (contains? (ends (o/get-relationships ctx graph {:property "cat:citedBy" :concept "urn:a" :transitive? true}))
                     ["urn:a" "cat:citedBy" "urn:c"])))))

(deftest reads-that-name-no-property-or-class-are-unchanged
  (h/with-context [ctx]
    (let [graph (library ctx)]
      (doseq [uri ["urn:ch-1" "urn:book-1" "urn:series-1"]] (add! ctx graph uri "Book"))
      (link! ctx graph "urn:ch-1" "cat:partOf" "urn:book-1")
      (link! ctx graph "urn:book-1" "cat:partOf" "urn:series-1")
      (testing "relationships"
        (is (= (o/get-relationships ctx graph) (o/get-relationships ctx graph {})))
        (is (not-any? :inferred? (o/get-relationships ctx graph)))
        (is (= 4 (count (o/get-relationships ctx graph))) "two stored relationships and their two inverse views"))
      (testing "concepts"
        (is (= #{"urn:ch-1" "urn:book-1" "urn:series-1"} (uris (o/get-concepts ctx {:ontology-id graph})))
            "a concept read without a class is unchanged")))))
