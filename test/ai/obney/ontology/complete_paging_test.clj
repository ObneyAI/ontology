(ns ai.obney.ontology.complete-paging-test
  "A collection read in pages returns every record of the full read exactly once, in the read's
   order, whatever the page size, and every page reads the revision the first page read.
   Derived from CompletePaging."
  (:require [clojure.test :refer [deftest is]]
            [clojure.string :as str]
            [ai.obney.ontology.interface :as o]
            [ai.obney.ontology.support :as h]))

(defn- occupations!
  "An occupations ontology of 23 concepts, each related to the next, with a few broader links."
  [ctx]
  (let [oid (h/graph ctx)
        uri #(format "urn:fixture:occupation-%02d" %)
        link! (fn [a b predicate]
                (h/ok! (o/create-relationship! ctx {:source-ontology-id oid :target-ontology-id oid
                                                    :source-uri (uri a) :target-uri (uri b) :predicate predicate})))]
    (doseq [n (range 23)] (h/add! ctx oid (uri n)))
    (doseq [n (range 22)] (link! n (inc n) "skos:related"))
    (doseq [n (range 3 9)] (link! n 0 "skos:broader"))
    oid))

(defn- pages
  "Read every page of a collection in turn with `read`, a function of the options to add (an :after
   after the first page), until a page names no further cursor. Returns the vector of pages."
  [read limit]
  (loop [after nil acc []]
    (let [page (read (cond-> {:limit limit} after (assoc :after after)))
          acc (conj acc page)]
      (if-let [next (:next-after (meta page))]
        (recur next acc)
        acc))))

(deftest concept-pages-concatenate-to-the-full-read
  (h/with-context [ctx]
    (let [oid (occupations! ctx)
          full (o/get-concepts ctx {:ontology-id oid})]
      (is (= 23 (count full)))
      (doseq [size [1 7 100]]
        (let [ps (pages #(o/get-concepts ctx (assoc % :ontology-id oid)) size)]
          (is (= full (into [] cat ps)) (str "page size " size))
          (is (every? #(<= (count %) size) ps))
          (is (= (count ps) (long (Math/ceil (/ 23.0 size)))) (str "no empty trailing page at size " size)))))))

(deftest concept-pages-keep-the-order-asked
  (h/with-context [ctx]
    (let [oid (occupations! ctx)]
      (doseq [order [:oldest :newest]]
        (is (= (o/get-concepts ctx {:ontology-id oid :order order})
               (into [] cat (pages #(o/get-concepts ctx (assoc % :ontology-id oid :order order)) 5)))
            (str order))))))

(deftest relationship-pages-concatenate-to-the-full-read
  (h/with-context [ctx]
    (let [oid (occupations! ctx)
          full (o/get-relationships ctx oid)]
      (is (< 22 (count full)))
      (is (= (take 4 full) (o/get-relationships ctx oid {:limit 4})) "a limit alone reads the first records")
      (doseq [size [1 7 100]]
        (let [ps (pages #(o/get-relationships ctx oid %) size)]
          (is (= full (into [] cat ps)) (str "page size " size))))
      (is (= (o/get-relationships ctx oid {:property "skos:related"})
             (into [] cat (pages #(o/get-relationships ctx oid (assoc % :property "skos:related")) 5)))
          "a selected read pages too"))))

(deftest a-write-between-pages-changes-neither-later-pages-nor-their-order
  (h/with-context [ctx]
    (let [oid (occupations! ctx)
          full-concepts (o/get-concepts ctx {:ontology-id oid})
          full-relationships (o/get-relationships ctx oid)
          first-concepts (o/get-concepts ctx {:ontology-id oid :limit 5})
          first-relationships (o/get-relationships ctx oid {:limit 5})]
      (h/add! ctx oid "urn:fixture:occupation-00a")
      (h/add! ctx oid "urn:fixture:occupation-99")
      (h/ok! (o/delete-concept! ctx oid (:concept-id (first (filter #(= "urn:fixture:occupation-10" (:uri %)) full-concepts))) {}))
      (h/ok! (o/create-relationship! ctx {:source-ontology-id oid :target-ontology-id oid
                                          :source-uri "urn:fixture:occupation-01" :target-uri "urn:fixture:occupation-05"
                                          :predicate "skos:related"}))
      (is (not= full-concepts (o/get-concepts ctx {:ontology-id oid})) "the writes changed the graph")
      (let [rest-of (fn [read first-page]
                      (loop [after (:next-after (meta first-page)) acc []]
                        (if after
                          (let [page (read {:limit 5 :after after})]
                            (recur (:next-after (meta page)) (into acc page)))
                          acc)))]
        (is (= full-concepts (into first-concepts (rest-of #(o/get-concepts ctx (assoc % :ontology-id oid)) first-concepts))))
        (is (= full-relationships
               (into first-relationships (rest-of #(o/get-relationships ctx oid %) first-relationships))))))))

(deftest a-cursor-is-checked
  (h/with-context [ctx]
    (let [oid (occupations! ctx)
          other (h/graph ctx)
          cursor (:next-after (meta (o/get-concepts ctx {:ontology-id oid :limit 2})))]
      (is (string? cursor))
      (is (h/anomaly? (o/get-concepts ctx {:ontology-id oid :limit 2 :after "not-a-cursor"})))
      (is (h/anomaly? (o/get-concepts ctx {:ontology-id oid :limit 2 :after ""})))
      (is (h/anomaly? (o/get-relationships ctx oid {:limit 2 :after cursor}))
          "a concept cursor is not a relationship cursor")
      (is (str/includes? (str (:cognitect.anomalies/message
                               (o/get-concepts ctx {:ontology-id other :limit 2 :after cursor})))
                         "cursor")
          "a cursor belongs to the ontology it was read from")
      (is (h/anomaly? (o/get-concepts ctx {:ontology-ids [oid other] :limit 2 :after cursor}))
          "paging reads one ontology"))))
