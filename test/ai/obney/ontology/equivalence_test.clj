(ns ai.obney.ontology.equivalence-test
  "Equivalent classes and equivalent properties, and same-as links that never merge. Equivalent
   classes have the same instances, and equivalent properties the same relationships, for every
   read and every rule; an equivalence holds both ways whichever side declares it. Derived from
   SchemaImplicationsAppliedOnRead."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [ai.obney.ontology.core.projection :as projection]
            [ai.obney.ontology.interface :as o]
            [ai.obney.ontology.support :as h]))

(defn- category [result] (:cognitect.anomalies/category result))
(defn- rejected? [result] (some? (category result)))
(defn- thing [uri class & {:as fields}] (merge (assoc (h/concept uri) :entity-type class) fields))
(defn- add! [ctx graph uri class & {:as fields}] (h/ok! (o/create-concept! ctx graph (merge (thing uri class) fields))))
(defn- declare! [ctx graph class & {:as axioms}] (h/ok! (o/declare-class! ctx graph (merge {:class class} axioms))))
(defn- property! [ctx graph predicate policy] (h/ok! (o/register-predicate! ctx graph {:predicate predicate :policy policy})))
(defn- relate [ctx graph subject predicate object]
  (o/create-relationship! ctx {:source-ontology-id graph :source-uri subject :target-ontology-id graph
                               :target-uri object :predicate predicate}))
