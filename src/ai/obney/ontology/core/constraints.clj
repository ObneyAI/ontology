(ns ai.obney.ontology.core.constraints
  "The rules a graph's declared classes and properties impose, as pure functions of graph state.

   A concept's class is its entity type. An ontology's class declarations give each class its
   superclasses, and a class's instances are instances of all its superclasses. A property's
   policy may refine other properties, declare a domain and a range, and be functional or
   inverse-functional; its rules cover the properties that refine it."
  (:require [ai.obney.ontology.core.indexes :as indexes]
            [ai.obney.ontology.core.state :as state]))

(defn class-name
  "A class's name: a keyword is compared by its string form without the colon."
  [x]
  (if (keyword? x) (subs (str x) 1) x))

(defn concept-class [concept] (class-name (indexes/entity-type concept)))

(defn classes-of [s oid] (get-in s [:ontologies oid :classes]))

(defn closure
  "The class and every superclass above it, following the declarations of classes."
  [classes name]
  (loop [pending [name] seen #{}]
    (if-let [c (peek pending)]
      (recur (if (seen c) (pop pending) (into (pop pending) (:super-classes (get classes c))))
             (conj seen c))
      seen)))

(defn disjoint-pair
  "A pair of classes in the closure that one of them declares disjoint, or nil. The
   declarations are those of classes plus the declaration under consideration."
  [classes declaration]
  (let [classes (assoc classes (:class declaration) declaration)
        members (closure classes (:class declaration))]
    (first (for [member (sort members)
                 other (sort (:disjoint-with (get classes member)))
                 :when (members other)]
             [member other]))))

;; =============================================================================
;; Properties
;; =============================================================================
(defn- policy [s oid predicate] (get-in s [:ontologies oid :predicate-policies predicate]))

(defn generalisations
  "The property and every property it refines, followed transitively."
  [s oid predicate]
  (loop [pending [predicate] seen #{}]
    (if-let [p (peek pending)]
      (recur (if (seen p) (pop pending) (into (pop pending) (:refines (policy s oid p))))
             (conj seen p))
      seen)))

(defn refinements
  "The property and every property that refines it, followed transitively."
  [s oid predicate]
  (into #{} (filter #(contains? (generalisations s oid %) predicate))
        (keys (get-in s [:ontologies oid :predicate-policies]))))

;; =============================================================================
;; Relationships
;; =============================================================================
(defn- class-instance? [s [oid uri] class]
  (some-> (get-in s [:concepts [oid uri]])
          concept-class
          (->> (closure (classes-of s oid)))
          (contains? class)))

(defn- view-ends [view] [[(:source-ontology-id view) (:source-uri view)] [(:target-ontology-id view) (:target-uri view)]])

(defn- distinct-values
  "The distinct endpoints on the far side of the concept's views, over the given properties,
   among the relationships stored by ontology origin. side is :outgoing (the concept is the
   view's subject) or :incoming (its object)."
  [s concept-key side predicates origin]
  (let [[mine other] (if (= side :outgoing) [0 1] [1 0])]
    (into #{}
          (comp (keep #(get-in s [:edges %]))
                (filter #(= origin (:source-ontology-id %)))
                (mapcat #(state/edge-views s %))
                (keep (fn [view]
                        (let [ends (view-ends view)]
                          (when (and (= concept-key (nth ends mine)) (contains? predicates (:predicate view)))
                            (nth ends other))))))
          (get-in s [:indexes :concept-edges concept-key]))))

(defn- view-violation
  "What a view breaks among its property's rules. A read shows every stored relationship and its
   view (the reverse of a symmetric relationship, or of one whose property declares an inverse),
   so each rule is checked over views, looked up in the ontology that stores the relationship."
  [s origin view]
  (let [[subject object] (view-ends view)
        shown (str "the " (:predicate view) " relationship from " (:source-uri view) " to " (:target-uri view))]
    (some (fn [p]
            (let [{:keys [domain range functional? inverse-functional?]} (policy s origin p)]
              (cond
                (and domain (not (class-instance? s subject domain)))
                (str (:source-uri view) " is not an instance of " domain ", the domain of " p ", in " shown)
                (and range (not (class-instance? s object range)))
                (str (:target-uri view) " is not an instance of " range ", the range of " p ", in " shown)
                (and functional? (< 1 (count (distinct-values s subject :outgoing (refinements s origin p) origin))))
                (str (:source-uri view) " would have two values of the functional property " p ", in " shown)
                (and inverse-functional? (< 1 (count (distinct-values s object :incoming (refinements s origin p) origin))))
                (str (:target-uri view) " would have two subjects of the inverse-functional property " p ", in " shown))))
          (sort (generalisations s origin (:predicate view))))))

(defn violation
  "What a stored relationship, or any view of it a read shows, breaks among the declared rules
   of its property and the properties it refines, or nil. Domain and range take the class
   closure of each endpoint from the declarations of the endpoint's own ontology."
  [s edge]
  (let [origin (:source-ontology-id edge)]
    (some #(view-violation s origin %) (state/edge-views s edge))))

(defn- view-predicate [s origin predicate]
  (let [{:keys [symmetric? inverse]} (policy s origin predicate)]
    (cond symmetric? predicate inverse inverse)))

(defn counted-reads
  "The [ontology-id uri predicate] entries of the stored outgoing and incoming relationship
   sets that a functional rule on the property counts for a concept's views as subject
   (side :outgoing), or an inverse-functional rule counts for its views as object (side
   :incoming): the stored sets of each property in properties, and the stored sets on the
   opposite side of each symmetric or inverse property whose view is one of them."
  [s origin side properties [oid uri]]
  (let [stored (keys (get-in s [:ontologies origin :predicate-policies]))
        reverse-of (filter #(contains? properties (view-predicate s origin %)) stored)
        entries #(into #{} (map (fn [q] [oid uri q])) %)
        direct (entries properties) reverse (entries reverse-of)]
    (if (= side :outgoing)
      {:outgoing direct :incoming reverse}
      {:outgoing reverse :incoming direct})))
