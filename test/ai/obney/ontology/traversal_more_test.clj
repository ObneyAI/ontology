(ns ai.obney.ontology.traversal-more-test
  "Further behaviour of typed traversal: truncation, weights, the strict minimum, refinements of
   hierarchical properties, invalid requests and bounded work. Derived from TypedTraversal."
  (:require [clojure.test :refer [deftest is testing]]
            [ai.obney.ontology.core.state :as state]
            [ai.obney.ontology.interface :as o]
            [ai.obney.ontology.support :as h]))

(defn- add! [ctx graph uri] (h/ok! (o/create-concept! ctx graph (h/concept uri))))
(defn- link! [ctx graph subject predicate object]
  (h/ok! (o/create-relationship! ctx {:source-ontology-id graph :source-uri subject :target-ontology-id graph
                                      :target-uri object :predicate predicate})))
(defn- property! [ctx graph predicate policy] (h/ok! (o/register-predicate! ctx graph {:predicate predicate :policy policy})))
(defn- scored [records] (into {} (map (juxt :uri :score)) records))
(defn- near? [a b] (< (Math/abs (- (double a) (double b))) 1e-9))

(defn- star
  "A hub linked to five spokes by one property."
  [ctx]
  (let [graph (h/graph ctx)]
    (property! ctx graph "lab:feeds" {})
    (doseq [uri ["urn:hub" "urn:s1" "urn:s2" "urn:s3" "urn:s4" "urn:s5"]] (add! ctx graph uri))
    (doseq [n (range 1 6)] (link! ctx graph "urn:hub" "lab:feeds" (str "urn:s" n)))
    graph))

(deftest results-are-truncated-after-ranking
  (h/with-context [ctx]
    (let [graph (star ctx)
          all (o/expand ctx graph {:seeds ["urn:hub"]})
          few (o/expand ctx graph {:seeds ["urn:hub"] :max-results 3})]
      (is (= 6 (count all)))
      (is (= (take 3 all) few) "the best three, in rank order")
      (is (= "urn:hub" (:uri (first few))) "the seed ranks first")
      (is (= 1 (count (o/expand ctx graph {:seeds ["urn:hub"] :max-results 1})))))))

(deftest weights-override-the-defaults-per-predicate
  (h/with-context [ctx]
    (let [graph (h/graph ctx)]
      (doseq [uri ["urn:a" "urn:b" "urn:c"]] (add! ctx graph uri))
      (link! ctx graph "urn:a" "skos:related" "urn:b")
      (h/ok! (o/update-concept! ctx graph (:concept-id (o/get-concept-by-uri ctx graph "urn:c")) {:changes {:broader ["urn:a"]}}))
      (let [defaults (scored (o/expand ctx graph {:seeds ["urn:a"]}))
            tuned (scored (o/expand ctx graph {:seeds ["urn:a"] :weights {"skos:related" 0.2 "skos:narrower" 1.0}}))]
        (is (near? 0.7 (defaults "urn:b")) "related defaults to 0.7")
        (is (near? 0.85 (defaults "urn:c")) "narrower defaults to 0.85")
        (is (near? 0.2 (tuned "urn:b")) "a weight overrides the default")
        (is (near? 1.0 (tuned "urn:c")))))))

(deftest an-unlisted-predicate-weighs-one-and-the-minimum-is-strict
  (h/with-context [ctx]
    (let [graph (star ctx)]
      (is (near? 1.0 ((scored (o/expand ctx graph {:seeds ["urn:hub"]})) "urn:s1")) "an unlisted property weighs 1.0")
      (let [weights {"lab:feeds" 0.5}]
        (is (contains? (scored (o/expand ctx graph {:seeds ["urn:hub"] :weights weights :min-activation 0.49})) "urn:s1"))
        (is (not (contains? (scored (o/expand ctx graph {:seeds ["urn:hub"] :weights weights :min-activation 0.5})) "urn:s1"))
            "an activation equal to the minimum is not reached")))))