(defn- link! [ctx graph subject predicate object] (h/ok! (relate ctx graph subject predicate object)))
(defn- id [ctx graph uri] (:concept-id (o/get-concept-by-uri ctx graph uri)))
(defn- uris [concepts] (into #{} (map :uri) concepts))
(defn- triples [relationships] (into #{} (map (juxt :source-uri :predicate :target-uri)) relationships))

(defn- unchanged?
  "Whether f is rejected, for a reason that names `reason`, and records nothing."
  [ctx reason f]
  (let [before (count (h/graph-events ctx))
        result (f)]
    (and (rejected? result)
         (str/includes? (pr-str result) reason)
         (= before (count (h/graph-events ctx))))))

(deftest equivalent-classes-have-the-same-instances
  (h/with-context [ctx]
    (let [graph (h/graph ctx)]
      (declare! ctx graph "Book")
      (declare! ctx graph "Monograph" :equivalent-to ["Book"])
      (declare! ctx graph "Novel" :super-classes ["Monograph"])
      (add! ctx graph "urn:atlas" "Book")
      (add! ctx graph "urn:treatise" "Monograph")
      (add! ctx graph "urn:saga" "Novel")
      (add! ctx graph "urn:note" "Note")
      (is (= #{"urn:atlas" "urn:treatise" "urn:saga"} (uris (o/get-concepts ctx {:ontology-id graph :class "Book"})))
          "a read of Book includes Monograph's instances and its subclass's")
      (is (= #{"urn:atlas" "urn:treatise" "urn:saga"} (uris (o/get-concepts ctx {:ontology-id graph :class "Monograph"})))
          "the equivalence holds both ways, though only Monograph declares it")
      (is (= #{"urn:saga"} (uris (o/get-concepts ctx {:ontology-id graph :class "Novel"}))))
      (is (= ["Book"] (get-in (o/get-ontology ctx graph) [:classes "Monograph" :equivalent-to]))
          "the declaration reads back as declared"))))

(deftest equivalent-properties-have-the-same-relationships
  (h/with-context [ctx]
    (let [graph (h/graph ctx)]
      (property! ctx graph "lib:writtenBy" {})
      (property! ctx graph "lib:authoredBy" {:equivalent-to ["lib:writtenBy"]})
      (property! ctx graph "lib:coWrittenBy" {:refines ["lib:authoredBy"]})
      (doseq [uri ["urn:atlas" "urn:treatise" "urn:saga" "urn:alice" "urn:bob" "urn:carol"]] (add! ctx graph uri "Concept"))
      (link! ctx graph "urn:atlas" "lib:writtenBy" "urn:alice")
      (link! ctx graph "urn:treatise" "lib:authoredBy" "urn:bob")
      (link! ctx graph "urn:saga" "lib:coWrittenBy" "urn:carol")
      (let [all #{["urn:atlas" "lib:writtenBy" "urn:alice"] ["urn:treatise" "lib:authoredBy" "urn:bob"]
                  ["urn:saga" "lib:coWrittenBy" "urn:carol"]}]
        (is (= all (triples (o/get-relationships ctx graph {:property "lib:writtenBy"})))
            "each keeps its own property; the equivalent's refinement is included")
        (is (= all (triples (o/get-relationships ctx graph {:property "lib:authoredBy"})))
            "the equivalence holds both ways"))
      (is (= #{["urn:saga" "lib:coWrittenBy" "urn:carol"]}
             (triples (o/get-relationships ctx graph {:property "lib:coWrittenBy"})))
          "a refinement does not gain its general property's relationships")
      (is (= ["urn:bob"] (mapv :uri (o/neighbours ctx graph {:concept "urn:treatise" :properties ["lib:writtenBy"]})))
          "traversal follows the equivalent property"))))

(deftest the-rules-of-either-equivalent-bind-both
  (h/with-context [ctx]
    (let [graph (h/graph ctx)]
      (property! ctx graph "lib:writtenBy" {:functional? true})
      (property! ctx graph "lib:authoredBy" {:equivalent-to ["lib:writtenBy"]})
      (declare! ctx graph "Book" :write-once [[:attributes :isbn]])
      (declare! ctx graph "Monograph" :equivalent-to ["Book"])
      (declare! ctx graph "Periodical" :disjoint-with ["Book"])
      (add! ctx graph "urn:treatise" "Monograph" :attributes {:isbn "978-1"})
      (doseq [uri ["urn:alice" "urn:bob"]] (add! ctx graph uri "Concept"))
      (link! ctx graph "urn:treatise" "lib:writtenBy" "urn:alice")
      (is (unchanged? ctx "urn:treatise" #(relate ctx graph "urn:treatise" "lib:authoredBy" "urn:bob"))
          "a functional property allows one value across its equivalent")
      (is (unchanged? ctx "isbn" #(o/update-concept! ctx graph (id ctx graph "urn:treatise") {:changes {:attributes {:isbn "978-2"}}}))
          "Book's write-once field binds Monograph's instances")
      (is (unchanged? ctx "disjoint" #(o/declare-class! ctx graph {:class "Gazette" :super-classes ["Monograph" "Periodical"]}))
          "a class under Monograph and Periodical would put Book's instances in a class disjoint with Book"))))

(deftest an-equivalence-the-schema-or-the-graph-contradicts-is-rejected
  (h/with-context [ctx]
    (let [graph (h/graph ctx)]
      (declare! ctx graph "Book")
      (declare! ctx graph "Magazine" :disjoint-with ["Book"])
      (is (unchanged? ctx "disjoint" #(o/update-class! ctx graph {:class "Magazine" :equivalent-to ["Book"]}))
          "a class equivalent to a class it is disjoint with")
      (is (unchanged? ctx "disjoint" #(o/declare-class! ctx graph {:class "Zine" :equivalent-to ["Magazine" "Book"]})))
      (property! ctx graph "lib:shelvedAt" {})
      (add! ctx graph "urn:atlas" "Book")
      (is (unchanged? ctx "urn:atlas" #(o/declare-class! ctx graph {:class "Volume" :equivalent-to ["Book"]
                                                         :exactly-once [{:property "lib:shelvedAt" :direction :outgoing}]}))
          "Volume's restriction would bind Book's instances, and the atlas is shelved nowhere")
      (declare! ctx graph "Novel" :super-classes ["Book"])
      (add! ctx graph "urn:saga" "Novel")
      (is (unchanged? ctx "disjoint" #(o/declare-class! ctx graph {:class "Tome" :equivalent-to ["Book"] :disjoint-with ["Novel"]}))
          "every novel is a book, so it would be a Tome and a Novel, which Tome declares disjoint"))))

(deftest declaring-an-equivalence-the-graph-breaks-is-rejected
  (h/with-context [ctx]
    (let [graph (h/graph ctx)]
      (property! ctx graph "lib:writtenBy" {:functional? true})
      (property! ctx graph "lib:authoredBy" {})
      (doseq [uri ["urn:treatise" "urn:alice" "urn:bob" "urn:dave"]] (add! ctx graph uri "Concept"))
      (link! ctx graph "urn:treatise" "lib:writtenBy" "urn:alice")
      (link! ctx graph "urn:treatise" "lib:authoredBy" "urn:bob")
      (let [result (o/update-predicate! ctx graph {:predicate "lib:authoredBy" :policy {:equivalent-to ["lib:writtenBy"]}})]
        (is (rejected? result) "the treatise would hold two values of one functional property")
        (is (str/includes? (pr-str result) "urn:treatise") "the rejection names the concept that breaks it"))
      (link! ctx graph "urn:treatise" "lib:authoredBy" "urn:dave")
      (is (unchanged? ctx "urn:treatise" #(o/register-predicate! ctx graph {:predicate "lib:penBy"
                                                              :policy {:equivalent-to ["lib:authoredBy"] :functional? true}}))
          "a new property's rule binds its equivalent's relationships")
      (declare! ctx graph "Book" :exactly-once [{:property "lib:writtenBy" :direction :outgoing}])
      (declare! ctx graph "Monograph")
      (add! ctx graph "urn:essay" "Monograph")
      (is (unchanged? ctx "urn:essay" #(o/update-class! ctx graph {:class "Monograph" :equivalent-to ["Book"]}))
          "the essay would be a Book, and it has no author"))))

(deftest an-equivalence-names-declared-classes-and-registered-properties
  (h/with-context [ctx]
    (let [graph (h/graph ctx)]
      (declare! ctx graph "Book")
      (property! ctx graph "lib:writtenBy" {})
      (is (= :cognitect.anomalies/incorrect (category (o/declare-class! ctx graph {:class "Monograph" :equivalent-to ["Nowhere"]}))))
      (is (= :cognitect.anomalies/incorrect (category (o/update-class! ctx graph {:class "Book" :equivalent-to ["Nowhere"]}))))
      (is (= :cognitect.anomalies/incorrect
             (category (o/register-predicate! ctx graph {:predicate "lib:authoredBy" :policy {:equivalent-to ["lib:unregistered"]}}))))
      (is (= :cognitect.anomalies/incorrect
             (category (o/update-predicate! ctx graph {:predicate "lib:writtenBy" :policy {:equivalent-to ["lib:unregistered"]}}))))
      (h/ok! (o/update-class! ctx graph {:class "Book" :equivalent-to []}))
      (is (= [] (get-in (o/get-ontology ctx graph) [:classes "Book" :equivalent-to])) "an empty equivalence reads back"))))

(deftest same-as-links-never-merge-or-change-the-concepts-they-link
  (h/with-context [ctx]
    (let [graph (h/graph ctx)
          fields [:concept-id :uri :label :description :entity-type :attributes]]
      (doseq [uri ["urn:a" "urn:b" "urn:c"]] (add! ctx graph uri "Concept" :attributes {:origin uri}))
      (let [before (into {} (map (fn [uri] [uri (select-keys (o/get-concept-by-uri ctx graph uri) fields)])) ["urn:a" "urn:b" "urn:c"])]
        (link! ctx graph "urn:a" "owl:sameAs" "urn:b")
        (link! ctx graph "urn:b" "owl:sameAs" "urn:c")
        (is (= before (into {} (map (fn [uri] [uri (select-keys (o/get-concept-by-uri ctx graph uri) fields)])) ["urn:a" "urn:b" "urn:c"]))
            "each concept keeps its identity and fields")
        (is (= #{"urn:a" "urn:b" "urn:c"} (uris (o/get-concepts ctx {:ontology-id graph}))) "nothing is merged away")
        (is (contains? (triples (o/get-relationships ctx graph {:concept "urn:b" :property "owl:sameAs"})) ["urn:b" "owl:sameAs" "urn:a"])
            "same-as is symmetric")
        (let [closure (o/get-relationships ctx graph {:concept "urn:a" :property "owl:sameAs" :transitive? true})]
          (is (some #(and (= ["urn:a" "owl:sameAs" "urn:c"] ((juxt :source-uri :predicate :target-uri) %)) (:inferred? %)) closure)
              "same-as is transitive by default, so its closure is readable, and the inferred link is never stored"))))))

(deftest declarations-read-with-equivalence-raised-the-projection-generation
  (is (<= 5 projection/projection-generation)
      "every recorded graph reads owl:sameAs as transitive and every class declaration with :equivalent-to, so a projection an earlier library cached is never read"))
