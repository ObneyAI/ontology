(ns ai.obney.ontology.paths-and-subgraph-test
  "Bounded paths between two concepts and the subgraph around seed concepts, over every
   property, following the same views and implying rules as the other traversals. Derived from
   TypedTraversal."
  (:require [clojure.test :refer [deftest is testing]]
            [ai.obney.ontology.interface :as o]
            [ai.obney.ontology.support :as h]))

(defn- public-fn
  "A public interface function, resolved when called so this namespace loads before it exists."
  [sym]
  (or (ns-resolve 'ai.obney.ontology.interface sym)
      (throw (ex-info (str "ai.obney.ontology.interface/" sym " does not exist") {}))))
(defn- paths [ctx graph request] ((public-fn 'paths) ctx graph request))
(defn- subgraph [ctx graph request] ((public-fn 'subgraph) ctx graph request))
(defn- add! [ctx graph uri] (h/ok! (o/create-concept! ctx graph (h/concept uri))))
(defn- link! [ctx graph subject predicate object]
  (h/ok! (o/create-relationship! ctx {:source-ontology-id graph :source-uri subject :target-ontology-id graph
                                      :target-uri object :predicate predicate})))
(defn- property! [ctx graph predicate policy] (h/ok! (o/register-predicate! ctx graph {:predicate predicate :policy policy})))
(defn- category [result] (:cognitect.anomalies/category result))
(defn- route [path] (mapv :uri (:steps path)))
(defn- routes [paths] (mapv route paths))
(defn- triples [relationships] (into #{} (map (juxt :source-uri :predicate :target-uri)) relationships))
(defn- uris [concepts] (mapv :uri concepts))

(defn- workshop
  "A workshop. Parts belong to assemblies (part-of, with has-part as its inverse); a fastener is
   a kind of part link (fastened-to refines part-of, and has no inverse of its own); tools are
   compatible with each other (symmetric); a manual documents a part. The bolt reaches the cart
   two ways: through the wheel, and through a bracket that is part of the wheel."
  [ctx]
  (let [graph (h/graph ctx)]
    (property! ctx graph "shop:partOf" {:inverse "shop:hasPart"})
    (property! ctx graph "shop:hasPart" {:inverse "shop:partOf"})
    (property! ctx graph "shop:fastenedTo" {:refines ["shop:partOf"]})
    (property! ctx graph "shop:compatibleWith" {:symmetric? true})
    (property! ctx graph "shop:documents" {})
    (doseq [uri ["urn:bolt" "urn:wheel" "urn:cart" "urn:bracket" "urn:wrench" "urn:spanner" "urn:manual"]]
      (add! ctx graph uri))
    (link! ctx graph "urn:bolt" "shop:fastenedTo" "urn:wheel")
    (link! ctx graph "urn:wheel" "shop:partOf" "urn:cart")
    (link! ctx graph "urn:bolt" "shop:fastenedTo" "urn:bracket")
    (link! ctx graph "urn:bracket" "shop:partOf" "urn:wheel")
    (link! ctx graph "urn:wrench" "shop:compatibleWith" "urn:spanner")
    (link! ctx graph "urn:manual" "shop:documents" "urn:wheel")
    graph))

(deftest paths-list-the-simple-routes-shortest-first
  (h/with-context [ctx]
    (let [graph (workshop ctx)
          found (paths ctx graph {:from "urn:bolt" :to "urn:cart"})]
      (is (= [["urn:wheel" "urn:cart"] ["urn:bracket" "urn:wheel" "urn:cart"]] (routes found)))
      (is (= [2 3] (mapv :length found)))
      (is (= [{:ontology-id graph :uri "urn:wheel" :predicate "shop:fastenedTo" :direction :outgoing}
              {:ontology-id graph :uri "urn:cart" :predicate "shop:partOf" :direction :outgoing}]
             (mapv #(dissoc % :relationship-id) (:steps (first found))))
          "each step names the concept it reaches, by which property and in which direction")
      (is (every? uuid? (map :relationship-id (mapcat :steps found))) "each step names the relationship it follows")
      (is (= [["urn:wheel" "urn:cart"]] (routes (paths ctx graph {:from "urn:bolt" :to "urn:cart" :max-depth 2})))
          "the maximum length bounds the routes")
      (is (= [["urn:wheel" "urn:cart"]] (routes (paths ctx graph {:from "urn:bolt" :to "urn:cart" :max-paths 1})))
          "the maximum count keeps the shortest")
      (is (= [] (paths ctx graph {:from "urn:bolt" :to "urn:spanner"})) "no route within the bound is no path"))))

(deftest paths-follow-views-and-direction-as-neighbours-do
  (h/with-context [ctx]
    (let [graph (workshop ctx)]
      (is (= [] (paths ctx graph {:from "urn:cart" :to "urn:bolt"}))
          "outgoing from the cart reaches the wheel and the bracket by has-part, but fastened-to has no inverse view")
      (is (= [["urn:wheel" "urn:bolt"] ["urn:wheel" "urn:bracket" "urn:bolt"]]
             (routes (paths ctx graph {:from "urn:cart" :to "urn:bolt" :direction :both}))))
      (is (= [[:outgoing :incoming] [:outgoing :outgoing :incoming]]
             (mapv #(mapv :direction (:steps %)) (paths ctx graph {:from "urn:cart" :to "urn:bolt" :direction :both})))
          "a relationship with no view from this end is followed in reverse, as stored")
      (is (= [["urn:spanner"]] (routes (paths ctx graph {:from "urn:wrench" :to "urn:spanner"})))
          "a symmetric property from either end")
      (is (= [["urn:wheel" "urn:cart"] ["urn:bracket" "urn:wheel" "urn:cart"]]
             (routes (paths ctx graph {:from "urn:bolt" :to "urn:cart" :properties ["shop:partOf"]})))
          "a property filter includes the properties that refine it")
      (is (= [] (paths ctx graph {:from "urn:bolt" :to "urn:cart" :properties ["shop:documents"]}))))))

(deftest a-path-never-visits-a-concept-twice
  (h/with-context [ctx]
    (let [graph (workshop ctx)
          revision (o/get-revision ctx graph)]
      (link! ctx graph "urn:cart" "shop:compatibleWith" "urn:bolt")
      (let [found (paths ctx graph {:from "urn:bolt" :to "urn:cart" :max-depth 8 :max-paths 50 :direction :both})]
        (is (seq found))
        (is (every? #(apply distinct? "urn:bolt" (route %)) found) "no route revisits a concept or the start")
        (is (= (sort-by (juxt :length route) found) found) "shortest first"))
      (is (= (inc revision) (o/get-revision ctx graph)) "only the one write advanced the revision"))))

(deftest paths-reject-what-they-cannot-answer
  (h/with-context [ctx]
    (let [graph (workshop ctx)]
      (is (= :cognitect.anomalies/incorrect (category (paths ctx graph {:from "urn:bolt" :to "urn:bolt"}))) "a route needs two concepts")
      (is (= :cognitect.anomalies/incorrect (category (paths ctx graph {:from "urn:bolt" :to "urn:nowhere"}))))
      (is (= :cognitect.anomalies/incorrect (category (paths ctx graph {:from "urn:bolt" :to "urn:cart" :max-depth 0}))))
      (is (= :cognitect.anomalies/incorrect (category (paths ctx graph {:from "urn:bolt" :to "urn:cart" :max-paths 0}))))
      (let [unknown (paths ctx graph {:from "urn:bolt" :to "urn:cart" :via "urn:wheel"})]
        (is (= :cognitect.anomalies/incorrect (category unknown)))
        (is (re-find #"via" (pr-str unknown)) "an unknown key is rejected by name"))
      (is (= :cognitect.anomalies/not-found (category (paths ctx (random-uuid) {:from "urn:bolt" :to "urn:cart"})))))))

(deftest a-subgraph-holds-the-concepts-near-its-seeds-and-the-relationships-among-them
  (h/with-context [ctx]
    (let [graph (workshop ctx)
          {:keys [concepts relationships truncated?]} (subgraph ctx graph {:seeds ["urn:wheel"]})]
      (is (= ["urn:wheel" "urn:bolt" "urn:bracket" "urn:cart" "urn:manual"] (uris concepts))
          "one step in both directions by default, nearest first, then by identity")
      (is (= [0 1 1 1 1] (mapv :depth concepts)))
      (is (every? #(= graph (:ontology-id %)) concepts) "identities are qualified")
      (is (= #{["urn:bolt" "shop:fastenedTo" "urn:wheel"] ["urn:wheel" "shop:partOf" "urn:cart"]
               ["urn:bolt" "shop:fastenedTo" "urn:bracket"] ["urn:bracket" "shop:partOf" "urn:wheel"]
               ["urn:manual" "shop:documents" "urn:wheel"]}
             (triples relationships))
          "every stored relationship among them, including the bolt and the bracket's, which no step followed")
      (is (= 5 (count relationships)) "each once, as stored: an inverse view is not a second relationship")
      (is (every? (comp uuid? :relationship-id) relationships))
      (is (false? truncated?)))))

(deftest a-subgraph-follows-the-bounds-properties-and-direction-it-is-given
  (h/with-context [ctx]
    (let [graph (workshop ctx)]
      (is (= {:concepts [{:ontology-id graph :uri "urn:wheel" :depth 0}] :relationships [] :truncated? false}
             (subgraph ctx graph {:seeds ["urn:wheel"] :max-depth 0})))
      (let [{:keys [concepts relationships]} (subgraph ctx graph {:seeds ["urn:wheel"] :properties ["shop:partOf"]})]
        (is (= ["urn:wheel" "urn:bolt" "urn:cart"] (uris concepts))
            "fastened-to counts as part-of; the bracket's relationship is followed from the wheel by its has-part view, which the filter leaves out, as neighbours does")
        (is (= #{["urn:bolt" "shop:fastenedTo" "urn:wheel"] ["urn:wheel" "shop:partOf" "urn:cart"]} (triples relationships))
            "the manual's relationship is of a property not followed"))
      (let [{:keys [concepts relationships]} (subgraph ctx graph {:seeds ["urn:wheel"] :direction :outgoing})]
        (is (= ["urn:wheel" "urn:bracket" "urn:cart"] (uris concepts))
            "outgoing views from the wheel: part-of the cart, and has-part, the bracket's inverse view")
        (is (= #{["urn:wheel" "shop:partOf" "urn:cart"] ["urn:bracket" "shop:partOf" "urn:wheel"]} (triples relationships))))
      (let [{:keys [concepts relationships]} (subgraph ctx graph {:seeds ["urn:wheel"] :properties ["shop:hasPart"] :direction :outgoing})]
        (is (= ["urn:wheel" "urn:bracket"] (uris concepts)) "the bracket's has-part view is followed")
        (is (= #{["urn:bracket" "shop:partOf" "urn:wheel"]} (triples relationships))
            "a relationship a followed property shows is kept, as stored"))
      (is (= ["urn:bolt" "urn:bracket" "urn:wheel" "urn:cart" "urn:manual"]
             (uris (:concepts (subgraph ctx graph {:seeds ["urn:bolt"] :max-depth 2 :properties ["shop:partOf" "shop:documents"]}))))
          "two steps reach the cart and the manual, each at its smallest depth"))))

(deftest a-subgraph-cut-by-its-bound-says-so
  (h/with-context [ctx]
    (let [graph (workshop ctx)
          {:keys [concepts relationships truncated?]} (subgraph ctx graph {:seeds ["urn:wheel"] :max-concepts 3})]
      (is (true? truncated?))
      (is (= ["urn:wheel" "urn:bolt" "urn:bracket"] (uris concepts)) "the nearest are kept, then by identity")
      (is (= #{["urn:bolt" "shop:fastenedTo" "urn:wheel"] ["urn:bolt" "shop:fastenedTo" "urn:bracket"]
               ["urn:bracket" "shop:partOf" "urn:wheel"]}
             (triples relationships))
          "only relationships among the kept concepts"))))

(deftest a-subgraph-reaches-across-permitted-links-and-changes-nothing
  (h/with-context [ctx]
    (let [here (h/graph ctx)
          there (h/graph ctx)]
      (property! ctx here "shop:suppliedBy" {:cross-ontology? true})
      (add! ctx here "urn:wheel")
      (add! ctx there "urn:supplier")
      (h/ok! (o/create-relationship! ctx {:source-ontology-id here :source-uri "urn:wheel" :target-ontology-id there
                                          :target-uri "urn:supplier" :predicate "shop:suppliedBy"}))
      (let [revision (o/get-revision ctx here)
            {:keys [concepts relationships]} (subgraph ctx here {:seeds ["urn:wheel"]})]
        (is (= [[here "urn:wheel"] [there "urn:supplier"]] (mapv (juxt :ontology-id :uri) concepts)))
        (is (= [[here "urn:wheel" there "urn:supplier"]]
               (mapv (juxt :source-ontology-id :source-uri :target-ontology-id :target-uri) relationships)))
        (is (= [[[there "urn:supplier"]]]
               (mapv #(mapv (juxt :ontology-id :uri) (:steps %))
                     (paths ctx here {:from "urn:wheel" :to {:ontology-id there :uri "urn:supplier"}})))
            "a path may end at a concept in another graph, named by its graph and URI")
        (is (= revision (o/get-revision ctx here)) "reads store nothing")))))

(deftest a-subgraph-rejects-what-it-cannot-answer
  (h/with-context [ctx]
    (let [graph (workshop ctx)]
      (is (= :cognitect.anomalies/incorrect (category (subgraph ctx graph {:seeds []}))))
      (is (= :cognitect.anomalies/incorrect (category (subgraph ctx graph {:seeds ["urn:nowhere"]}))))
      (is (= :cognitect.anomalies/incorrect (category (subgraph ctx graph {:seeds ["urn:wheel"] :max-concepts 0}))))
      (is (= :cognitect.anomalies/incorrect (category (subgraph ctx graph {:seeds ["urn:wheel"] :direction :sideways}))))
      (let [unknown (subgraph ctx graph {:seeds ["urn:wheel"] :limit 5})]
        (is (= :cognitect.anomalies/incorrect (category unknown)))
        (is (re-find #"limit" (pr-str unknown)) "an unknown key is rejected by name"))
      (is (= :cognitect.anomalies/not-found (category (subgraph ctx (random-uuid) {:seeds ["urn:wheel"]})))))))

(deftest a-path-takes-only-the-steps-the-other-traversals-take
  (h/with-context [ctx]
    (let [here (h/graph ctx)
          there (h/graph ctx)]
      (property! ctx here "shop:suppliedBy" {:cross-ontology? true})
      (property! ctx there "shop:locatedIn" {})
      (add! ctx here "urn:wheel")
      (add! ctx there "urn:supplier")
      (add! ctx there "urn:city")
      (h/ok! (o/create-relationship! ctx {:source-ontology-id here :source-uri "urn:wheel" :target-ontology-id there
                                          :target-uri "urn:supplier" :predicate "shop:suppliedBy"}))
      (link! ctx there "urn:supplier" "shop:locatedIn" "urn:city")
      (let [expanded (into #{} (map (juxt :ontology-id :uri)) (o/expand ctx here {:seeds ["urn:wheel"] :max-depth 3}))
            routed (paths ctx here {:from "urn:wheel" :to {:ontology-id there :uri "urn:city"}})]
        (is (contains? expanded [there "urn:supplier"]))
        (is (= (contains? expanded [there "urn:city"]) (boolean (seq routed)))
            "a path reaches a concept exactly when spreading activation from the same start does")))))

(deftest routes-of-one-length-come-in-step-order
  (h/with-context [ctx]
    (let [graph (workshop ctx)]
      (add! ctx graph "urn:hub")
      (link! ctx graph "urn:bolt" "shop:fastenedTo" "urn:hub")
      (link! ctx graph "urn:hub" "shop:partOf" "urn:cart")
      (is (= [["urn:hub" "urn:cart"] ["urn:wheel" "urn:cart"] ["urn:bracket" "urn:wheel" "urn:cart"]]
             (routes (paths ctx graph {:from "urn:bolt" :to "urn:cart"})))
          "within a length, routes are ordered by the concepts their steps reach")
      (is (= [["urn:hub" "urn:cart"]] (routes (paths ctx graph {:from "urn:bolt" :to "urn:cart" :max-paths 1})))
          "the count keeps the first in that order"))))
