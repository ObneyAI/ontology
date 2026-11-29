(ns ai.obney.ontology.traversal-test
  "Typed traversal over every property, with qualified identities and the implying rules:
   neighbours, spreading activation, ancestors and descendants. Derived from TypedTraversal."
  (:require [clojure.test :refer [deftest is testing]]
            [ai.obney.ontology.core.graph :as graph]
            [ai.obney.ontology.interface :as o]
            [ai.obney.ontology.support :as h]))

(defn- add! [ctx graph uri] (h/ok! (o/create-concept! ctx graph (h/concept uri))))
(defn- link! [ctx graph subject predicate object]
  (h/ok! (o/create-relationship! ctx {:source-ontology-id graph :source-uri subject :target-ontology-id graph
                                      :target-uri object :predicate predicate})))
(defn- property! [ctx graph predicate policy] (h/ok! (o/register-predicate! ctx graph {:predicate predicate :policy policy})))
(defn- hits [records] (into #{} (map (juxt :uri :predicate :direction)) records))
(defn- scored [records] (into {} (map (juxt :uri :score)) records))
(defn- near? [a b] (< (Math/abs (- (double a) (double b))) 1e-9))

(defn- workshop
  "A workshop. Parts belong to assemblies (part-of, with has-part as its inverse); a fastener is
   a kind of part link (fastened-to refines part-of); tools are compatible with each other
   (symmetric); a manual documents a part (no inverse)."
  [ctx]
  (let [graph (h/graph ctx)]
    (property! ctx graph "shop:partOf" {:inverse "shop:hasPart"})
    (property! ctx graph "shop:hasPart" {:inverse "shop:partOf"})
    (property! ctx graph "shop:fastenedTo" {:refines ["shop:partOf"]})
    (property! ctx graph "shop:compatibleWith" {:symmetric? true})
    (property! ctx graph "shop:documents" {})
    (doseq [uri ["urn:bolt" "urn:wheel" "urn:cart" "urn:wrench" "urn:spanner" "urn:manual"]] (add! ctx graph uri))
    (link! ctx graph "urn:bolt" "shop:fastenedTo" "urn:wheel")
    (link! ctx graph "urn:wheel" "shop:partOf" "urn:cart")
    (link! ctx graph "urn:wrench" "shop:compatibleWith" "urn:spanner")
    (link! ctx graph "urn:manual" "shop:documents" "urn:wheel")
    graph))

(deftest neighbours-follow-every-property-in-both-directions
  (h/with-context [ctx]
    (let [graph (workshop ctx)]
      (is (= #{["urn:bolt" "shop:fastenedTo" :incoming] ["urn:cart" "shop:partOf" :outgoing]
               ["urn:manual" "shop:documents" :incoming]}
             (hits (o/neighbours ctx graph {:concept "urn:wheel" :direction :both})))
          "custom properties; a relationship with no view from this end is followed in reverse")
      (is (= #{["urn:cart" "shop:partOf" :outgoing]} (hits (o/neighbours ctx graph {:concept "urn:wheel"})))
          "the default direction is outgoing")
      (is (= #{["urn:wheel" "shop:hasPart" :outgoing]} (hits (o/neighbours ctx graph {:concept "urn:cart"})))
          "an inverse view is the outgoing relationship from its end")
      (is (= #{["urn:wheel" "shop:hasPart" :outgoing]} (hits (o/neighbours ctx graph {:concept "urn:cart" :direction :both})))
          "each relationship is followed once from each end")
      (is (= #{["urn:wrench" "shop:compatibleWith" :outgoing]}
             (hits (o/neighbours ctx graph {:concept "urn:spanner"})))
          "a symmetric property from either end")
      (is (every? #(= graph (:ontology-id %)) (o/neighbours ctx graph {:concept "urn:wheel" :direction :both}))
          "identities are qualified"))))

(deftest neighbours-filter-by-property-with-its-refinements
  (h/with-context [ctx]
    (let [graph (workshop ctx)]
      (is (= #{["urn:wheel" "shop:fastenedTo" :outgoing]}
             (hits (o/neighbours ctx graph {:concept "urn:bolt" :properties ["shop:partOf"]})))
          "a refinement counts as the property it refines")
      (is (= #{} (hits (o/neighbours ctx graph {:concept "urn:bolt" :properties ["shop:compatibleWith"]})))))))

(deftest spreading-activation-ranks-what-it-reaches
  (h/with-context [ctx]
    (let [graph (workshop ctx)
          reached (o/expand ctx graph {:seeds ["urn:bolt"] :decay 0.5 :max-depth 3 :min-activation 0.0
                                       :weights {"shop:fastenedTo" 1.0 "shop:partOf" 0.8}})
          scores (scored reached)]
      (is (near? 1.0 (scores "urn:bolt")) "a seed starts at full activation")
      (is (near? 1.0 (scores "urn:wheel")) "depth 0 to 1: activation x weight x decay^0")
      (is (near? 0.4 (scores "urn:cart")) "depth 1 to 2: 1.0 x 0.8 x 0.5")
      (is (contains? scores "urn:manual") "custom properties are traversed, here incoming with no inverse")
      (is (= (sort-by (juxt (comp - :score) :uri) reached) reached) "ranked by activation, then identity")
      (is (= ["urn:bolt" "urn:wheel" "urn:cart"] (:path (first (filter #(= "urn:cart" (:uri %)) reached))))
          "each concept carries the path that gave its strongest activation")
      (testing "bounds"
        (is (not (contains? (scored (o/expand ctx graph {:seeds ["urn:bolt"] :max-depth 1})) "urn:cart")) "maximum depth")
        (is (not (contains? (scored (o/expand ctx graph {:seeds ["urn:bolt"] :decay 0.5 :min-activation 0.5
                                                         :weights {"shop:fastenedTo" 1.0 "shop:partOf" 0.8}}))
                            "urn:cart"))
            "minimum activation")
        (is (= #{"urn:bolt" "urn:wheel"}
               (into #{} (map :uri) (o/expand ctx graph {:seeds ["urn:bolt"] :properties ["shop:partOf"] :direction :outgoing
                                                         :max-depth 1}))))
            "a property filter, with refinements"))))

(deftest spreading-activation-ranks-a-hierarchy-as-the-earlier-expansion-did
  (h/with-context [ctx]
    (let [graph (h/graph ctx)]
      (doseq [uri ["urn:root" "urn:a" "urn:b" "urn:a1" "urn:a2" "urn:b1" "urn:x"]] (add! ctx graph uri))
      (doseq [[child parent] [["urn:a" "urn:root"] ["urn:b" "urn:root"] ["urn:a1" "urn:a"] ["urn:a2" "urn:a"] ["urn:b1" "urn:b"]]]
        (h/ok! (o/update-concept! ctx graph (:concept-id (o/get-concept-by-uri ctx graph child)) {:changes {:broader [parent]}})))
      (link! ctx graph "urn:a1" "skos:related" "urn:x")
      (let [concepts (into {} (map (juxt :uri identity)) (o/get-concepts ctx {:ontology-id graph}))
            config {:decay 0.6 :max-depth 2 :min-activation 0.01}]
        (doseq [seeds [["urn:a1"] ["urn:root"] ["urn:a" "urn:b1"]]]
          (let [earlier (graph/bfs-spreading-activation (graph/concepts->graph concepts) seeds config)
                now (o/expand ctx graph (assoc config :seeds seeds))]
            (is (= (map :uri earlier) (map :uri now)) (str "the same ranking from " seeds))
            (is (every? true? (map #(near? (:score %1) (:score %2)) earlier now)) (str "the same activations from " seeds))
            (is (= (map :depth earlier) (map :depth now)))))))))

(deftest ancestors-and-descendants-follow-the-hierarchy
  (h/with-context [ctx]
    (let [graph (h/graph ctx)]
      (property! ctx graph "shop:variantOf" {:hierarchical? true})
      (doseq [uri ["urn:vehicle" "urn:cart" "urn:handcart" "urn:barrow" "urn:barrow-2"]] (add! ctx graph uri))
      (h/ok! (o/update-concept! ctx graph (:concept-id (o/get-concept-by-uri ctx graph "urn:cart")) {:changes {:broader ["urn:vehicle"]}}))
      (h/ok! (o/update-concept! ctx graph (:concept-id (o/get-concept-by-uri ctx graph "urn:handcart")) {:changes {:broader ["urn:cart"]}}))
      (link! ctx graph "urn:barrow" "rdfs:subClassOf" "urn:handcart")
      (link! ctx graph "urn:barrow-2" "shop:variantOf" "urn:barrow")
      (is (= [["urn:handcart" 1] ["urn:cart" 2] ["urn:vehicle" 3]]
             (mapv (juxt :uri :depth) (o/ancestors ctx graph {:concept "urn:barrow"})))
          "every hierarchical property, nearest first")
      (is (= [["urn:barrow" 1] ["urn:handcart" 2] ["urn:cart" 3] ["urn:vehicle" 4]]
             (mapv (juxt :uri :depth) (o/ancestors ctx graph {:concept "urn:barrow-2"})))
          "a custom hierarchical property")
      (is (= #{"urn:cart" "urn:handcart" "urn:barrow" "urn:barrow-2"}
             (into #{} (map :uri) (o/descendants ctx graph {:concept "urn:vehicle"}))))
      (is (= [["urn:cart" 1]] (mapv (juxt :uri :depth) (o/ancestors ctx graph {:concept "urn:handcart" :properties ["skos:broader"] :max-depth 1})))
          "a property filter and a depth bound"))))

(deftest traversal-crosses-permitted-links-with-qualified-identities
  (h/with-context [ctx]
    (let [here (h/graph ctx)
          there (h/graph ctx)]
      (property! ctx here "shop:suppliedBy" {:cross-ontology? true})
      (add! ctx here "urn:wheel")
      (add! ctx there "urn:supplier")
      (h/ok! (o/create-relationship! ctx {:source-ontology-id here :source-uri "urn:wheel" :target-ontology-id there
                                          :target-uri "urn:supplier" :predicate "shop:suppliedBy"}))
      (is (= [{:ontology-id there :uri "urn:supplier"}]
             (mapv #(select-keys % [:ontology-id :uri]) (o/neighbours ctx here {:concept "urn:wheel"}))))
      (is (contains? (into #{} (map (juxt :ontology-id :uri)) (o/expand ctx here {:seeds ["urn:wheel"]}))
                     [there "urn:supplier"])))))

(deftest traversal-terminates-on-cycles-and-never-changes-the-graph
  (h/with-context [ctx]
    (let [graph (workshop ctx)
          revision (o/get-revision ctx graph)]
      (link! ctx graph "urn:cart" "shop:compatibleWith" "urn:bolt")
      (is (seq (o/expand ctx graph {:seeds ["urn:bolt"] :max-depth 10 :min-activation 0.0})))
      (is (= #{"urn:wheel" "urn:cart"}
             (into #{} (map :uri) (o/ancestors ctx graph {:concept "urn:bolt" :properties ["shop:partOf" "shop:compatibleWith"]})))
          "an explicit property walk through a cycle back to the start ends, never naming the start")
      (is (= (inc revision) (o/get-revision ctx graph)) "only the one write advanced the revision"))))
