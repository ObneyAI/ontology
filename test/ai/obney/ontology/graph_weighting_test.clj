(ns ai.obney.ontology.graph-weighting-test
  "Graph options may set a default weight for every property their weights do not name, and may
   name a path into relationship metadata whose number scales each relationship's activation.
   They mean the same for expand, for a subgraph ranked by activation and for a search's graph
   signal. Derived from UnnamedPropertiesTakeTheDefaultWeight and
   RelationshipScoresCanScaleActivation."
  (:require [clojure.test :refer [deftest is]]
            [clojure.string :as str]
            [ai.obney.ontology.interface :as o]
            [ai.obney.ontology.support :as h]))

(defn- kitchen!
  "A cook linked to four dishes, by four relationships: one with a confidence of 0.5, one with a
   confidence of 0.25 that sits nested under :evidence, one with no metadata and one whose
   confidence is not a number. A fifth, over a named property, links the cook to a pantry."
  [ctx]
  (let [oid (h/graph ctx)
        link! (fn [target predicate metadata]
                (h/ok! (o/create-relationship! ctx (cond-> {:source-ontology-id oid :target-ontology-id oid
                                                            :source-uri "urn:fixture:cook" :target-uri (str "urn:fixture:" target)
                                                            :predicate predicate}
                                                     metadata (assoc :metadata metadata)))))]
    (h/ok! (o/register-predicate! ctx oid {:predicate "urn:fixture:cooks" :policy {}}))
    (h/ok! (o/register-predicate! ctx oid {:predicate "urn:fixture:stocks" :policy {}}))
    (doseq [u ["cook" "soup" "stew" "salad" "pie" "pantry"]] (h/add! ctx oid (str "urn:fixture:" u)))
    (link! "soup" "urn:fixture:cooks" {:confidence 0.5})
    (link! "stew" "urn:fixture:cooks" {:evidence {:confidence 0.25}})
    (link! "salad" "urn:fixture:cooks" nil)
    (link! "pie" "urn:fixture:cooks" {:confidence "high"})
    (link! "pantry" "urn:fixture:stocks" {:confidence 0.5})
    oid))

