(ns ai.obney.ontology.prepare-validation-test
  "A batch operation is validated exactly like its single form: an invalid value shape is
   rejected as incorrect and nothing throws. Derived from PreparedBatchesChain."
  (:require [clojure.test :refer [deftest is testing]]
            [ai.obney.ontology.grain :as grain]
            [ai.obney.ontology.interface :as o]
            [ai.obney.ontology.support :as h]))

(defn- category [result] (:cognitect.anomalies/category result))

(defn- fixture [ctx]
  (let [graph (h/graph ctx)]
    (h/ok! (o/declare-class! ctx graph {:class "Book"}))
    (h/ok! (o/register-predicate! ctx graph {:predicate "cat:editedBy" :policy {}}))
    (h/ok! (o/create-concept! ctx graph (h/concept "urn:a")))
    (h/ok! (o/create-concept! ctx graph (h/concept "urn:b")))
    graph))

(defn- same-rejection
  "Whether the single form and the batch form of an operation both reject the request as incorrect,
   and neither throws."
  [ctx single batch-op args]
  (let [single-result (single)
        batch-result (grain/prepare ctx [[batch-op args]])]
    (and (= :cognitect.anomalies/incorrect (category single-result))
         (= :cognitect.anomalies/incorrect (category batch-result)))))

(deftest invalid-value-shapes-are-rejected-in-a-batch-as-in-the-single-form
  (h/with-context [ctx]
    (let [graph (fixture ctx)
          edge {:source-ontology-id graph :source-uri "urn:a" :target-ontology-id graph :target-uri "urn:b"}
          concept-id (:concept-id (o/get-concept-by-uri ctx graph "urn:a"))]
      (testing "create-concept"
        (doseq [bad [{:indicators "x"} {:alt-labels 5}]]
          (is (same-rejection ctx #(o/create-concept! ctx graph (merge (h/concept "urn:c") bad))
                              :create-concept (merge (h/concept "urn:c") bad {:ontology-id graph}))
              (pr-str bad))))
      (testing "update-concept"
        (is (same-rejection ctx #(o/update-concept! ctx graph concept-id {:changes {:alt-labels 5}})
                            :update-concept {:ontology-id graph :concept-id concept-id :changes {:alt-labels 5}})))
      (testing "create-relationship"
        (is (same-rejection ctx #(o/create-relationship! ctx (assoc edge :predicate 5))
                            :create-relationship (assoc edge :predicate 5))))
      (testing "register-predicate"
        (is (same-rejection ctx #(o/register-predicate! ctx graph {:predicate "cat:x" :policy {:refines "cat:editedBy"}})
                            :register-predicate {:ontology-id graph :predicate "cat:x" :policy {:refines "cat:editedBy"}})))
      (testing "declare-class"
        (doseq [bad [[[:uri]] [[:label :x]]]]
          (is (same-rejection ctx #(o/declare-class! ctx graph {:class "Odd" :write-once bad})
                              :declare-class {:ontology-id graph :class "Odd" :write-once bad})
              (pr-str bad))))
      (testing "update-class"
        (is (same-rejection ctx #(o/update-class! ctx graph {:class "Book" :write-once [[:uri]]})
                            :update-class {:ontology-id graph :class "Book" :write-once [[:uri]]}))
        (is (same-rejection ctx #(o/update-class! ctx graph {:class "Book" :super-classes "Book"})
                            :update-class {:ontology-id graph :class "Book" :super-classes "Book"})))
      (testing "update-predicate"
        (is (same-rejection ctx #(o/update-predicate! ctx graph {:predicate "cat:editedBy" :policy {:functional? "yes"}})
                            :update-predicate {:ontology-id graph :predicate "cat:editedBy" :policy {:functional? "yes"}}))
        (is (same-rejection ctx #(o/update-predicate! ctx graph {:predicate "cat:editedBy" :policy {:inverse "cat:unregistered"}})
                            :update-predicate {:ontology-id graph :predicate "cat:editedBy" :policy {:inverse "cat:unregistered"}})
            "an inverse must be a registered property, in a batch too"))
      (testing "update-ontology"
        (is (same-rejection ctx #(o/update-ontology! ctx graph {:name 5})
                            :update-ontology {:ontology-id graph :name 5}))
        (is (same-rejection ctx #(o/update-ontology! ctx graph {:base-uri 5})
                            :update-ontology {:ontology-id graph :base-uri 5})))
      (testing "import-contribution"
        (let [bad (assoc (h/request ctx graph [(assoc (h/concept "urn:d") :alt-labels 5)]) :expected-revision nil)]
          (is (same-rejection ctx #(o/import-contribution! ctx graph bad)
                              :import-contribution (assoc bad :ontology-id graph))))))))
