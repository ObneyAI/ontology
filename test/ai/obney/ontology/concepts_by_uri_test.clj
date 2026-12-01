(ns ai.obney.ontology.concepts-by-uri-test
  "A host reads a set of concepts by URI in one read: get-concepts and get-concept-map with
   :uris return exactly the named concepts of one ontology, each as get-concept-by-uri returns
   it, so a host that needs a target's n related concepts makes one read instead of n.
   Derived from BoundedReads."
  (:require [clojure.test :refer [deftest is]]
            [ai.obney.ontology.interface :as o]
            [ai.obney.ontology.support :as h]))

(defn- fixture!
  "An ontology with concepts a, b, c and d; b is narrower than a."
  [ctx]
  (let [oid (h/graph ctx)]
    (doseq [u ["urn:fixture:a" "urn:fixture:b" "urn:fixture:c" "urn:fixture:d"]] (h/add! ctx oid u))
    (h/ok! (o/create-relationship! ctx {:source-ontology-id oid :target-ontology-id oid
                                        :source-uri "urn:fixture:b" :target-uri "urn:fixture:a"
                                        :predicate "skos:broader"}))
    oid))

(deftest uris-select-exactly-the-named-concepts
  (h/with-context [ctx]
    (let [oid (fixture! ctx)
          got (o/get-concepts ctx {:ontology-id oid :uris ["urn:fixture:b" "urn:fixture:a" "urn:fixture:missing"]})]
      (is (= ["urn:fixture:a" "urn:fixture:b"] (mapv :uri got))
          "the named concepts that exist, in get-concepts order; a missing one is absent")
      (is (= (mapv #(o/get-concept-by-uri ctx oid %) ["urn:fixture:a" "urn:fixture:b"]) got)
          "each record is what a point read returns, relationship views included"))))

(deftest a-concept-map-takes-the-same-uris
  (h/with-context [ctx]
    (let [oid (fixture! ctx)]
      (is (= {[oid "urn:fixture:c"] (o/get-concept-by-uri ctx oid "urn:fixture:c")}
             (o/get-concept-map ctx {:ontology-id oid :uris ["urn:fixture:c"]}))))))

(deftest no-uris-select-nothing
  (h/with-context [ctx]
    (let [oid (fixture! ctx)]
      (is (= [] (o/get-concepts ctx {:ontology-id oid :uris []})))
      (is (= {} (o/get-concept-map ctx {:ontology-id oid :uris []}))))))

(deftest uris-narrow-with-the-other-filters
  (h/with-context [ctx]
    (let [oid (fixture! ctx)]
      (is (= ["urn:fixture:b"]
             (mapv :uri (o/get-concepts ctx {:ontology-id oid :uris ["urn:fixture:b" "urn:fixture:c"]
                                             :broader-uri "urn:fixture:a"})))
          "together with :broader-uri, only the named concepts under that parent")
      (is (= []
             (mapv :uri (o/get-concepts ctx {:ontology-id oid :uris ["urn:fixture:c" "urn:fixture:d"]
                                             :broader-uri "urn:fixture:a"})))
          "named concepts that are not under the parent select nothing"))))

(deftest uris-are-read-from-named-ontologies
  (h/with-context [ctx]
    (let [oid (fixture! ctx)]
      (is (h/anomaly? (o/get-concepts ctx {:uris ["urn:fixture:a"]})) "without :ontology-id or :ontology-ids")
      (is (= (o/get-concepts ctx {:ontology-id oid :uris ["urn:fixture:a"]})
             (o/get-concepts ctx {:ontology-ids [oid] :uris ["urn:fixture:a"]}))
          "with :ontology-ids, the same records as with :ontology-id")
      (is (h/anomaly? (o/get-concepts ctx {:ontology-id oid :uris ["urn:fixture:a" ""]})) "with a blank URI")
      (is (h/anomaly? (o/get-concepts ctx {:ontology-id oid :uris "urn:fixture:a"})) "not a collection")
      (is (= :cognitect.anomalies/not-found
             (:cognitect.anomalies/category (o/get-concepts ctx {:ontology-id (random-uuid) :uris ["urn:fixture:a"]})))
          "a missing ontology is not found"))))
