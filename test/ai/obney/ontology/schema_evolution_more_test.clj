(ns ai.obney.ontology.schema-evolution-more-test
  "More behaviour of schema evolution: rules that stop binding, what a rejection reports, replay
   and the bound on the work a check does. Derived from SchemaEvolutionValidated,
   UpdateClassDeclaration, UpdatePredicatePolicy and UpdateOntologyMetadata."
  (:require [clojure.test :refer [deftest is testing]]
            [ai.obney.grain.event-store-v3.interface :as es]
            [ai.obney.ontology.grain :as grain]
            [ai.obney.ontology.core.constraints :as constraints]
            [ai.obney.ontology.interface :as o]
            [ai.obney.ontology.support :as h]))

(defn- category [result] (:cognitect.anomalies/category result))
(defn- thing [uri class] (assoc (h/concept uri) :entity-type class))
(defn- add! [ctx graph uri class] (h/ok! (o/create-concept! ctx graph (thing uri class))))
(defn- edge [graph subject predicate object]
  {:source-ontology-id graph :source-uri subject :target-ontology-id graph :target-uri object :predicate predicate})
(defn- link [ctx graph subject predicate object] (o/create-relationship! ctx (edge graph subject predicate object)))
(defn- id [ctx graph uri] (:concept-id (o/get-concept-by-uri ctx graph uri)))
(defn- relationship-id [ctx graph subject object]
  (:relationship-id (first (filter #(and (= subject (:source-uri %)) (= object (:target-uri %)))
                                   (o/get-relationships ctx graph)))))
(defn- unchanged?
  "Whether f is rejected and records nothing."
  [ctx f]
  (let [before (count (h/graph-events ctx))
        result (f)]
    (and (some? (category result)) (= before (count (h/graph-events ctx))))))

(def ^:private one-book [{:property "cat:hasChapter" :direction :incoming}])

(defn- shelf
  "Books and chapters, with no rule yet that a chapter belongs to exactly one book."
  [ctx]
  (let [graph (h/graph ctx)]
    (h/ok! (o/declare-class! ctx graph {:class "Book"}))
    (h/ok! (o/register-predicate! ctx graph {:predicate "cat:hasChapter" :policy {:domain "Book"}}))
    (h/ok! (o/register-predicate! ctx graph {:predicate "cat:editedBy" :policy {}}))
    (h/ok! (o/declare-class! ctx graph {:class "Chapter"}))
    graph))

