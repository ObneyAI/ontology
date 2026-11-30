(ns ai.obney.ontology.uri-stable-and-predicate-change-test
  "A class may declare its instances URI-stable: never renamed, though they may be merged into
   another concept or deleted (UriStableClasses). A property's characteristics (symmetric,
   inverse, hierarchical, cross-ontology) may change after registration, checked against the
   whole graph like every schema change (SchemaEvolutionValidated)."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [ai.obney.ontology.core.projection :as projection]
            [ai.obney.ontology.grain :as grain]
            [ai.obney.ontology.interface :as o]
            [ai.obney.ontology.support :as h]))

(defn- category [result] (:cognitect.anomalies/category result))
(defn- rejected? [result] (some? (category result)))
(defn- thing [uri class] (assoc (h/concept uri) :entity-type class))
(defn- add! [ctx graph uri class] (h/ok! (o/create-concept! ctx graph (thing uri class))))
(defn- declare! [ctx graph class & {:as axioms}] (h/ok! (o/declare-class! ctx graph (merge {:class class} axioms))))
(defn- property! [ctx graph predicate policy] (h/ok! (o/register-predicate! ctx graph {:predicate predicate :policy policy})))
(defn- id [ctx graph uri] (:concept-id (o/get-concept-by-uri ctx graph uri)))
(defn- relate [ctx graph subject predicate object]
  (o/create-relationship! ctx {:source-ontology-id graph :source-uri subject :target-ontology-id graph
                               :target-uri object :predicate predicate}))
