(ns ai.obney.ontology.lossless-export-test
  "An export holds everything the graph holds, and importing it into a fresh ontology with the
   same header reproduces the graph, so a second export is identical. Derived from LosslessExport."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [ai.obney.ontology.interface :as o]
            [ai.obney.ontology.support :as h]))

(def ^:private base "http://example.org/workshop/")
(def ^:private header {:name "Workshop" :description "Parts, assemblies and tools." :scope :domain :base-uri base})

(defn- new-graph [ctx] (:ontology-id (h/ok! (o/create-ontology! ctx header))))

(def ^:private attributes
  {:code "B-12" :count 42 :weight 1.5 :in-stock true :grade :premium :retired nil
   :dimensions {"width" 10 "height" 2.5 "tags" ["steel" "flat"]}
   :supplier {:name "Acme" :tier :gold}
   :finishes #{:matte :gloss}
   "Legacy Code" "LX-1"
   :vendor/sku "V-77"})

(def ^:private bolt-id #uuid "11111111-1111-4111-8111-111111111111")
(def ^:private edge-id #uuid "22222222-2222-4222-8222-222222222222")

(defn- build!
  "A graph that uses every field and rule the library holds."
  [ctx graph]
  (doseq [[class axioms] [["Part" {}] ["Fastener" {:super-classes ["Part"] :write-once [[:attributes :code]]}]
                          ["Tool" {:disjoint-with ["Part"]}] ["Assembly" {:identity-stable? true}] ["Station" {:uri-stable? true}]
                          ["Implement" {:equivalent-to ["Tool"]}]]]
    (h/ok! (o/declare-class! ctx graph (merge {:class class} axioms))))
  (doseq [[predicate policy] [["shop:partOf" {:hierarchical? true :inverse "shop:hasPart"}]
                              ["shop:hasPart" {:inverse "shop:partOf"}]
                              ["shop:fastenedTo" {:refines ["shop:partOf"] :domain "Fastener" :functional? true}]
                              ["shop:compatibleWith" {:symmetric? true :transitive? true}]
                              ["shop:near" {:symmetric? false}]]]
    (h/ok! (o/register-predicate! ctx graph {:predicate predicate :policy policy})))
  (h/ok! (o/create-concept! ctx graph {:uri "urn:cart" :label "Cart" :description "A wheeled assembly."
                                       :entity-type "Assembly" :scope :domain}))
  (h/ok! (o/create-concept! ctx graph {:uri "urn:wheel" :label "Wheel" :description "Turns on an axle."
                                       :entity-type "Part" :broader ["urn:cart"] :alt-labels ["Castor" "Roller"]
                                       :indicators ["round" "rolls"]}))
  (h/ok! (o/create-concept! ctx graph {:uri "urn:bolt" :concept-id bolt-id :label "Bolt"
                                       :description "A threaded fastener.\nSee \"M8\"." :entity-type "Fastener"
                                       :attributes attributes}))
  (h/ok! (o/create-concept! ctx graph {:uri "urn:wrench" :label "Wrench" :description "Turns bolts." :entity-type "Tool"}))
  (h/ok! (o/create-concept! ctx graph {:uri "urn:spanner" :label "Spanner" :description "A wrench." :entity-type "Implement"}))
  (h/ok! (o/create-relationship! ctx {:source-ontology-id graph :source-uri "urn:bolt" :target-ontology-id graph
                                      :target-uri "urn:wheel" :predicate "shop:fastenedTo" :relationship-id edge-id
                                      :metadata {:confidence-class :extracted :evidence [{:source "manual" :quote "bolts on"}]}}))
  (h/ok! (o/create-relationship! ctx {:source-ontology-id graph :source-uri "urn:wrench" :target-ontology-id graph
                                      :target-uri "urn:spanner" :predicate "shop:compatibleWith"})))

(def ^:private concept-fields [:concept-id :uri :label :description :scope :entity-type :alt-labels :indicators :broader :attributes])

(defn- concepts [ctx graph]
  (into {} (map (juxt :uri #(select-keys % concept-fields))) (o/get-concepts ctx {:ontology-id graph})))

(defn- relationships [ctx graph]
  (set (map #(select-keys % [:relationship-id :source-uri :predicate :target-uri :metadata])
            (o/get-relationships ctx graph))))

(defn- schema [ctx graph] (select-keys (o/get-ontology ctx graph) [:classes :predicate-policies]))

(defn- statements
  "A snapshot's raw statements as statements: a part that is absent and a part that is empty are the
   same statement."
  [snapshot]
  (set (map #(into {} (remove (comp nil? val)) %) (:rdf-triples snapshot))))

(defn- import! [ctx graph ttl]
  (h/ok! (o/import-rdf! ctx graph {:content ttl :contribution-id (random-uuid)
                                   :source {:source-id (random-uuid) :content-hash "export"}})))

(deftest an-export-imports-into-a-fresh-ontology-unchanged
  (h/with-context [ctx]
    (let [a (new-graph ctx)
          _ (build! ctx a)
          first-export (:ttl-output (o/export-snapshot ctx a))]
      (h/with-context [fresh]
        (let [b (new-graph fresh)]
          (import! fresh b first-export)
          (is (= (concepts ctx a) (concepts fresh b)) "every concept field, identifier and attribute returns")
          (is (= (relationships ctx a) (relationships fresh b)) "every relationship returns with its identifier and metadata")
          (is (= (schema ctx a) (schema fresh b)) "every class declaration and predicate policy returns")
          (is (= first-export (:ttl-output (o/export-snapshot fresh b))) "a second export is identical"))))))

(deftest an-export-writes-every-field
  (h/with-context [ctx]
    (let [graph (new-graph ctx)
          _ (build! ctx graph)
          ttl (:ttl-output (o/export-snapshot ctx graph))
          lines (str/split-lines ttl)]
      (testing "labels carry no language tag"
        (is (some #(re-find #"prefLabel> \"Bolt\" \.$" %) lines))
        (is (not (str/includes? ttl "\"Bolt\"@en"))))
      (testing "the description is a definition, escaped"
        (is (some #(and (str/includes? % "skos/core#definition") (str/includes? % "A threaded fastener.\\nSee \\\"M8\\\".")) lines)))
      (testing "scalar attributes are typed literals"
        (is (some #(re-find #"\"42\"\^\^<http://www.w3.org/2001/XMLSchema#integer>" %) lines))
        (is (some #(re-find #"\"1.5\"\^\^<http://www.w3.org/2001/XMLSchema#double>" %) lines))
        (is (some #(re-find #"\"true\"\^\^<http://www.w3.org/2001/XMLSchema#boolean>" %) lines)))
      (testing "nested values JSON represents exactly are JSON literals"
        (is (some #(str/includes? % "^^<http://www.w3.org/1999/02/22-rdf-syntax-ns#JSON>") lines)))
      (testing "library fields and values use the library namespace"
        (is (some #(str/includes? % "<urn:ai.obney.ontology:") lines))
        (is (str/includes? ttl (str bolt-id)) "the concept's identifier is written"))
      (testing "a relationship is a statement on a stable IRI derived from its identifier"
        (is (some #(and (str/includes? % (str edge-id))
                        (str/includes? % "22-rdf-syntax-ns#subject>")) lines))
        (is (= ttl (:ttl-output (o/export-snapshot ctx graph))) "the export is deterministic"))
      (testing "classes and policies are OWL"
        (is (some #(str/includes? % "owl#Class>") lines))
        (is (some #(str/includes? % "owl#SymmetricProperty>") lines))
        (is (some #(str/includes? % "owl#FunctionalProperty>") lines))
        (is (some #(str/includes? % "owl#TransitiveProperty>") lines))
        (is (some #(str/includes? % "owl#inverseOf>") lines))
        (is (some #(str/includes? % "rdf-schema#subPropertyOf>") lines))
        (is (some #(str/includes? % "owl#disjointWith>") lines))
        (is (some #(str/includes? % "owl#equivalentClass>") lines))))))

(deftest attribute-values-of-every-kind-return-exactly
  (h/with-context [ctx]
    (let [a (new-graph ctx)]
      (h/ok! (o/create-concept! ctx a {:uri "urn:x" :label "X" :description "Everything." :attributes attributes}))
      (let [ttl (:ttl-output (o/export-snapshot ctx a))]
        (h/with-context [fresh]
          (let [b (new-graph fresh)]
            (import! fresh b ttl)
            (let [back (:attributes (o/get-concept-by-uri fresh b "urn:x"))]
              (is (= attributes back))
              (is (keyword? (:grade back)) "a keyword value stays a keyword")
              (is (contains? back :retired) "a nil value keeps its key")
              (is (set? (:finishes back)) "a set stays a set")
              (is (= :gold (get-in back [:supplier :tier])) "a keyword inside a nested value stays a keyword")
              (is (contains? back "Legacy Code") "a string key stays a string key")
              (is (contains? back :vendor/sku) "a namespaced keyword key stays namespaced"))))))))

(deftest a-concept-without-an-entity-type-returns-without-one
  (h/with-context [ctx]
    (let [a (new-graph ctx)]
      (h/ok! (o/create-concept! ctx a {:uri "urn:plain" :label "Plain" :description "No type given."}))
      (let [first-export (:ttl-output (o/export-snapshot ctx a))]
        (h/with-context [fresh]
          (let [b (new-graph fresh)]
            (import! fresh b first-export)
            (is (= (concepts ctx a) (concepts fresh b)) "the concept returns with no entity type")
            (is (= first-export (:ttl-output (o/export-snapshot fresh b))) "a second export is identical")))))))

(deftest an-import-of-an-export-that-fails-applies-nothing
  (h/with-context [ctx]
    (let [a (new-graph ctx)
          _ (build! ctx a)
          export (:ttl-output (o/export-snapshot ctx a))]
      (h/with-context [fresh]
        (let [b (new-graph fresh)
              _ (h/ok! (o/create-concept! fresh b {:uri "urn:wheel" :label "Wheel" :description "Already here."}))
              before {:schema (schema fresh b) :revision (o/get-revision fresh b)}
              refused (o/import-rdf! fresh b {:content export :contribution-id (random-uuid) :on-existing :fail
                                              :source {:source-id (random-uuid) :content-hash "export"}})]
          (is (:cognitect.anomalies/category refused) "the import is refused")
          (is (= before {:schema (schema fresh b) :revision (o/get-revision fresh b)})
              "the export's schema and data commit together or not at all"))))))

(deftest statements-the-library-did-not-understand-return-as-they-were
  (h/with-context [ctx]
    (let [a (new-graph ctx)
          xsd "http://www.w3.org/2001/XMLSchema#"
          foreign (str "<urn:s> <" base "p> \"x\"^^<" xsd "string> .\n"
                       "<urn:s> <urn:ai.obney.ontology:scope> \"y\" .\n")]
      (import! ctx a foreign)
      (let [first-snapshot (o/export-snapshot ctx a)]
        (is (seq (:rdf-triples first-snapshot)) "the graph holds statements it did not understand")
        (h/with-context [fresh]
          (let [b (new-graph fresh)
                _ (import! fresh b (:ttl-output first-snapshot))
                second-snapshot (o/export-snapshot fresh b)]
            (is (= (concepts ctx a) (concepts fresh b)) "no such statement becomes a concept field")
            (is (= (set (:rdf-triples first-snapshot)) (set (:rdf-triples second-snapshot)))
                "every such statement returns as it was")
            (is (= (:ttl-output first-snapshot) (:ttl-output second-snapshot)) "a second export is identical")))))))

(deftest a-statement-stored-without-its-empty-parts-returns-as-it-was
  (h/with-context [ctx]
    (let [a (new-graph ctx)]
      (h/ok! (o/import-contribution! ctx a {:contribution-id (random-uuid)
                                             :source {:source-id (random-uuid) :content-hash "hand"}
                                             :concepts [{:uri "urn:s" :label "S" :description "A subject."}]
                                             :rdf-triples [{:subject "urn:s" :predicate (str base "p") :literal "x"}
                                                           {:subject "urn:s" :predicate "urn:q" :object-uri "urn:o"}]}))
      (let [first-snapshot (o/export-snapshot ctx a)]
        (h/with-context [fresh]
          (let [b (new-graph fresh)
                _ (import! fresh b (:ttl-output first-snapshot))
                second-snapshot (o/export-snapshot fresh b)]
            (is (= (statements first-snapshot) (statements second-snapshot))
                "every statement returns as the same statement")
            (is (= (:ttl-output first-snapshot) (:ttl-output second-snapshot)) "a second export is identical")))))))

(deftest a-value-an-export-cannot-write-exactly-is-refused-naming-it
  (h/with-context [ctx]
    (doseq [[label value] [["a float EDN reads back as a different double" (float 1.1)]
                           ["a NaN inside a nested value" {"reading" ##NaN}]]]
      (testing label
        (let [graph (new-graph ctx)]
          (h/ok! (o/create-concept! ctx graph {:uri "urn:gauge" :label "Gauge" :description "Reads pressure."
                                               :attributes {:reading value}}))
          (let [refused (o/export-snapshot ctx graph)]
            (is (= :cognitect.anomalies/incorrect (:cognitect.anomalies/category refused)) "the export is refused")
            (is (re-find #"exactly" (str (:cognitect.anomalies/message refused))) "saying the value cannot be written exactly")))))))