(deftest activation-decays-with-depth
  (h/with-context [ctx]
    (let [graph (h/graph ctx)]
      (property! ctx graph "lab:next" {})
      (doseq [uri ["urn:n0" "urn:n1" "urn:n2" "urn:n3"]] (add! ctx graph uri))
      (link! ctx graph "urn:n0" "lab:next" "urn:n1")
      (link! ctx graph "urn:n1" "lab:next" "urn:n2")
      (link! ctx graph "urn:n2" "lab:next" "urn:n3")
      (let [scores (scored (o/expand ctx graph {:seeds ["urn:n0"] :decay 0.5 :max-depth 3 :direction :outgoing}))]
        (is (near? 1.0 (scores "urn:n1")))
        (is (near? 0.5 (scores "urn:n2")) "weight 1 x decay^1")
        (is (near? 0.125 (scores "urn:n3")) "0.5 x weight 1 x decay^2")))))

(deftest a-seed-keeps-its-full-activation-and-the-strongest-route-wins
  (h/with-context [ctx]
    (let [graph (h/graph ctx)]
      (property! ctx graph "lab:next" {})
      (doseq [uri ["urn:s" "urn:m" "urn:t"]] (add! ctx graph uri))
      (link! ctx graph "urn:s" "lab:next" "urn:t")
      (link! ctx graph "urn:s" "lab:next" "urn:m")
      (link! ctx graph "urn:m" "lab:next" "urn:t")
      (let [reached (o/expand ctx graph {:seeds ["urn:s"] :direction :outgoing})
            t (first (filter #(= "urn:t" (:uri %)) reached))]
        (is (near? 1.0 (:score t)) "the direct route beats the longer one")
        (is (= ["urn:s" "urn:t"] (:path t)))
        (is (= 1 (:depth t)))
        (is (= "lab:next" (:predicate t)))
        (is (nil? (:predicate (first (filter #(= "urn:s" (:uri %)) reached)))) "a seed has no last step")))))

(deftest a-hierarchical-property-includes-its-refinements-by-default
  (h/with-context [ctx]
    (let [graph (h/graph ctx)]
      (property! ctx graph "lab:kindOf" {:hierarchical? true})
      (property! ctx graph "lab:specialises" {:refines ["lab:kindOf"]})
      (doseq [uri ["urn:animal" "urn:dog" "urn:puppy"]] (add! ctx graph uri))
      (link! ctx graph "urn:dog" "lab:specialises" "urn:animal")
      (link! ctx graph "urn:puppy" "lab:kindOf" "urn:dog")
      (is (= [["urn:dog" 1] ["urn:animal" 2]] (mapv (juxt :uri :depth) (o/ancestors ctx graph {:concept "urn:puppy"}))))
      (is (= [["urn:dog" 1] ["urn:puppy" 2]] (mapv (juxt :uri :depth) (o/descendants ctx graph {:concept "urn:animal"}))))
      (is (= [] (o/ancestors ctx graph {:concept "urn:puppy" :max-depth 0})) "a zero bound walks nowhere")
      (is (= [] (o/ancestors ctx graph {:concept "urn:animal"})) "a root has no ancestors"))))

(deftest a-cycle-never-names-the-start-and-gives-each-concept-its-smallest-depth
  (h/with-context [ctx]
    (let [graph (h/graph ctx)]
      (property! ctx graph "lab:kindOf" {})
      (doseq [uri ["urn:a" "urn:b" "urn:c"]] (add! ctx graph uri))
      (link! ctx graph "urn:a" "lab:kindOf" "urn:b")
      (link! ctx graph "urn:b" "lab:kindOf" "urn:c")
      (link! ctx graph "urn:c" "lab:kindOf" "urn:a")
      (link! ctx graph "urn:a" "lab:kindOf" "urn:c")
      (is (= [["urn:b" 1] ["urn:c" 1]] (mapv (juxt :uri :depth) (o/ancestors ctx graph {:concept "urn:a" :properties ["lab:kindOf"]})))
          "c is one step away directly and two through b: its smallest depth, and never a itself"))))

(deftest invalid-traversal-requests-are-rejected
  (h/with-context [ctx]
    (let [graph (star ctx)
          incorrect? #(= :cognitect.anomalies/incorrect (:cognitect.anomalies/category %))]
      (testing "neighbours"
        (is (incorrect? (o/neighbours ctx graph {})) "no concept")
        (is (incorrect? (o/neighbours ctx graph {:concept "urn:hub" :bogus 1})) "an unknown key")
        (is (incorrect? (o/neighbours ctx graph {:concept ""})) "a blank concept")
        (is (incorrect? (o/neighbours ctx graph {:concept "urn:nowhere"})) "a concept the graph does not hold, as documented")
        (is (incorrect? (o/neighbours ctx graph {:concept "urn:hub" :direction :sideways})))
        (is (incorrect? (o/neighbours ctx graph {:concept "urn:hub" :properties "lab:feeds"})) "properties are a collection")
        (is (incorrect? (o/neighbours ctx graph nil)) "a request is a map"))
      (testing "expand"
        (is (incorrect? (o/expand ctx graph {})) "no seeds")
        (is (incorrect? (o/expand ctx graph {:seeds []})) "empty seeds")
        (is (incorrect? (o/expand ctx graph {:seeds ["urn:hub"] :max-depth -1})) "a negative depth")
        (is (incorrect? (o/expand ctx graph {:seeds ["urn:hub"] :max-depth 1.5})) "a fractional depth")
        (is (incorrect? (o/expand ctx graph {:seeds ["urn:hub"] :max-results 0})))
        (is (incorrect? (o/expand ctx graph {:seeds ["urn:hub"] :decay -0.1})))
        (is (incorrect? (o/expand ctx graph {:seeds ["urn:hub"] :min-activation ##NaN})))
        (is (incorrect? (o/expand ctx graph {:seeds ["urn:hub"] :weights {"lab:feeds" -1}})))
        (is (incorrect? (o/expand ctx graph {:seeds ["urn:hub"] :concept "urn:hub"})) "a key of another traversal"))
      (testing "ancestors and descendants"
        (doseq [f [o/ancestors o/descendants]]
          (is (incorrect? (f ctx graph {})))
          (is (incorrect? (f ctx graph {:concept "urn:hub" :max-depth -1})))
          (is (incorrect? (f ctx graph {:concept "urn:hub" :direction :both})) "no direction: the walk fixes it")))
      (testing "a missing graph"
        (is (= :cognitect.anomalies/not-found
               (:cognitect.anomalies/category (o/neighbours ctx (random-uuid) {:concept "urn:hub"}))))))))

(deftest a-traversal-reads-the-concepts-edges-and-not-every-edge
  (h/with-context [ctx]
    (let [graph (h/graph ctx)]
      (property! ctx graph "lab:next" {})
      (doseq [n (range 60)] (add! ctx graph (str "urn:c" n)))
      (doseq [n (range 59)] (link! ctx graph (str "urn:c" n) "lab:next" (str "urn:c" (inc n))))
      (doseq [n (range 60)] (add! ctx graph (str "urn:lone" n)))
      (doseq [n (range 59)] (link! ctx graph (str "urn:lone" n) "lab:next" (str "urn:lone" (inc n))))
      (let [views (atom 0) real state/edge-views]
        (with-redefs [state/edge-views (fn [s e] (swap! views inc) (real s e))]
          (o/neighbours ctx graph {:concept "urn:c30" :direction :both}))
        (is (<= @views 2) "a concept's own two edges, and no others")
        (reset! views 0)
        (with-redefs [state/edge-views (fn [s e] (swap! views inc) (real s e))]
          (o/expand ctx graph {:seeds ["urn:c30"] :max-depth 2 :min-activation 0.0})
          (is (<= @views 12) "the edges of the concepts within two steps, never the lone chain"))
        (reset! views 0)
        (with-redefs [state/edge-views (fn [s e] (swap! views inc) (real s e))]
          (o/ancestors ctx graph {:concept "urn:c30" :properties ["lab:next"] :max-depth 2}))
        (is (<= @views 12))))))