(defn- link! [ctx graph subject predicate object] (h/ok! (relate ctx graph subject predicate object)))
(defn- hits [records] (into #{} (map (juxt :uri :predicate :direction)) records))

(defn- unchanged?
  "Whether f is rejected and records nothing."
  [ctx f]
  (let [before (count (h/graph-events ctx))
        result (f)]
    (and (rejected? result) (= before (count (h/graph-events ctx))))))

(defn- registry
  "A registry of stations whose URIs encode their codes. A station is URI-stable; an interchange is
   a station; a note is not."
  [ctx]
  (let [graph (h/graph ctx)]
    (declare! ctx graph "Station" :uri-stable? true)
    (declare! ctx graph "Interchange" :super-classes ["Station"])
    graph))

(deftest a-uri-stable-instance-is-never-renamed-but-may-be-merged-or-deleted
  (h/with-context [ctx]
    (let [graph (registry ctx)]
      (add! ctx graph "urn:station:kgx" "Station")
      (add! ctx graph "urn:station:stp" "Interchange")
      (add! ctx graph "urn:station:old-kgx" "Station")
      (add! ctx graph "urn:station:closed" "Station")
      (add! ctx graph "urn:note:1" "Note")
      (is (unchanged? ctx #(o/rename-concept! ctx graph (id ctx graph "urn:station:kgx") {:new-uri "urn:station:kings-cross"})))
      (is (unchanged? ctx #(o/rename-concept! ctx graph (id ctx graph "urn:station:stp") {:new-uri "urn:station:st-pancras"}))
          "a subclass instance")
      (is (unchanged? ctx #(o/update-concept! ctx graph (id ctx graph "urn:station:kgx") {:changes {:entity-type "Note"}}))
          "its class cannot change to one that lets it be renamed")
      (is (nil? (category (o/merge-concepts! ctx graph (id ctx graph "urn:station:old-kgx")
                                             {:target-concept-id (id ctx graph "urn:station:kgx")})))
          "it may be merged into another concept")
      (is (nil? (category (o/delete-concept! ctx graph (id ctx graph "urn:station:closed") {}))) "it may be deleted")
      (is (nil? (category (o/rename-concept! ctx graph (id ctx graph "urn:note:1") {:new-uri "urn:note:one"})))
          "an instance of a class without the rule renames as before")
      (is (true? (get-in (o/get-ontology ctx graph) [:classes "Station" :uri-stable?])))
      (is (false? (get-in (o/get-ontology ctx graph) [:classes "Interchange" :uri-stable?]))
          "the declaration reads back as declared; the subclass inherits the rule, not the flag"))))

(deftest uri-stability-holds-for-every-writer-and-existing-instances
  (h/with-context [ctx]
    (let [graph (registry ctx)]
      (add! ctx graph "urn:station:kgx" "Station")
      (is (rejected? (grain/prepare ctx [[:rename-concept {:ontology-id graph :concept-id (id ctx graph "urn:station:kgx")
                                                           :new-uri "urn:station:kings-cross"}]]))
          "a prepared batch")
      (add! ctx graph "urn:depot:1" "Depot")
      (h/ok! (o/declare-class! ctx graph {:class "Depot"}))
      (h/ok! (o/update-class! ctx graph {:class "Depot" :uri-stable? true}))
      (is (unchanged? ctx #(o/rename-concept! ctx graph (id ctx graph "urn:depot:1") {:new-uri "urn:depot:one"}))
          "an instance that existed before the class became URI-stable")
      (is (= :cognitect.anomalies/incorrect (category (o/declare-class! ctx graph {:class "Yard" :uri-stable? "yes"})))
          "the flag is a boolean"))))

(deftest identity-stable-still-forbids-merge-and-delete
  (h/with-context [ctx]
    (let [graph (h/graph ctx)]
      (declare! ctx graph "Landmark" :identity-stable? true)
      (add! ctx graph "urn:tower" "Landmark")
      (add! ctx graph "urn:sketch" "Note")
      (is (unchanged? ctx #(o/rename-concept! ctx graph (id ctx graph "urn:tower") {:new-uri "urn:spire"})))
      (is (unchanged? ctx #(o/merge-concepts! ctx graph (id ctx graph "urn:tower") {:target-concept-id (id ctx graph "urn:sketch")})))
      (is (unchanged? ctx #(o/delete-concept! ctx graph (id ctx graph "urn:tower") {}))))))

(deftest a-property-becomes-symmetric-after-its-relationships-land
  (h/with-context [ctx]
    (let [graph (h/graph ctx)]
      (property! ctx graph "net:connectsTo" {})
      (doseq [uri ["urn:a" "urn:b"]] (add! ctx graph uri "Station"))
      (link! ctx graph "urn:a" "net:connectsTo" "urn:b")
      (is (= #{} (hits (o/neighbours ctx graph {:concept "urn:b"}))) "not yet symmetric")
      (h/ok! (o/update-predicate! ctx graph {:predicate "net:connectsTo" :policy {:symmetric? true}}))
      (is (= #{["urn:a" "net:connectsTo" :outgoing]} (hits (o/neighbours ctx graph {:concept "urn:b"})))
          "the stored relationship now reads from both ends")
      (is (true? (get-in (o/get-ontology ctx graph) [:predicate-policies "net:connectsTo" :symmetric?]))))))

(deftest a-property-gains-an-inverse-and-becomes-hierarchical
  (h/with-context [ctx]
    (let [graph (h/graph ctx)]
      (property! ctx graph "net:within" {})
      (property! ctx graph "net:contains" {})
      (doseq [uri ["urn:platform" "urn:station" "urn:city"]] (add! ctx graph uri "Place"))
      (link! ctx graph "urn:platform" "net:within" "urn:station")
      (link! ctx graph "urn:station" "net:within" "urn:city")
      (h/ok! (o/update-predicate! ctx graph {:predicate "net:within" :policy {:inverse "net:contains"}}))
      (is (= #{["urn:platform" "net:contains" :outgoing]} (hits (o/neighbours ctx graph {:concept "urn:station" :properties ["net:contains"]})))
          "the inverse view appears for relationships that landed before")
      (is (= [] (o/ancestors ctx graph {:concept "urn:platform"})) "not yet hierarchical")
      (h/ok! (o/update-predicate! ctx graph {:predicate "net:within" :policy {:hierarchical? true}}))
      (is (= ["urn:station" "urn:city"] (mapv :uri (o/ancestors ctx graph {:concept "urn:platform"})))
          "ancestors follow it by default"))))

(deftest a-property-may-become-cross-ontology
  (h/with-context [ctx]
    (let [here (h/graph ctx)
          there (h/graph ctx)
          cross {:source-ontology-id here :source-uri "urn:line" :target-ontology-id there
                 :target-uri "urn:operator" :predicate "net:operatedBy"}]
      (property! ctx here "net:operatedBy" {})
      (add! ctx here "urn:line" "Line")
      (add! ctx there "urn:operator" "Operator")
      (is (rejected? (o/create-relationship! ctx cross)) "a link to another graph needs a cross-ontology property")
      (h/ok! (o/update-predicate! ctx here {:predicate "net:operatedBy" :policy {:cross-ontology? true}}))
      (is (nil? (category (o/create-relationship! ctx cross))))
      (let [refused (o/update-predicate! ctx here {:predicate "net:operatedBy" :policy {:cross-ontology? false}})]
        (is (rejected? refused) "the link that now exists would break the rule")
        (is (str/includes? (pr-str refused) "urn:line") "the rejection names it")))))

(deftest a-characteristic-change-the-graph-breaks-is-refused
  (h/with-context [ctx]
    (let [graph (h/graph ctx)]
      (property! ctx graph "net:servedBy" {:functional? true})
      (doseq [uri ["urn:a" "urn:b" "urn:hub"]] (add! ctx graph uri "Station"))
      (link! ctx graph "urn:a" "net:servedBy" "urn:hub")
      (link! ctx graph "urn:b" "net:servedBy" "urn:hub")
      (let [before (count (h/graph-events ctx))
            refused (o/update-predicate! ctx graph {:predicate "net:servedBy" :policy {:symmetric? true}})]
        (is (rejected? refused) "as symmetric, the hub would be served by two stations, and the property is functional")
        (is (str/includes? (pr-str refused) "urn:hub") "the rejection names the concept that breaks it")
        (is (= before (count (h/graph-events ctx))) "nothing is recorded"))
      (is (= :cognitect.anomalies/incorrect
             (category (o/update-predicate! ctx graph {:predicate "net:servedBy" :policy {:inverse "net:unregistered"}})))
          "an inverse must be a registered property"))))

(deftest declarations-read-with-uri-stability-raised-the-projection-generation
  (is (<= 6 projection/projection-generation)
      "every recorded class declaration reads with :uri-stable?, so a projection an earlier library cached is never read"))