(deftest turning-identity-stability-off-lets-a-later-delete-commit
  (h/with-context [ctx]
    (let [graph (h/graph ctx)]
      (h/ok! (o/declare-class! ctx graph {:class "Book" :identity-stable? true}))
      (add! ctx graph "urn:novel" "Book")
      (is (unchanged? ctx #(o/delete-concept! ctx graph (id ctx graph "urn:novel") {})))
      (h/ok! (o/update-class! ctx graph {:class "Book" :identity-stable? false}))
      (is (nil? (category (o/delete-concept! ctx graph (id ctx graph "urn:novel") {})))
          "the rule no longer binds, also instances that existed before the change")
      (is (nil? (o/get-concept-by-uri ctx graph "urn:novel"))))))

(deftest removing-a-restriction-lets-an-instance-lose-its-relationship
  (h/with-context [ctx]
    (let [graph (shelf ctx)]
      (add! ctx graph "urn:book" "Book")
      (add! ctx graph "urn:ch" "Chapter")
      (h/ok! (link ctx graph "urn:book" "cat:hasChapter" "urn:ch"))
      (let [retract #(o/retract-relationship! ctx graph (relationship-id ctx graph "urn:book" "urn:ch") {})]
        (is (= one-book (:exactly-once (h/ok! (o/update-class! ctx graph {:class "Chapter" :exactly-once one-book}))))
            "the chapter already has its book, so the restriction holds")
        (is (unchanged? ctx retract) "the restriction binds while the class declares it")
        (is (= [] (:exactly-once (h/ok! (o/update-class! ctx graph {:class "Chapter" :exactly-once []})))))
        (is (nil? (category (retract))))
        (is (= :cognitect.anomalies/incorrect (category (o/update-class! ctx graph {:class "Chapter" :exactly-once one-book})))
            "the chapter that lost its book now breaks the restriction it would regain")))))

(deftest a-violation-lists-its-property-and-a-message
  (h/with-context [ctx]
    (let [graph (shelf ctx)]
      (doseq [[uri class] [["urn:novel" "Book"] ["urn:cy" "Person"] ["urn:di" "Person"]]] (add! ctx graph uri class))
      (h/ok! (link ctx graph "urn:novel" "cat:editedBy" "urn:cy"))
      (h/ok! (link ctx graph "urn:novel" "cat:editedBy" "urn:di"))
      (let [result (o/update-predicate! ctx graph {:predicate "cat:editedBy" :policy {:functional? true}})]
        (is (= :cognitect.anomalies/incorrect (category result)))
        (is (= [{:rule :functional :uri "urn:novel" :property "cat:editedBy"}]
               (mapv #(dissoc % :message) (:violations result)))
            "one entry for each rule, URI and property, however many relationships break it")
        (is (every? #(and (string? (:message %)) (seq (:message %))) (:violations result)))
        (is (re-find #"1 violation" (:cognitect.anomalies/message result)) "the message gives the count")
        (is (re-find #"urn:novel" (:message (first (:violations result)))))))))

(deftest a-replayed-log-reproduces-the-changed-schema
  (h/with-context [ctx]
    (h/with-context [replayed]
      (let [graph (shelf ctx)]
        (h/ok! (o/update-class! ctx graph {:class "Book" :super-classes [] :identity-stable? true :write-once [[:label]]}))
        (h/ok! (o/update-predicate! ctx graph {:predicate "cat:editedBy" :policy {:functional? true :domain "Book"}}))
        (h/ok! (o/update-predicate! ctx graph {:predicate "cat:editedBy" :policy {:domain nil}}))
        (h/ok! (o/update-ontology! ctx graph {:name "Renamed" :scope "catalogue" :description "Described" :base-uri "urn:moved:"}))
        (h/replay! ctx replayed)
        (let [original (o/get-ontology ctx graph) again (o/get-ontology replayed graph)]
          (is (= original again))
          (is (= {:functional? true} (get-in again [:predicate-policies "cat:editedBy"])))
          (is (true? (get-in again [:classes "Book" :identity-stable?])))
          (is (= ["Renamed" "catalogue" "Described" "urn:moved:"]
                 ((juxt :name :scope :description :base-uri) again)))
          (is (= (:revision original) (:revision again)))
          (is (= (map #(dissoc % :ontology-id) (o/list-ontologies ctx))
                 (map #(dissoc % :ontology-id) (o/list-ontologies replayed)))))))))

(deftest an-ordinary-write-after-a-schema-change-does-not-scan-the-ontology
  (h/with-context [ctx]
    (let [graph (shelf ctx)
          scans (atom 0)
          real constraints/schema-violations]
      (with-redefs [constraints/schema-violations (fn [s oid] (swap! scans inc) (real s oid))]
        (h/ok! (o/update-class! ctx graph {:class "Book" :identity-stable? true}))
        (is (= 1 @scans) "a schema change checks its ontology once")
        (reset! scans 0)
        (add! ctx graph "urn:book" "Book")
        (add! ctx graph "urn:ch" "Chapter")
        (h/ok! (link ctx graph "urn:book" "cat:hasChapter" "urn:ch"))
        (h/ok! (o/update-concept! ctx graph (id ctx graph "urn:book") {:changes {:label "Renamed book"}}))
        (h/ok! (o/update-ontology! ctx graph {:name "Metadata is not a schema change"}))
        (is (= 0 @scans) "ordinary writes and a metadata change scan nothing")))))

(defn- commit! [ctx prepared]
  (es/append (:event-store ctx) {:tenant-id (:tenant-id ctx)
                                 :events (vec (:command-result/events prepared))
                                 :cas (:command-result/cas prepared)}))

(deftest a-batch-whose-schema-change-the-graph-still-breaks-is-rejected
  (h/with-context [ctx]
    (let [graph (shelf ctx)]
      (doseq [[uri class] [["urn:novel" "Book"] ["urn:cy" "Person"] ["urn:di" "Person"]]] (add! ctx graph uri class))
      (h/ok! (link ctx graph "urn:novel" "cat:editedBy" "urn:cy"))
      (h/ok! (link ctx graph "urn:novel" "cat:editedBy" "urn:di"))
      (let [before (count (h/graph-events ctx))
            batch (grain/prepare ctx [[:update-predicate {:ontology-id graph :predicate "cat:editedBy" :policy {:functional? true}}]
                                      [:update-ontology {:ontology-id graph :name "Renamed"}]])]
        (is (= :cognitect.anomalies/incorrect (category batch)))
        (is (= [{:rule :functional :uri "urn:novel" :property "cat:editedBy"}]
               (mapv #(dissoc % :message) (:violations batch)))
            "the violations of the graph the batch leaves are listed")
        (is (= before (count (h/graph-events ctx))) "nothing is recorded")))))

(deftest a-prepared-write-conflicts-with-a-concurrent-property-or-metadata-change
  (h/with-context [ctx]
    (let [graph (shelf ctx)]
      (doseq [[uri class] [["urn:novel" "Book"] ["urn:cy" "Person"] ["urn:di" "Person"]]] (add! ctx graph uri class))
      (testing "a concurrent property change"
        (let [write (grain/prepare ctx [[:create-relationship (edge graph "urn:novel" "cat:editedBy" "urn:cy")]])]
          (h/ok! (o/update-predicate! ctx graph {:predicate "cat:editedBy" :policy {:functional? true}}))
          (is (= :cognitect.anomalies/conflict (category (commit! ctx write))))))
      (testing "a concurrent metadata change"
        (let [write (grain/prepare ctx [[:create-relationship (edge graph "urn:novel" "cat:editedBy" "urn:di")]])]
          (h/ok! (o/update-ontology! ctx graph {:name "Renamed"}))
          (is (= :cognitect.anomalies/conflict (category (commit! ctx write)))))))))
