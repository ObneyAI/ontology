(ns ai.obney.ontology.grain-test
  (:require [ai.obney.grain.event-store-v3.interface :as es]
            [ai.obney.ontology.grain :as grain]
            [ai.obney.ontology.interface :as graph]
            [ai.obney.ontology.support :as h]
            [clojure.test :refer [deftest is]]))

(defn- commit! [ctx plan]
  (es/append (:event-store ctx) {:tenant-id (:tenant-id ctx)
                                 :events (:command-result/events plan)
                                 :cas (:command-result/cas plan)}))

(deftest prepare-vocabulary-validates-and-commits-with-host
  (h/with-context [ctx]
    (let [definition {:name "Task families" :request-id (random-uuid)}
          request {:ontology definition
                   :concepts [(h/concept "parent") (assoc (h/concept "child") :attributes {:rank 1})]
                   :relationships [{:source-uri "child" :predicate "skos:broader" :target-uri "parent"}]}
          prepare #(grain/prepare-vocabulary ctx request)
          stale (prepare)
          graph-id (:ontology-id (h/ok! (graph/create-ontology! ctx definition)))]
      (is (empty? (graph/get-concepts ctx)))
      (is (= :cognitect.anomalies/conflict (:cognitect.anomalies/category (commit! ctx stale))))
      (let [plan (prepare)]
        (is (= graph-id (get-in plan [:command-result/data :ontology-id])))
        (is (= 3 (count (:command-result/events plan))))
        (is (empty? (graph/get-concepts ctx)))
        (h/ok! (graph/create-ontology! ctx {:name "Independent graph"}))
        (h/ok! (commit! ctx plan))
        (is (= #{"child"} (:narrower (graph/get-concept-by-uri ctx graph-id "parent"))))
        (let [host-ctx (assoc ctx :command {:command/name :host/inspect})]
          (is (= 2 (count (graph/get-concepts host-ctx {:ontology-id graph-id}))))
          (is (= graph-id (:ontology-id (graph/export-snapshot host-ctx graph-id)))))
        (is (= {:rank 1} (:attributes (graph/get-concept-by-uri ctx graph-id "child"))))
        (is (empty? (:command-result/events (prepare))))
        (is (= [] (:command-result/events (grain/prepare-vocabulary ctx
                            (assoc request :relationships [{:source-uri "parent" :predicate "skos:narrower"
                                                            :target-uri "child"}]))))))
      (let [failed (grain/prepare-vocabulary ctx
                     (update request :relationships conj {:source-uri "parent" :predicate "skos:broader" :target-uri "child"}))]
        (is (h/anomaly? failed))
        (is (= 2 (graph/get-revision ctx graph-id))))
      (is (h/anomaly? (grain/prepare-vocabulary ctx (assoc-in request [:ontology :name] "Another payload"))))
      (is (h/anomaly? (grain/prepare-vocabulary (dissoc ctx :tenant-id) request))))))

(deftest retrying-a-creation-does-not-append-a-transaction-marker
  (h/with-context [ctx]
    (let [oid (h/graph ctx)
          request (assoc (h/concept "urn:retried") :concept-id (random-uuid) :request-id (random-uuid))
          create! #(graph/create-concept! ctx oid %)
          head #(es/head (:event-store ctx) (:tenant-id ctx))
          created (h/ok! (create! request))
          before (head)]
      (is (uuid? before))
      (is (= created (create! request)))
      (is (= before (head)))
      (is (= created (create! (assoc request :request-id (random-uuid)))))
      (is (= before (head)))
      (is (= 2 (:revision created) (graph/get-revision ctx oid)))
      (is (= (:concept-id created) (:concept-id (graph/get-concept-by-uri ctx oid "urn:retried"))))
      (let [batch (grain/prepare ctx [[:create-concept (assoc request :ontology-id oid)]])]
        (is (= [] (:command-result/events batch)))
        (is (fn? (get-in batch [:command-result/cas :predicate-fn])))))))
