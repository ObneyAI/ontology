(ns ai.obney.ontology.collection-selection-test
  "Any collection of URIs or concepts selects the same records, and a collection read refuses a
   selection key it does not recognise. Derived from CollectionArgumentsAreCollections and
   UnknownSelectionKeysAreRejected."
  (:require [clojure.test :refer [deftest is]]
            [clojure.string :as str]
            [ai.obney.ontology.interface :as o]
            [ai.obney.ontology.support :as h]))

(defn- zoo!
  "An animals ontology: cat and dog are narrower than mammal; sparrow is narrower than bird."
  [ctx]
  (let [oid (h/graph ctx)
        link! (fn [a b] (h/ok! (o/create-relationship! ctx {:source-ontology-id oid :target-ontology-id oid
                                                            :source-uri a :target-uri b :predicate "skos:broader"})))]
    (doseq [u ["urn:fixture:mammal" "urn:fixture:bird" "urn:fixture:cat" "urn:fixture:dog" "urn:fixture:sparrow"]]
      (h/add! ctx oid u))
    (link! "urn:fixture:cat" "urn:fixture:mammal")
    (link! "urn:fixture:dog" "urn:fixture:mammal")
    (link! "urn:fixture:sparrow" "urn:fixture:bird")
    oid))

(def ^:private named ["urn:fixture:dog" "urn:fixture:cat" "urn:fixture:dog"])

(deftest a-set-a-list-and-a-vector-of-uris-select-the-same-concepts
  (h/with-context [ctx]
    (let [oid (zoo! ctx)
          read (fn [uris] (o/get-concepts ctx {:ontology-id oid :uris uris}))
          by-vector (read (vec named))]
      (is (= ["urn:fixture:cat" "urn:fixture:dog"] (mapv :uri by-vector)))
      (is (= by-vector (read (set named))) "a set")
      (is (= by-vector (read (list "urn:fixture:cat" "urn:fixture:dog"))) "a list")
      (is (= by-vector (read (seq named))) "a seq")
      (is (= (o/get-concept-map ctx {:ontology-id oid :uris (vec named)})
             (o/get-concept-map ctx {:ontology-id oid :uris (set named)})) "a concept map takes a set"))))

(deftest a-set-a-list-and-a-vector-of-concepts-select-the-same-relationships
  (h/with-context [ctx]
    (let [oid (zoo! ctx)
          read (fn [concepts] (o/get-relationships ctx oid {:concepts concepts :direction :both}))
          by-vector (read (vec named))]
      (is (= 4 (count by-vector)) "each concept's relationship, seen from both ends")
      (is (= by-vector (read (set named))) "a set")
      (is (= by-vector (read (list "urn:fixture:cat" "urn:fixture:dog"))) "a list")
      (is (= by-vector (read (reverse named))) "any order"))))

(deftest an-unknown-selection-key-is-refused-by-name
  (h/with-context [ctx]
    (let [oid (zoo! ctx)
          refused (o/get-concepts ctx {:ontology-id oid :clas "urn:fixture:mammal"})]
      (is (h/anomaly? refused) "a misspelt filter never silently selects everything")
      (is (str/includes? (:cognitect.anomalies/message refused) ":clas") "the message names the key"))))
