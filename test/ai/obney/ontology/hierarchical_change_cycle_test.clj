(ns ai.obney.ontology.hierarchical-change-cycle-test
  "Making a property hierarchical is checked against the whole graph: a stored cycle refuses it."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [ai.obney.ontology.interface :as o]
            [ai.obney.ontology.support :as h]))

(deftest a-hierarchical-change-that-closes-a-cycle-is-refused-and-records-nothing
  (h/with-context [ctx]
    (let [graph (h/graph ctx)]
      (h/ok! (o/register-predicate! ctx graph {:predicate "net:within" :policy {}}))
      (doseq [uri ["urn:a" "urn:b"]] (h/ok! (o/create-concept! ctx graph (assoc (h/concept uri) :entity-type "Place"))))
      (doseq [[s t] [["urn:a" "urn:b"] ["urn:b" "urn:a"]]]
        (h/ok! (o/create-relationship! ctx {:source-ontology-id graph :source-uri s :target-ontology-id graph
                                            :target-uri t :predicate "net:within"})))
      (let [before (count (h/graph-events ctx))
            refused (o/update-predicate! ctx graph {:predicate "net:within" :policy {:hierarchical? true}})]
        (is (some? (:cognitect.anomalies/category refused)))
        (is (str/includes? (pr-str refused) "cycle"))
        (is (= before (count (h/graph-events ctx))))
        (is (= [] (o/ancestors ctx graph {:concept "urn:a"})) "the property stays non-hierarchical")))))
