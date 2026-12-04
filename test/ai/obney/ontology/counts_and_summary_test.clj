(ns ai.obney.ontology.counts-and-summary-test
  "Counting concepts and relationships, a concept's degree, ordering by degree, and the graph
   summary. Derived from CountsAndSummaries."
  (:require [clojure.test :refer [deftest is]]
            [ai.obney.ontology.core.state :as state]
            [ai.obney.ontology.interface :as o]
            [ai.obney.ontology.support :as h]))

(defn- animals!
  "Seven concepts: mammals cat, dog and whale; birds sparrow and eagle; habitats forest and
   ocean. skos:related is symmetric and skos:broader has an inverse, so reads show views of both."
  [ctx]
  (let [oid (h/graph ctx)
        uri #(str "urn:fixture:" %)
        animal! (fn [name class attributes]
                  (h/ok! (o/create-concept! ctx oid (cond-> {:uri (uri name) :label name :description (str "A " name)
                                                             :scope :domain :entity-type class}
                                                      attributes (assoc :attributes attributes)))))
        link! (fn [a b predicate]
                (h/ok! (o/create-relationship! ctx {:source-ontology-id oid :target-ontology-id oid
                                                    :source-uri (uri a) :target-uri (uri b) :predicate predicate})))]
    (animal! "cat" "Mammal" {:legs 4 :diet "meat"})
    (animal! "dog" "Mammal" {:legs 4})
    (animal! "whale" "Mammal" {:diet "krill"})
    (animal! "sparrow" "Bird" {:wingspan 21})
    (animal! "eagle" "Bird" {:wingspan 200 :legs 2})
    (animal! "forest" "Habitat" nil)
    (animal! "ocean" "Habitat" nil)
    (link! "cat" "dog" "skos:related")
    (doseq [a ["cat" "dog" "sparrow" "eagle"]] (link! a "forest" "skos:broader"))
    (link! "whale" "ocean" "skos:broader")
    oid))

(defn- records-built
  "How many concept records `f` builds."
  [f]
  (let [built (atom 0)]
    (binding [state/*record-built* (fn [_] (swap! built inc))] (f))
    @built))

(deftest counting-concepts-equals-the-size-of-the-read
  (h/with-context [ctx]
    (let [oid (animals! ctx)]
      (is (= 7 (o/count-concepts ctx {:ontology-id oid})))
      (is (= (count (o/get-concepts ctx {:ontology-id oid :class "Mammal"}))
             (o/count-concepts ctx {:ontology-id oid :class "Mammal"})))
      (is (= (count (o/get-concepts ctx {:ontology-id oid :broader-uri "urn:fixture:forest"}))
             (o/count-concepts ctx {:ontology-id oid :broader-uri "urn:fixture:forest"})) "a derived filter")
      (is (= {"Mammal" 3 "Bird" 2 "Habitat" 2} (o/count-concepts ctx {:ontology-id oid :group-by :class})))
      (is (= {"Bird" 2} (o/count-concepts ctx {:ontology-id oid :class "Bird" :group-by :class})))
      (is (= {} (o/count-concepts ctx {:ontology-id oid :class "Nothing" :group-by :class})))
      (is (= 0 (o/count-concepts ctx {:ontology-id oid :class "Nothing"})))
      (is (h/anomaly? (o/count-concepts ctx {:ontology-id oid :group-by :colour})))
      (is (h/anomaly? (o/count-concepts ctx {:ontology-id oid :limit 3})) "a count has no limit"))))

(deftest counting-relationships-equals-the-size-of-the-read
  (h/with-context [ctx]
    (let [oid (animals! ctx)
          read (o/get-relationships ctx oid)]
      (is (= (count read) (o/count-relationships ctx oid)))
      (is (= (frequencies (map :predicate read)) (o/count-relationships ctx oid {:group-by :property})))
      (is (= {"skos:related" 2 "skos:broader" 5 "skos:narrower" 5}
             (o/count-relationships ctx oid {:group-by :property})) "each view a read shows counts")
      (let [selection {:concept "urn:fixture:forest" :direction :both}]
        (is (= (count (o/get-relationships ctx oid selection)) (o/count-relationships ctx oid selection)))
        (is (= (frequencies (map :predicate (o/get-relationships ctx oid selection)))
               (o/count-relationships ctx oid (assoc selection :group-by :property)))))
      (is (h/anomaly? (o/count-relationships ctx oid {:group-by :class}))))))

(deftest degree-is-the-relationships-reads-show-in-either-direction
  (h/with-context [ctx]
    (let [oid (animals! ctx)
          ranked (o/get-concepts ctx {:ontology-id oid :order :degree})]
      (doseq [c ranked]
        (is (= (count (o/get-relationships ctx oid {:concept (:uri c) :direction :both})) (:degree c))
            (:uri c)))
      (is (= 8 (:degree (first ranked))))
      (is (= "urn:fixture:forest" (:uri (first ranked))))
      (is (= (sort-by (juxt (comp - :degree) :uri) ranked) ranked) "most connected first, ties by uri")
      (is (= ["urn:fixture:forest" "urn:fixture:cat"]
             (mapv :uri (o/get-concepts ctx {:ontology-id oid :order :degree :limit 2}))))
      (is (not-any? :degree (o/get-concepts ctx {:ontology-id oid})) "records carry a degree only when ordered by it"))))

(deftest the-graph-summary-orients-a-reader
  (h/with-context [ctx]
    (let [oid (animals! ctx)
          summary (o/summarize-graph ctx oid)]
      (is (= {"Mammal" 3 "Bird" 2 "Habitat" 2} (:instance-counts summary)))
      (is (= {"skos:related" 2 "skos:broader" 5 "skos:narrower" 5} (:relationship-counts summary)))
      (is (= {"Mammal" ["diet" "legs"] "Bird" ["legs" "wingspan"] "Habitat" []}
             (update-vals (:attribute-keys summary) #(vec (sort (map name %))))))
      (is (= ["urn:fixture:forest" "urn:fixture:cat"] (mapv :uri (take 2 (:most-connected summary)))))
      (is (= {:uri "urn:fixture:forest" :label "forest" :class "Habitat" :degree 8} (first (:most-connected summary))))
      (is (= 7 (count (:most-connected (o/summarize-graph ctx oid {:top 10})))) "capped by the concepts there are")
      (is (= 3 (count (:most-connected (o/summarize-graph ctx oid {:top 3}))))))))

(deftest counting-and-summarising-build-no-concept-records
  (h/with-context [ctx]
    (let [oid (animals! ctx)]
      (is (= 7 (records-built #(o/get-concepts ctx {:ontology-id oid}))) "the seam sees a full read build every record")
      (is (= 0 (records-built #(o/count-concepts ctx {:ontology-id oid}))))
      (is (= 0 (records-built #(o/count-concepts ctx {:ontology-id oid :class "Mammal" :group-by :class}))))
      (is (= 0 (records-built #(o/count-concepts ctx {:ontology-id oid :broader-uri "urn:fixture:forest"}))))
      (is (= 0 (records-built #(o/count-relationships ctx oid {:group-by :property}))))
      (is (= 0 (records-built #(o/summarize-graph ctx oid)))))))