(defn- scores
  "The activation of each concept an expansion from the cook reaches, by short name."
  [ctx oid options]
  (into (sorted-map)
        (map (juxt (comp #(str/replace % "urn:fixture:" "") :uri) :score))
        (h/ok! (o/expand ctx oid (merge {:seeds ["urn:fixture:cook"] :direction :outgoing :max-depth 1 :min-activation 0.0}
                                        options)))))

(defn- near? [expected actual] (< (Math/abs (- (double expected) (double actual))) 1e-9))

(deftest without-the-new-options-activation-is-weighed-by-property-alone
  (h/with-context [ctx]
    (let [oid (kitchen! ctx)
          result (scores ctx oid {:weights {"urn:fixture:stocks" 0.8}})]
      (is (every? #(near? 1.0 (result %)) ["salad" "soup" "stew" "pie"]) "an unnamed property weighs 1.0")
      (is (near? 0.8 (result "pantry")) "a named one weighs what it is named")
      (is (near? 1.0 (result "cook")) "the seed")
      (is (= (scores ctx oid {}) (scores ctx oid {:weights {}}))))))

(deftest a-default-weight-covers-the-properties-the-weights-do-not-name
  (h/with-context [ctx]
    (let [oid (kitchen! ctx)
          result (scores ctx oid {:default-weight 0.5 :weights {"urn:fixture:stocks" 0.8}})]
      (is (every? #(near? 0.5 (result %)) ["salad" "soup" "stew" "pie"]) "unnamed edges contribute the default")
      (is (near? 0.8 (result "pantry")) "a named property keeps its weight, whatever the default"))
    (let [oid (kitchen! ctx)]
      (is (near? 0.9 ((scores ctx oid {:default-weight 0.5 :weights {"urn:fixture:cooks" 0.9}}) "soup"))
          "a default below a named weight does not lower it")
      (is (nil? ((scores ctx oid {:default-weight 0.0}) "soup")) "a default of zero is a weight: activation 0.0 does not exceed the minimum"))))

(deftest a-score-path-scales-each-relationships-activation-after-its-propertys-weight
  (h/with-context [ctx]
    (let [oid (kitchen! ctx)
          result (scores ctx oid {:score-path [:confidence] :weights {"urn:fixture:cooks" 0.8 "urn:fixture:stocks" 0.8}})]
      (is (near? 0.4 (result "soup")) "a relationship scored 0.5 contributes half its property's weight")
      (is (near? 0.4 (result "pantry")) "over any property")
      (is (near? 0.8 (result "salad")) "no metadata: the default score, 1.0 without one")
      (is (near? 0.8 (result "pie")) "a score that is not a number is no score")
      (is (near? 0.8 (result "stew")) "the path is followed from the top of the metadata"))
    (let [oid (kitchen! ctx)
          result (scores ctx oid {:score-path [:confidence] :default-score 0.2})]
      (is (near? 0.5 (result "soup")))
      (is (near? 0.2 (result "salad")) "one with no number uses the stated default score")
      (is (near? 0.2 (result "pie")))
      (is (near? 0.2 (result "stew"))))
    (let [oid (kitchen! ctx)
          result (scores ctx oid {:score-path [:evidence :confidence] :default-score 0.1 :default-weight 0.5})]
      (is (near? 0.125 (result "stew")) "a nested path; the default weight and the score both apply")
      (is (near? 0.05 (result "soup"))))
    (let [oid (kitchen! ctx)]
      (is (near? 0.25 ((scores ctx oid {:score-path ["evidence" "confidence"]}) "stew")) "a step names a key as a keyword or a string"))))

(deftest the-options-mean-the-same-for-a-subgraph-ranked-by-activation
  (h/with-context [ctx]
    (let [oid (kitchen! ctx)
          scored (fn [options]
                   (into (sorted-map) (map (juxt (comp #(str/replace % "urn:fixture:" "") :uri) :score))
                         (:concepts (h/ok! (o/subgraph ctx oid (merge {:seeds ["urn:fixture:cook"] :direction :outgoing :max-depth 1
                                                                       :rank :activation} options))))))]
      (is (near? 0.5 ((scored {:default-weight 0.5}) "salad")))
      (is (near? 0.5 ((scored {:score-path [:confidence]}) "soup")))
      (is (near? 0.25 ((scored {:score-path [:confidence] :default-weight 0.5}) "soup")))
      (is (near? 1.0 ((scored {}) "salad"))))))

(deftest the-options-mean-the-same-for-a-searchs-graph-signal
  (h/with-context [ctx]
    (let [oid (kitchen! ctx)
          graph-score (fn [options uri]
                        (->> (h/ok! (o/search ctx oid {:seed-uris ["urn:fixture:cook"] :signals #{:graph} :max-depth 1
                                                       :graph-options (merge {:direction :outgoing} options)}))
                             (filter #(= uri (:uri %))) first :signal-scores :graph))]
      (is (near? 1.0 (graph-score {} "urn:fixture:salad")))
      (is (near? 0.5 (graph-score {:default-weight 0.5} "urn:fixture:salad")))
      (is (near? 0.5 (graph-score {:score-path [:confidence]} "urn:fixture:soup")))
      (is (near? 0.2 (graph-score {:score-path [:confidence] :default-score 0.2} "urn:fixture:salad"))))))

(deftest invalid-options-are-refused-by-name
  (h/with-context [ctx]
    (let [oid (kitchen! ctx)
          refused (fn [options]
                    (let [r (o/expand ctx oid (merge {:seeds ["urn:fixture:cook"]} options))]
                      (when (h/anomaly? r) (:cognitect.anomalies/message r))))]
      (is (str/includes? (str (refused {:default-weight -1})) "default-weight"))
      (is (str/includes? (str (refused {:default-weight ##NaN})) "default-weight"))
      (is (str/includes? (str (refused {:score-path []})) "score-path"))
      (is (str/includes? (str (refused {:score-path "confidence"})) "score-path"))
      (is (str/includes? (str (refused {:default-score 0.5})) "default-score") "a default score needs a score path")
      (is (str/includes? (str (refused {:score-path [:confidence] :default-score ##Inf})) "default-score"))
      (is (nil? (refused {:score-path [:confidence] :default-score 0.5 :default-weight 0.5})))
      (is (h/anomaly? (o/search ctx oid {:seed-uris ["urn:fixture:cook"] :signals #{:graph} :graph-options {:default-weight -1}}))))))

(deftest a-default-weight-leaves-the-hierarchy-defaults-in-force
  (h/with-context [ctx]
    (let [oid (kitchen! ctx)]
      (doseq [[predicate target] [["skos:broader" "urn:fixture:soup"] ["skos:related" "urn:fixture:stew"]]]
        (h/ok! (o/create-relationship! ctx {:source-ontology-id oid :target-ontology-id oid :source-uri "urn:fixture:pantry"
                                            :target-uri target :predicate predicate})))
      (let [from-pantry (fn [options] (into {} (map (juxt :uri :score))
                                            (h/ok! (o/expand ctx oid (merge {:seeds ["urn:fixture:pantry"] :direction :outgoing
                                                                             :max-depth 1 :min-activation 0.0} options)))))
            with-default (from-pantry {:default-weight 0.5})]
        (is (near? 0.9 (with-default "urn:fixture:soup")) "skos:broader keeps 0.9")
        (is (near? 0.7 (with-default "urn:fixture:stew")) "skos:related keeps 0.7")
        (is (near? 0.5 ((scores ctx oid {:default-weight 0.5}) "pantry")) "an unlisted predicate gets the default")
        (is (near? 0.3 ((from-pantry {:default-weight 0.5 :weights {"skos:broader" 0.3}}) "urn:fixture:soup"))
            "weights that name the hierarchy property override its default")))))
