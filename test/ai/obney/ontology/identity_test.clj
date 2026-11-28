(ns ai.obney.ontology.identity-test
  "Caller-chosen identifiers and rejection of unsupported request fields.
   Derived from CallerChosenIdentifiers, UnsupportedFieldsAreRejected and the
   InitializeOntology and AddConcept identifier preconditions."
  (:require [clojure.test :refer [deftest is testing]]
            [ai.obney.ontology.grain :as grain]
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

(defn- names-field? [result field]
  (and (= :cognitect.anomalies/incorrect (category result))
       (boolean (re-find (re-pattern (name field)) (str (:cognitect.anomalies/message result))))))

(deftest chosen-identifier-is-never-a-request-identifier
  (h/with-context [ctx]
    (let [graph (h/graph ctx)
          shared (random-uuid)]
      (h/ok! (o/create-concept! ctx graph (assoc (h/concept "urn:first") :request-id shared)))
      (let [result (o/create-concept! ctx graph (assoc (h/concept "urn:second") :concept-id shared))]
        (is (= shared (:concept-id (h/ok! result))))
        (is (= "urn:second" (:uri (o/get-concept ctx graph shared))))))))

(deftest same-identifier-and-definition-under-a-new-request-replays
  (h/with-context [ctx]
    (let [graph (h/graph ctx)
          wanted (random-uuid)
          definition (assoc (h/concept "urn:replayed") :concept-id wanted)
          first-result (h/ok! (o/create-concept! ctx graph (assoc definition :request-id (random-uuid))))
          events (count (h/graph-events ctx))
          second-result (h/ok! (o/create-concept! ctx graph (assoc definition :request-id (random-uuid))))]
      (is (= first-result second-result))
      (is (= events (count (h/graph-events ctx)))))))

(deftest identifier-of-a-deleted-or-merged-concept-is-not-reused
  (h/with-context [ctx]
    (let [graph (h/graph ctx)
          deleted (random-uuid)
          merged (random-uuid)
          survivor (h/add! ctx graph "urn:survivor")]
      (h/ok! (o/create-concept! ctx graph (assoc (h/concept "urn:deleted") :concept-id deleted)))
      (h/ok! (o/delete-concept! ctx graph deleted {}))
      (testing "re-creating with a deleted concept's identifier is a conflict, never a false success"
        (is (= :cognitect.anomalies/conflict
               (category (o/create-concept! ctx graph (assoc (h/concept "urn:deleted") :concept-id deleted)))))
        (is (nil? (o/get-concept-by-uri ctx graph "urn:deleted"))))
      (h/ok! (o/create-concept! ctx graph (assoc (h/concept "urn:merged") :concept-id merged)))
      (h/ok! (o/merge-concepts! ctx graph merged {:target-concept-id (:concept-id survivor)}))
      (testing "re-creating with a merged-away concept's identifier is a conflict"
        (is (= :cognitect.anomalies/conflict
               (category (o/create-concept! ctx graph (assoc (h/concept "urn:fresh") :concept-id merged)))))
        (is (nil? (o/get-concept-by-uri ctx graph "urn:fresh")))))))

(deftest concept-identifiers-are-unique-within-their-ontology
  (h/with-context [ctx]
    (let [first-graph (h/graph ctx)
          second-graph (h/graph ctx)
          wanted (random-uuid)]
      (h/ok! (o/create-concept! ctx first-graph (assoc (h/concept "urn:shared") :concept-id wanted)))
      (h/ok! (o/create-concept! ctx second-graph (assoc (h/concept "urn:shared") :concept-id wanted)))
      (is (= wanted (:concept-id (o/get-concept-by-uri ctx second-graph "urn:shared")))))))

(deftest import-honours-a-chosen-concept-identifier
  (h/with-context [ctx]
    (let [graph (h/graph ctx)
          wanted (random-uuid)]
      (h/ok! (o/import-contribution! ctx graph (h/request ctx graph [(assoc (h/concept "urn:imported") :concept-id wanted)])))
      (is (= wanted (:concept-id (o/get-concept-by-uri ctx graph "urn:imported")))))))

(deftest import-entry-with-a-conflicting-identifier-is-a-conflict
  (h/with-context [ctx]
    (let [graph (h/graph ctx)
          existing (h/add! ctx graph "urn:existing")
          before (count (h/graph-events ctx))]
      (testing "an entry that resolves to a concept with a different identifier"
        (is (= :cognitect.anomalies/conflict
               (category (o/import-contribution! ctx graph
                           (h/request ctx graph [(assoc (h/concept "urn:existing") :concept-id (random-uuid))]))))))
      (testing "an entry whose identifier already names a different concept"
        (is (= :cognitect.anomalies/conflict
               (category (o/import-contribution! ctx graph
                           (h/request ctx graph [(assoc (h/concept "urn:new") :concept-id (:concept-id existing))]))))))
      (is (= before (count (h/graph-events ctx))))
      (is (nil? (o/get-concept-by-uri ctx graph "urn:new"))))))

(deftest unsupported-fields-are-rejected
  (h/with-context [ctx]
    (let [graph (h/graph ctx)
          concept (h/add! ctx graph "urn:a")
          _ (h/add! ctx graph "urn:b")
          before (count (h/graph-events ctx))]
      (testing "create-ontology!"
        (is (names-field? (o/create-ontology! ctx {:name "X" :colour "red"}) :colour)))
      (testing "create-concept!"
        (is (names-field? (o/create-concept! ctx graph (assoc (h/concept "urn:c") :colour "red")) :colour)))
      (testing "update-concept! request"
        (is (names-field? (o/update-concept! ctx graph (:concept-id concept) {:changes {:label "New"} :colour "red"}) :colour)))
      (testing "update-concept! changes, alongside a real change"
        (is (names-field? (o/update-concept! ctx graph (:concept-id concept) {:changes {:label "New" :colour "red"}}) :colour))
        (is (= "urn:a" (:label (o/get-concept-by-uri ctx graph "urn:a")))))
      (testing "create-relationship!"
        (is (names-field? (o/create-relationship! ctx {:source-ontology-id graph :source-uri "urn:a"
                                                       :target-ontology-id graph :target-uri "urn:b"
                                                       :predicate "skos:related" :colour "red"})
                          :colour)))
      (testing "import-contribution! request"
        (is (names-field? (o/import-contribution! ctx graph (assoc (h/request ctx graph [(h/concept "urn:d")]) :colour "red"))
                          :colour)))
      (testing "import-contribution! concept entry"
        (is (names-field? (o/import-contribution! ctx graph (h/request ctx graph [(assoc (h/concept "urn:e") :colour "red")]))
                          :colour)))
      (testing "import-contribution! relationship entry"
        (is (names-field? (o/import-contribution! ctx graph
                            (assoc (h/request ctx graph [(h/concept "urn:f") (h/concept "urn:g")])
                                   :relationships [{:subject "urn:f" :predicate "skos:related" :object "urn:g" :colour "red"}]))
                          :colour)))
      (testing "import-rdf!"
        (is (names-field? (o/import-rdf! ctx graph {:contribution-id (random-uuid) :expected-revision (o/get-revision ctx graph)
                                                    :source {:source-id (random-uuid) :content-hash "rdf"}
                                                    :content "<urn:h> <http://www.w3.org/2000/01/rdf-schema#label> \"H\" .\n"
                                                    :colour "red"})
                          :colour)))
      (is (= before (count (h/graph-events ctx))) "a rejected request records nothing"))))

(deftest unsupported-fields-are-rejected-by-every-mutation
  (h/with-context [ctx]
    (let [graph (h/graph ctx)
          source (h/add! ctx graph "urn:source")
          target (h/add! ctx graph "urn:target")
          before (count (h/graph-events ctx))]
      (testing "delete-concept!"
        (is (names-field? (o/delete-concept! ctx graph (:concept-id source) {:colour "red"}) :colour)))
      (testing "rename-concept!"
        (is (names-field? (o/rename-concept! ctx graph (:concept-id source) {:new-uri "urn:renamed" :colour "red"}) :colour)))
      (testing "merge-concepts!"
        (is (names-field? (o/merge-concepts! ctx graph (:concept-id source) {:target-concept-id (:concept-id target) :colour "red"})
                          :colour)))
      (testing "register-predicate!"
        (is (names-field? (o/register-predicate! ctx graph {:predicate "ex:partOf" :policy {:symmetric? true} :colour "red"})
                          :colour)))
      (testing "prepare-vocabulary concept entry"
        (is (names-field? (grain/prepare-vocabulary ctx {:ontology {:name "Vocabulary" :request-id (random-uuid)}
                                                         :concepts [(assoc (h/concept "urn:v") :colour "red")]
                                                         :relationships []})
                          :colour)))
      (is (= before (count (h/graph-events ctx))) "a rejected request records nothing")
      (is (some? (o/get-concept-by-uri ctx graph "urn:source"))))))

(deftest import-entry-with-a-retired-identifier-is-a-conflict
  (h/with-context [ctx]
    (let [graph (h/graph ctx)
          retired (random-uuid)]
      (h/ok! (o/create-concept! ctx graph (assoc (h/concept "urn:gone") :concept-id retired)))
      (h/ok! (o/delete-concept! ctx graph retired {}))
      (let [before (count (h/graph-events ctx))]
        (is (= :cognitect.anomalies/conflict
               (category (o/import-contribution! ctx graph
                           (h/request ctx graph [(assoc (h/concept "urn:back") :concept-id retired)])))))
        (is (= before (count (h/graph-events ctx))))
        (is (nil? (o/get-concept-by-uri ctx graph "urn:back")))))))
