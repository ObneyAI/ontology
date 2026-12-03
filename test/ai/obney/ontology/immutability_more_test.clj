(ns ai.obney.ontology.immutability-more-test
  "More behaviour of write-once fields and identity-stable classes: renames, batches,
   leaving a class, string keys and merges."
  (:require [clojure.test :refer [deftest is]]
            [ai.obney.ontology.grain :as grain]
            [ai.obney.ontology.interface :as o]
            [ai.obney.ontology.support :as h]))

(defn- category [result] (:cognitect.anomalies/category result))
(defn- rejected? [result] (some? (category result)))
(defn- thing [uri class & {:as fields}] (merge (assoc (h/concept uri) :entity-type class) fields))
(defn- add! [ctx graph uri class & {:as fields}] (h/ok! (o/create-concept! ctx graph (merge (thing uri class) fields))))
(defn- declare! [ctx graph class & {:as axioms}] (h/ok! (o/declare-class! ctx graph (merge {:class class} axioms))))
(defn- id [ctx graph uri] (:concept-id (o/get-concept-by-uri ctx graph uri)))
(defn- update! [ctx graph uri changes] (o/update-concept! ctx graph (id ctx graph uri) {:changes changes}))
(defn- attribute [ctx graph uri k] (get-in (o/get-concept-by-uri ctx graph uri) [:attributes k]))

(deftest a-rename-does-not-free-a-write-once-value
  (h/with-context [ctx]
    (let [graph (h/graph ctx)]
      (declare! ctx graph "Accession" :write-once [[:attributes :accession-number]])
      (add! ctx graph "urn:vase" "Accession" :attributes {:accession-number "1990.1"})
      (h/ok! (o/rename-concept! ctx graph (id ctx graph "urn:vase") {:new-uri "urn:urn"}))
      (is (rejected? (update! ctx graph "urn:urn" {:attributes {:accession-number "1990.2"}}))
          "the renamed concept is the same concept")
      (is (= "1990.1" (attribute ctx graph "urn:urn" :accession-number))))))

(deftest a-batch-that-sets-a-value-and-changes-it-is-rejected
  (h/with-context [ctx]
    (let [graph (h/graph ctx)]
      (declare! ctx graph "Accession" :write-once [[:attributes :accession-number]])
      (add! ctx graph "urn:vase" "Accession")
      (let [vase (id ctx graph "urn:vase")
            set-number #(vector :update-concept {:ontology-id graph :concept-id vase
                                                 :changes {:attributes {:accession-number %}}})]
        (is (rejected? (grain/prepare ctx [(set-number "1990.1") (set-number "1990.2")]))
            "the second change meets the value the first one set")
        (is (nil? (category (grain/prepare ctx [(set-number "1990.1")]))) "setting it once is fine")))))

(deftest a-concept-that-leaves-the-class-is-no-longer-bound
  (h/with-context [ctx]
    (let [graph (h/graph ctx)]
      (declare! ctx graph "Accession" :write-once [[:attributes :accession-number]])
      (add! ctx graph "urn:vase" "Accession" :attributes {:accession-number "1990.1"})
      (is (nil? (category (update! ctx graph "urn:vase" {:entity-type "Note"})))
          "the entity type is not write-once, so the concept may leave the class")
      (is (nil? (category (update! ctx graph "urn:vase" {:attributes {:accession-number "1990.2"}})))
          "outside the class, the value is free")
      (is (= "1990.2" (attribute ctx graph "urn:vase" :accession-number))))))

(deftest a-string-attribute-key-is-protected
  (h/with-context [ctx]
    (let [graph (h/graph ctx)]
      (declare! ctx graph "Specimen" :write-once [[:attributes "catalogue-no"]])
      (add! ctx graph "urn:moth" "Specimen" :attributes {"catalogue-no" "M-1"})
      (is (rejected? (update! ctx graph "urn:moth" {:attributes {"catalogue-no" "M-2"}})))
      (is (rejected? (update! ctx graph "urn:moth" {:attributes {}})) "removing it is a change")
      (is (nil? (category (update! ctx graph "urn:moth" {:attributes {"catalogue-no" "M-1" "room" "B"}}))))
      (is (= "M-1" (get-in (o/get-concept-by-uri ctx graph "urn:moth") [:attributes "catalogue-no"]))))))

(deftest a-merge-keeps-the-targets-write-once-value
  (h/with-context [ctx]
    (let [graph (h/graph ctx)]
      (declare! ctx graph "Accession" :write-once [[:attributes :accession-number]])
      (add! ctx graph "urn:vase" "Accession" :attributes {:accession-number "1990.1"})
      (add! ctx graph "urn:copy" "Accession" :attributes {:accession-number "1990.2"})
      (h/ok! (o/merge-concepts! ctx graph (id ctx graph "urn:copy") {:target-concept-id (id ctx graph "urn:vase")}))
      (is (= "1990.1" (attribute ctx graph "urn:vase" :accession-number))
          "the survivor holds its own value; the merged-away concept's value is not carried over")
      (is (nil? (o/get-concept-by-uri ctx graph "urn:copy"))))))
