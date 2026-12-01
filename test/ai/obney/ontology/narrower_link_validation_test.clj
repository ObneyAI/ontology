(ns ai.obney.ontology.narrower-link-validation-test
  "A relationship written on skos:narrower is the inverse view of skos:broader, so creating one is
   validated exactly as creating the broader link it stands for: a cycle, a missing endpoint and a
   link to another ontology are refused the same way. Derived from LinkConcepts and
   HierarchyConsistency."
  (:require [clojure.test :refer [deftest is testing]]
            [ai.obney.ontology.interface :as o]
            [ai.obney.ontology.support :as h]))

(defn- graph [ctx name] (:ontology-id (h/ok! (o/create-ontology! ctx {:name name}))))

(defn- concept! [ctx graph uri & {:as more}]
  (h/ok! (o/create-concept! ctx graph (merge {:uri uri :label uri :description (str "The " uri ".")} more))))

(defn- link [source-graph source predicate target-graph target]
  {:source-ontology-id source-graph :source-uri source :predicate predicate
   :target-ontology-id target-graph :target-uri target})

(defn- category [result] (:cognitect.anomalies/category result))

(deftest a-narrower-link-is-refused-wherever-its-broader-link-would-be
  (h/with-context [ctx]
    (let [shop (graph ctx "Workshop")
          other (graph ctx "Elsewhere")]
      (concept! ctx shop "urn:cart")
      (concept! ctx shop "urn:wheel" :broader ["urn:cart"])
      (concept! ctx other "urn:barrow")
      (doseq [[label narrower broader]
              [["a link that would close a cycle"
                (link shop "urn:wheel" "skos:narrower" shop "urn:cart")
                (link shop "urn:cart" "skos:broader" shop "urn:wheel")]
               ["a link to a concept that does not exist"
                (link shop "urn:cart" "skos:narrower" shop "urn:missing")
                (link shop "urn:missing" "skos:broader" shop "urn:cart")]
               ["a link to another ontology, which the hierarchy does not allow"
                (link shop "urn:cart" "skos:narrower" other "urn:barrow")
                (link other "urn:barrow" "skos:broader" shop "urn:cart")]]]
        (testing label
          (let [before (o/get-revision ctx shop)
                refused-broader (o/create-relationship! ctx broader)
                refused-narrower (o/create-relationship! ctx narrower)]
            (is (some? (category refused-broader)) "the broader link is refused")
            (is (= (category refused-broader) (category refused-narrower)) "the narrower link is refused the same way")
            (is (= before (o/get-revision ctx shop)) "nothing is recorded")))))))

(deftest a-valid-narrower-link-reads-as-its-broader-link
  (h/with-context [ctx]
    (let [shop (graph ctx "Workshop")]
      (concept! ctx shop "urn:cart")
      (concept! ctx shop "urn:wheel")
      (h/ok! (o/create-relationship! ctx (link shop "urn:cart" "skos:narrower" shop "urn:wheel")))
      (is (= ["urn:cart"] (vec (:broader (o/get-concept-by-uri ctx shop "urn:wheel"))))))))
