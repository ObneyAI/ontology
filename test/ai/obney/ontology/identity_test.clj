(ns ai.obney.ontology.identity-test
  "Caller-chosen identifiers and rejection of unsupported request fields.
   Derived from CallerChosenIdentifiers, UnsupportedFieldsAreRejected and the
   InitializeOntology and AddConcept identifier preconditions."
  (:require [clojure.test :refer [deftest is testing]]
            [ai.obney.ontology.interface :as o]
            [ai.obney.ontology.support :as h]))

(defn- category [result] (:cognitect.anomalies/category result))

(deftest caller-chosen-ontology-identifier-is-honoured
  (h/with-context [ctx]
    (let [wanted (random-uuid)
          result (h/ok! (o/create-ontology! ctx {:ontology-id wanted :name "Chosen"}))]
      (is (= wanted (:ontology-id result)))
      (is (= "Chosen" (:name (o/get-ontology ctx wanted)))))))

(deftest caller-chosen-concept-identifier-is-honoured
  (h/with-context [ctx]
    (let [graph (h/graph ctx)
          wanted (random-uuid)
          result (h/ok! (o/create-concept! ctx graph (assoc (h/concept "urn:chosen") :concept-id wanted)))]
      (is (= wanted (:concept-id result)))
      (is (= "urn:chosen" (:uri (o/get-concept ctx graph wanted)))))))

(deftest generated-identifiers-remain-the-default
  (h/with-context [ctx]
    (let [graph (h/graph ctx)
          concept (h/add! ctx graph "urn:generated")]
      (is (uuid? graph))
      (is (uuid? (:concept-id concept))))))

(deftest chosen-ontology-identifier-already-taken-is-a-conflict
  (h/with-context [ctx]
    (let [wanted (random-uuid)]
      (h/ok! (o/create-ontology! ctx {:ontology-id wanted :name "First"}))
      (is (= :cognitect.anomalies/conflict
             (category (o/create-ontology! ctx {:ontology-id wanted :name "Different"}))))
      (is (= "First" (:name (o/get-ontology ctx wanted)))))))

(deftest chosen-concept-identifier-already-taken-is-a-conflict
  (h/with-context [ctx]
    (let [graph (h/graph ctx)
          wanted (random-uuid)]
      (h/ok! (o/create-concept! ctx graph (assoc (h/concept "urn:one") :concept-id wanted)))
      (is (= :cognitect.anomalies/conflict
             (category (o/create-concept! ctx graph (assoc (h/concept "urn:two") :concept-id wanted)))))
      (is (nil? (o/get-concept-by-uri ctx graph "urn:two"))))))

(deftest same-identifier-and-request-replays-the-original-result
  (h/with-context [ctx]
    (let [wanted (random-uuid)
          request {:ontology-id wanted :name "Replayed"}
          first-result (h/ok! (o/create-ontology! ctx request))
          revision (o/get-revision ctx wanted)
          events (count (h/graph-events ctx))
          second-result (h/ok! (o/create-ontology! ctx request))]
      (is (= first-result second-result))
      (is (= revision (o/get-revision ctx wanted)))
      (is (= events (count (h/graph-events ctx)))))))

(deftest unsupported-fields-are-rejected
  (h/with-context [ctx]
    (let [graph (h/graph ctx)
          concept (h/add! ctx graph "urn:a")
          _ (h/add! ctx graph "urn:b")
          before (count (h/graph-events ctx))]
      (testing "create-ontology! names the unsupported field"
        (let [result (o/create-ontology! ctx {:name "X" :colour "red"})]
          (is (= :cognitect.anomalies/incorrect (category result)))
          (is (re-find #"colour" (str (:cognitect.anomalies/message result))))))
      (testing "create-concept!"
        (is (= :cognitect.anomalies/incorrect
               (category (o/create-concept! ctx graph (assoc (h/concept "urn:c") :colour "red"))))))
      (testing "update-concept! changes"
        (is (= :cognitect.anomalies/incorrect
               (category (o/update-concept! ctx graph (:concept-id concept) {:changes {:colour "red"}})))))
      (testing "create-relationship!"
        (is (= :cognitect.anomalies/incorrect
               (category (o/create-relationship! ctx {:source-ontology-id graph :source-uri "urn:a"
                                                      :target-ontology-id graph :target-uri "urn:b"
                                                      :predicate "skos:related" :colour "red"})))))
      (testing "import-contribution!"
        (is (= :cognitect.anomalies/incorrect
               (category (o/import-contribution! ctx graph (assoc (h/request ctx graph [(h/concept "urn:d")]) :colour "red"))))))
      (is (= before (count (h/graph-events ctx))) "a rejected request records nothing"))))
