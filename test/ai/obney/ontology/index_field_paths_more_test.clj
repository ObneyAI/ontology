(ns ai.obney.ontology.index-field-paths-more-test
  "Behaviour of index field paths the spec-derived tests leave open. Derived from DerivedIndexes."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [ai.obney.ontology.embedder :as embedder]
            [ai.obney.ontology.index-store :as index-store]
            [ai.obney.ontology.interface :as o]
            [ai.obney.ontology.support :as h]))

(defn- recording-embedder [seen]
  (reify embedder/Embedder
    (model-id [_] "len")
    (embed-texts [_ texts] (swap! seen into texts) (mapv (fn [t] [(double (count t)) 1.0]) texts))))

(defn- indexed [ctx fields seen]
  (assoc ctx
         :ontology/store-id (random-uuid)
         :ontology/index-store (index-store/directory-index-store
                                 (.toFile (java.nio.file.Files/createTempDirectory "ontology-field-paths-more-" (make-array java.nio.file.attribute.FileAttribute 0))))
         :ontology/indexes {:notes {:kind :vector :fields fields :embedder (recording-embedder seen)}}))

(deftest a-path-to-a-collection-renders-its-elements-sorted
  (h/with-context [base]
    (let [seen (atom [])
          ctx (indexed base [[:attributes :tags]] seen)
          graph (h/graph ctx)]
      (h/ok! (o/create-concept! ctx graph {:uri "urn:a" :label "A" :description "d" :attributes {:tags ["pear" "apple" "fig"]}}))
      (h/ok! (o/catch-up-index! ctx graph :notes))
      (is (some #{"apple fig pear"} @seen)))))

(deftest a-path-rooted-at-a-relationship-view-is-caught-up-when-a-relationship-changes
  (h/with-context [base]
    (let [seen (atom [])
          ctx (indexed base [[:broader]] seen)
          graph (h/graph ctx)]
      (h/add! ctx graph "urn:child")
      (h/add! ctx graph "urn:parent-one")
      (h/add! ctx graph "urn:parent-two")
      (h/ok! (o/create-relationship! ctx {:source-ontology-id graph :source-uri "urn:child" :target-ontology-id graph
                                          :target-uri "urn:parent-one" :predicate "skos:broader"}))
      (h/ok! (o/catch-up-index! ctx graph :notes))
      (is (some #(str/includes? % "urn:parent-one") @seen))
      (h/ok! (o/create-relationship! ctx {:source-ontology-id graph :source-uri "urn:child" :target-ontology-id graph
                                          :target-uri "urn:parent-two" :predicate "skos:broader"}))
      (h/ok! (o/catch-up-index! ctx graph :notes))
      (is (some #(str/includes? % "urn:parent-two") @seen) "the later relationship change reaches the index"))))

(deftest the-error-names-the-ill-formed-field
  (h/with-context [base]
    (let [ctx (indexed base [:label ["attributes" :x]] (atom []))
          graph (h/graph ctx)
          r (o/catch-up-index! ctx graph :notes)]
      (is (= :cognitect.anomalies/incorrect (:cognitect.anomalies/category r)))
      (is (str/includes? (:cognitect.anomalies/message r) (pr-str ["attributes" :x]))))))
