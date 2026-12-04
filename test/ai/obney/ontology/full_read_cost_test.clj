(ns ai.obney.ontology.full-read-cost-test
  "A read that builds many records derives every concept's relationship views from one pass over
   the graph's relationships; a read that builds few builds each from its own relationships. Both
   return the same records. Derived from SearchCostFollowsItsAnswer."
  (:require [clojure.test :refer [deftest is]]
            [ai.obney.ontology.core.state :as state]
            [ai.obney.ontology.interface :as o]
            [ai.obney.ontology.support :as h]))

(def ^:private size 30)

(defn- ring!
  "Thirty animals, each related to the next around a ring: thirty relationships."
  [ctx]
  (let [oid (h/graph ctx)
        uri #(str "urn:fixture:animal-" (format "%02d" (mod % size)))]
    (dotimes [n size] (h/add! ctx oid (uri n)))
    (dotimes [n size]
      (h/ok! (o/create-relationship! ctx {:source-ontology-id oid :target-ontology-id oid
                                          :source-uri (uri n) :target-uri (uri (inc n)) :predicate "skos:related"})))
    oid))

(defn- views-computed [f]
  (let [n (atom 0)]
    (binding [state/*edge-views-computed* (fn [] (swap! n inc))] (f))
    @n))

(deftest a-full-read-passes-over-the-relationships-once
  (h/with-context [ctx]
    (let [oid (ring! ctx)]
      (is (<= (views-computed #(o/get-concepts ctx {:ontology-id oid})) size))
      (is (<= (views-computed #(o/get-concepts ctx {:ontology-id oid :limit 28})) size)
          "a limit near the selection size builds nearly every record"))))

(deftest a-small-page-reads-only-the-relationships-of-its-records
  (h/with-context [ctx]
    (let [oid (ring! ctx)]
      (is (< (views-computed #(o/get-concepts ctx {:ontology-id oid :limit 2})) 10)))))

(deftest both-constructions-return-the-same-records
  (h/with-context [ctx]
    (let [oid (ring! ctx)
          full (o/get-concepts ctx {:ontology-id oid})
          paged (loop [after nil acc []]
                  (let [page (o/get-concepts ctx (cond-> {:ontology-id oid :limit 1} after (assoc :after after)))]
                    (if-let [next (:next-after (meta page))] (recur next (into acc page)) (into acc page))))]
      (is (= size (count full)))
      (is (= full paged)))))
