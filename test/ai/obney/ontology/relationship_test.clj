(ns ai.obney.ontology.relationship-test
  "Relationship identity, metadata update and retraction.
   Derived from RelationshipLifecycle, LinkConcepts, UpdateRelationshipMetadata
   and RetractRelationship."
  (:require [clojure.test :refer [deftest is testing]]
            [ai.obney.ontology.interface :as o]
            [ai.obney.ontology.support :as h]))

(defn- category [result] (:cognitect.anomalies/category result))

(defn- link [graph source target & {:as more}]
  (merge {:source-ontology-id graph :source-uri source
          :target-ontology-id graph :target-uri target :predicate "app:partOf"}
         more))

(defn- part-of-graph [ctx]
  (let [graph (h/graph ctx)]
    (h/ok! (o/register-predicate! ctx graph {:predicate "app:partOf" :policy {:symmetric? false}}))
    graph))

(defn- stored [ctx graph source predicate target]
  (first (filter #(= [graph source predicate graph target]
                     ((juxt :source-ontology-id :source-uri :predicate :target-ontology-id :target-uri) %))
                 (o/get-relationships ctx graph))))

(defn- relationship-ids [ctx graph]
  (into #{} (map :relationship-id) (o/get-relationships ctx graph)))

(deftest every-relationship-carries-a-stable-identifier
  (h/with-context [ctx]
    (let [graph (part-of-graph ctx)]
      (h/add! ctx graph "urn:parent")
      (h/ok! (o/create-concept! ctx graph (assoc (h/concept "urn:child") :broader ["urn:parent"])))
      (h/add! ctx graph "urn:wheel")
      (let [created (h/ok! (o/create-relationship! ctx (link graph "urn:wheel" "urn:child")))]
        (h/ok! (o/import-contribution! ctx graph
                 (assoc (h/request ctx graph [(h/concept "urn:axle") (h/concept "urn:hub")])
                        :relationships [{:subject "urn:axle" :predicate "app:partOf" :object "urn:hub"}])))
        (testing "direct, hierarchy and imported relationships all carry identifiers"
          (is (uuid? (:relationship-id created)))
          (is (= (:relationship-id created) (:relationship-id (stored ctx graph "urn:wheel" "app:partOf" "urn:child"))))
          (is (uuid? (:relationship-id (stored ctx graph "urn:child" "skos:broader" "urn:parent"))))
          (is (uuid? (:relationship-id (stored ctx graph "urn:axle" "app:partOf" "urn:hub")))))
        (testing "identifiers are stable across reads and across a replay of history"
          (is (= (relationship-ids ctx graph) (relationship-ids ctx graph)))
          (h/with-context [fresh]
            (h/replay! ctx fresh)
            (is (= (relationship-ids ctx graph) (relationship-ids fresh graph)))))))))

(deftest caller-chosen-relationship-identifier-is-honoured
  (h/with-context [ctx]
    (let [graph (part-of-graph ctx)
          wanted (random-uuid)]
      (h/add! ctx graph "urn:a") (h/add! ctx graph "urn:b")
      (is (= wanted (:relationship-id (h/ok! (o/create-relationship! ctx (link graph "urn:a" "urn:b" :relationship-id wanted))))))
      (is (= wanted (:relationship-id (stored ctx graph "urn:a" "app:partOf" "urn:b")))))))

(deftest chosen-relationship-identifier-already-taken-is-a-conflict
  (h/with-context [ctx]
    (let [graph (part-of-graph ctx)
          wanted (random-uuid)]
      (doseq [uri ["urn:a" "urn:b" "urn:c"]] (h/add! ctx graph uri))
      (h/ok! (o/create-relationship! ctx (link graph "urn:a" "urn:b" :relationship-id wanted)))
      (is (= :cognitect.anomalies/conflict
             (category (o/create-relationship! ctx (link graph "urn:a" "urn:c" :relationship-id wanted)))))
      (is (nil? (stored ctx graph "urn:a" "app:partOf" "urn:c"))))))

(deftest same-relationship-identifier-and-definition-replays
  (h/with-context [ctx]
    (let [graph (part-of-graph ctx)
          wanted (random-uuid)]
      (h/add! ctx graph "urn:a") (h/add! ctx graph "urn:b")
      (let [definition (link graph "urn:a" "urn:b" :relationship-id wanted)
            first-result (h/ok! (o/create-relationship! ctx (assoc definition :request-id (random-uuid))))
            events (count (h/graph-events ctx))
            second-result (h/ok! (o/create-relationship! ctx (assoc definition :request-id (random-uuid))))]
        (is (= first-result second-result))
        (is (= events (count (h/graph-events ctx))))))))

(deftest a-second-identifier-cannot-duplicate-a-relationship
  (h/with-context [ctx]
    (let [graph (part-of-graph ctx)]
      (h/add! ctx graph "urn:a") (h/add! ctx graph "urn:b")
      (h/ok! (o/create-relationship! ctx (link graph "urn:a" "urn:b")))
      (is (= :cognitect.anomalies/conflict
             (category (o/create-relationship! ctx (link graph "urn:a" "urn:b" :relationship-id (random-uuid)))))))))

(deftest import-honours-and-guards-relationship-identifiers
  (h/with-context [ctx]
    (let [graph (part-of-graph ctx)
          wanted (random-uuid)]
      (h/ok! (o/import-contribution! ctx graph
               (assoc (h/request ctx graph [(h/concept "urn:a") (h/concept "urn:b")])
                      :relationships [{:subject "urn:a" :predicate "app:partOf" :object "urn:b" :relationship-id wanted}])))
      (is (= wanted (:relationship-id (stored ctx graph "urn:a" "app:partOf" "urn:b"))))
      (testing "re-importing the same relationship keeps its identifier"
        (h/ok! (o/import-contribution! ctx graph
                 (assoc (h/request ctx graph [(h/concept "urn:a") (h/concept "urn:b")])
                        :relationships [{:subject "urn:a" :predicate "app:partOf" :object "urn:b"}])))
        (is (= wanted (:relationship-id (stored ctx graph "urn:a" "app:partOf" "urn:b")))))
      (testing "an entry for an existing relationship under a different identifier is a conflict"
        (let [before (count (h/graph-events ctx))]
          (is (= :cognitect.anomalies/conflict
                 (category (o/import-contribution! ctx graph
                             (assoc (h/request ctx graph [(h/concept "urn:a") (h/concept "urn:b")])
                                    :relationships [{:subject "urn:a" :predicate "app:partOf" :object "urn:b"
                                                     :relationship-id (random-uuid)}])))))
          (is (= before (count (h/graph-events ctx)))))))))

(deftest updating-metadata-replaces-it
  (h/with-context [ctx]
    (let [graph (part-of-graph ctx)]
      (h/add! ctx graph "urn:a") (h/add! ctx graph "urn:b")
      (let [{:keys [relationship-id]} (h/ok! (o/create-relationship! ctx (link graph "urn:a" "urn:b" :metadata {:weight 1 :note "x"})))
            revision (o/get-revision ctx graph)
            request {:metadata {:weight 2} :request-id (random-uuid)}
            result (h/ok! (o/update-relationship! ctx graph relationship-id request))]
        (is (= relationship-id (:relationship-id result)))
        (is (= {:weight 2} (:metadata (stored ctx graph "urn:a" "app:partOf" "urn:b"))))
        (is (= (inc revision) (o/get-revision ctx graph)))
        (testing "a retry replays the original result"
          (let [events (count (h/graph-events ctx))]
            (is (= result (h/ok! (o/update-relationship! ctx graph relationship-id request))))
            (is (= events (count (h/graph-events ctx))))))))))

(deftest retracting-removes-and-retires
  (h/with-context [ctx]
    (let [graph (part-of-graph ctx)]
      (h/add! ctx graph "urn:a") (h/add! ctx graph "urn:b")
      (let [{:keys [relationship-id]} (h/ok! (o/create-relationship! ctx (link graph "urn:a" "urn:b")))
            revision (o/get-revision ctx graph)
            request {:request-id (random-uuid)}
            result (h/ok! (o/retract-relationship! ctx graph relationship-id request))]
        (is (= relationship-id (:relationship-id result)))
        (is (nil? (stored ctx graph "urn:a" "app:partOf" "urn:b")))
        (is (= (inc revision) (o/get-revision ctx graph)))
        (testing "a retry replays the original result"
          (is (= result (h/ok! (o/retract-relationship! ctx graph relationship-id request)))))
        (testing "the retired identifier is never reused"
          (is (= :cognitect.anomalies/conflict
                 (category (o/create-relationship! ctx (link graph "urn:a" "urn:b" :relationship-id relationship-id))))))))))

(deftest retracting-a-parent-relationship-removes-the-parent
  (h/with-context [ctx]
    (let [graph (h/graph ctx)]
      (h/add! ctx graph "urn:parent")
      (h/ok! (o/create-concept! ctx graph (assoc (h/concept "urn:child") :broader ["urn:parent"])))
      (let [{:keys [relationship-id]} (stored ctx graph "urn:child" "skos:broader" "urn:parent")]
        (h/ok! (o/retract-relationship! ctx graph relationship-id {}))
        (is (empty? (:broader (o/get-concept-by-uri ctx graph "urn:child"))))
        (is (empty? (:narrower (o/get-concept-by-uri ctx graph "urn:parent"))))))))

(deftest cross-ontology-retraction-advances-both-ontologies
  (h/with-context [ctx]
    (let [a (h/graph ctx) b (h/graph ctx)]
      (h/add! ctx a "urn:left") (h/add! ctx b "urn:right")
      (h/ok! (o/register-predicate! ctx a {:predicate "app:link" :policy {:cross-ontology? true}}))
      (let [{:keys [relationship-id]} (h/ok! (o/create-relationship! ctx {:source-ontology-id a :source-uri "urn:left"
                                                                         :target-ontology-id b :target-uri "urn:right"
                                                                         :predicate "app:link"}))
            ra (o/get-revision ctx a) rb (o/get-revision ctx b)]
        (h/ok! (o/retract-relationship! ctx a relationship-id {}))
        (is (= (inc ra) (o/get-revision ctx a)))
        (is (= (inc rb) (o/get-revision ctx b)))
        (is (empty? (o/get-relationships ctx b)))))))

(deftest missing-relationships-are-not-found
  (h/with-context [ctx]
    (let [graph (part-of-graph ctx)]
      (is (= :cognitect.anomalies/not-found (category (o/update-relationship! ctx graph (random-uuid) {:metadata {}}))))
      (is (= :cognitect.anomalies/not-found (category (o/retract-relationship! ctx graph (random-uuid) {})))))))

(deftest lifecycle-keeps-or-retires-relationship-identifiers
  (h/with-context [ctx]
    (let [graph (part-of-graph ctx)]
      (doseq [uri ["urn:a" "urn:b" "urn:c" "urn:d"]] (h/add! ctx graph uri))
      (let [a->b (:relationship-id (h/ok! (o/create-relationship! ctx (link graph "urn:a" "urn:b"))))
            c->b (:relationship-id (h/ok! (o/create-relationship! ctx (link graph "urn:c" "urn:b"))))
            d->b (:relationship-id (h/ok! (o/create-relationship! ctx (link graph "urn:d" "urn:b"))))
            a (o/get-concept-by-uri ctx graph "urn:a")
            c (o/get-concept-by-uri ctx graph "urn:c")
            d (o/get-concept-by-uri ctx graph "urn:d")]
        (testing "rename keeps the identifier"
          (h/ok! (o/rename-concept! ctx graph (:concept-id a) {:new-uri "urn:a2"}))
          (is (= a->b (:relationship-id (stored ctx graph "urn:a2" "app:partOf" "urn:b")))))
        (testing "merge retires the identifier it drops on collision"
          (h/ok! (o/merge-concepts! ctx graph (:concept-id c) {:target-concept-id (:concept-id d)}))
          (is (= d->b (:relationship-id (stored ctx graph "urn:d" "app:partOf" "urn:b"))))
          (is (= :cognitect.anomalies/conflict
                 (category (o/create-relationship! ctx (link graph "urn:d" "urn:a2" :relationship-id c->b))))))
        (testing "delete retires the identifiers of the relationships it removes"
          (h/ok! (o/delete-concept! ctx graph (:concept-id d) {}))
          (is (nil? (stored ctx graph "urn:d" "app:partOf" "urn:b")))
          (is (= :cognitect.anomalies/conflict
                 (category (o/create-relationship! ctx (link graph "urn:b" "urn:a2" :relationship-id d->b)))))
          (is (nil? (stored ctx graph "urn:b" "app:partOf" "urn:a2"))))))))

(deftest merge-keeps-the-identifier-of-a-redirected-relationship
  (h/with-context [ctx]
    (let [graph (part-of-graph ctx)]
      (doseq [uri ["urn:source" "urn:target" "urn:other"]] (h/add! ctx graph uri))
      (let [moved (:relationship-id (h/ok! (o/create-relationship! ctx (link graph "urn:source" "urn:other"))))
            source (o/get-concept-by-uri ctx graph "urn:source")
            target (o/get-concept-by-uri ctx graph "urn:target")]
        (h/ok! (o/merge-concepts! ctx graph (:concept-id source) {:target-concept-id (:concept-id target)}))
        (is (= moved (:relationship-id (stored ctx graph "urn:target" "app:partOf" "urn:other"))))))))

(deftest relationship-operations-reject-unsupported-fields
  (h/with-context [ctx]
    (let [graph (part-of-graph ctx)]
      (h/add! ctx graph "urn:a") (h/add! ctx graph "urn:b")
      (let [{:keys [relationship-id]} (h/ok! (o/create-relationship! ctx (link graph "urn:a" "urn:b")))]
        (doseq [result [(o/update-relationship! ctx graph relationship-id {:metadata {} :colour "red"})
                        (o/retract-relationship! ctx graph relationship-id {:colour "red"})]]
          (is (= :cognitect.anomalies/incorrect (category result)))
          (is (re-find #"colour" (str (:cognitect.anomalies/message result)))))
        (is (some? (stored ctx graph "urn:a" "app:partOf" "urn:b")))))))

(deftest symmetric-and-inverse-imports-resolve-to-the-existing-relationship
  (h/with-context [ctx]
    (let [graph (h/graph ctx)
          concepts [(h/concept "urn:a") (h/concept "urn:b")]
          import! (fn [relationships]
                    (h/ok! (o/import-contribution! ctx graph (assoc (h/request ctx graph concepts) :relationships relationships))))
          relationship-count (fn [predicates]
                               (count (into #{} (comp (filter #(predicates (:predicate %))) (map :relationship-id))
                                            (:relationships (o/export-snapshot ctx graph)))))]
      (h/ok! (o/register-predicate! ctx graph {:predicate "app:peer" :policy {:symmetric? true}}))
      (h/ok! (o/register-predicate! ctx graph {:predicate "app:owns" :policy {:inverse "app:owned-by"}}))
      (h/ok! (o/register-predicate! ctx graph {:predicate "app:owned-by" :policy {:inverse "app:owns"}}))
      (testing "a symmetric relationship imported in the other direction is the same relationship"
        (import! [{:subject "urn:a" :predicate "app:peer" :object "urn:b"}])
        (let [id (:relationship-id (stored ctx graph "urn:a" "app:peer" "urn:b"))]
          (import! [{:subject "urn:b" :predicate "app:peer" :object "urn:a"}])
          (is (= 1 (relationship-count #{"app:peer"})))
          (is (= id (:relationship-id (stored ctx graph "urn:b" "app:peer" "urn:a"))))
          (h/ok! (o/retract-relationship! ctx graph id {}))
          (is (nil? (stored ctx graph "urn:a" "app:peer" "urn:b")))
          (is (nil? (stored ctx graph "urn:b" "app:peer" "urn:a")))))
      (testing "an inverse relationship imported through its inverse predicate is the same relationship"
        (import! [{:subject "urn:a" :predicate "app:owns" :object "urn:b"}])
        (let [id (:relationship-id (stored ctx graph "urn:a" "app:owns" "urn:b"))]
          (import! [{:subject "urn:b" :predicate "app:owned-by" :object "urn:a"}])
          (is (= 1 (relationship-count #{"app:owns" "app:owned-by"})))
          (h/ok! (o/retract-relationship! ctx graph id {}))
          (is (nil? (stored ctx graph "urn:b" "app:owned-by" "urn:a"))))))))

(deftest either-connected-ontology-addresses-a-relationship
  (h/with-context [ctx]
    (let [a (h/graph ctx) b (h/graph ctx)]
      (h/add! ctx a "urn:left") (h/add! ctx b "urn:right")
      (h/ok! (o/register-predicate! ctx a {:predicate "app:link" :policy {:cross-ontology? true :symmetric? true}}))
      (let [{:keys [relationship-id]} (h/ok! (o/create-relationship! ctx {:source-ontology-id a :source-uri "urn:left"
                                                                         :target-ontology-id b :target-uri "urn:right"
                                                                         :predicate "app:link"}))
            seen-from-b (into #{} (map :relationship-id) (o/get-relationships ctx b))]
        (is (= #{relationship-id} seen-from-b))
        (h/ok! (o/update-relationship! ctx b relationship-id {:metadata {:via "b"}}))
        (is (every? #(= {:via "b"} (:metadata %)) (o/get-relationships ctx a)))
        (h/ok! (o/retract-relationship! ctx b relationship-id {}))
        (is (empty? (o/get-relationships ctx a)))
        (is (empty? (o/get-relationships ctx b)))))))

(deftest relationship-identifier-is-unique-in-every-connected-ontology
  (h/with-context [ctx]
    (let [a (h/graph ctx) b (h/graph ctx)
          wanted (random-uuid)]
      (h/add! ctx a "urn:left") (h/add! ctx b "urn:right") (h/add! ctx b "urn:other")
      (h/ok! (o/register-predicate! ctx a {:predicate "app:link" :policy {:cross-ontology? true}}))
      (h/ok! (o/register-predicate! ctx b {:predicate "app:partOf" :policy {:symmetric? false}}))
      (h/ok! (o/create-relationship! ctx {:source-ontology-id b :source-uri "urn:other" :target-ontology-id b
                                          :target-uri "urn:right" :predicate "app:partOf" :relationship-id wanted}))
      (is (= :cognitect.anomalies/conflict
             (category (o/create-relationship! ctx {:source-ontology-id a :source-uri "urn:left"
                                                    :target-ontology-id b :target-uri "urn:right"
                                                    :predicate "app:link" :relationship-id wanted}))))
      (is (empty? (o/get-relationships ctx a))))))
