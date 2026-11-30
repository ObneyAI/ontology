(ns ai.obney.ontology.recipes-test
  "The recipes in docs/usage.md run as written. The test evaluates every Clojure block under the
   Recipes heading, in order, in a fresh namespace, then checks what each recipe defined."
  (:require [clojure.java.io :as io]
            [clojure.set :as set]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- recipe-blocks []
  (let [doc (slurp (io/file "docs/usage.md"))
        section (second (re-find #"(?s)\n## Recipes\n(.*?)(?:\n## |\z)" doc))]
    (when section (mapv second (re-seq #"(?s)```clojure\n(.*?)```" section)))))

(defn- run-recipes []
  (let [ns-sym (gensym "recipes-run-")
        run-ns (create-ns ns-sym)]
    (binding [*ns* run-ns]
      (refer-clojure)
      (doseq [block (recipe-blocks)] (load-string block)))
    (fn [sym] (some-> (ns-resolve run-ns sym) deref))))

(deftest the-recipes-run-as-written
  (let [blocks (recipe-blocks)]
    (is (<= 5 (count blocks)) "a setup block and four recipes")
    (when (seq blocks)
      (let [value (run-recipes)
            tools (value 'tools) parts (value 'parts)]
        (testing "searching several graphs at once"
          (let [hits (value 'hits)]
            (is (= #{"Saw" "Plane" "Blade"} (set (map :label hits))))
            (is (= {"Saw" tools "Plane" tools "Blade" parts} (into {} (map (juxt :label :ontology-id)) hits))
                "each hit names its graph")
            (is (every? :ranks hits) "each hit says where each graph's search ranked it")))
        (testing "graph context for a model"
          (let [context (value 'context)]
            (is (string? context))
            (is (str/includes? context "urn:blade shop:partOf urn:saw")
                "the best hit's relationships, across a permitted link")))
        (testing "blending your own ranking"
          (is (= "urn:plane" (:uri (first (value 'blended))))
              "a concept both rankings hold rises to the top"))
        (testing "explaining a hit"
          (is (contains? (:signal-scores (value 'hit)) :lexical) "the hit says which signal ranked it and how")
          (is (= [[[tools "urn:saw"]]] (mapv #(mapv (juxt :ontology-id :uri) (:steps %)) (value 'route)))
              "a route from another concept to it"))
        (is (empty? (set/difference #{'tools 'parts 'hits 'context 'blended 'hit 'route}
                                    (set (filter value '[tools parts hits context blended hit route]))))
            "every recipe defines what it names")))))
