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

;; =============================================================================
;; Exactly-once restrictions
;; =============================================================================
(defn restrictions
  "The exactly-once restrictions that bind a concept: those of its class and of every
   superclass, from the declarations of the concept's own ontology."
  [s [oid :as concept-key]]
  (when-let [concept (get-in s [:concepts concept-key])]
    (let [classes (classes-of s oid)]
      (into [] (comp (mapcat #(:exactly-once (get classes %))) (distinct))
            (sort (closure classes (concept-class concept)))))))

(defn restriction-violation
  "What a concept breaks among the restrictions that bind it, or nil: for each restriction,
   the distinct endpoints over the views of the property and of every property refining it
   must number exactly one."
  [s [oid uri :as concept-key]]
  (some (fn [{:keys [property direction]}]
          (let [n (count (distinct-values s concept-key direction (refinements s oid property) oid))]
            (when-not (= 1 n)
              (str uri " has " n " distinct " (if (= direction :outgoing) "objects" "subjects")
                   " of " property ", which its class requires exactly once"))))
        (restrictions s concept-key)))

(defn restriction-reads
  "The relationship sets that checking a concept's restrictions counted, in the footprint's
   {:outgoing :incoming} shape."
  [s [oid :as concept-key]]
  (reduce (fn [reads {:keys [property direction]}]
            (merge-with into reads (counted-reads s oid direction (refinements s oid property) concept-key)))
          {:outgoing #{} :incoming #{}}
          (restrictions s concept-key)))

(defn- edge-ends [[so su _ to tu]] [[so su] [to tu]])

(defn- event-concepts
  "The concepts one recorded change affects: those it created or upserted, and both
   endpoints of every relationship it created, moved or removed."
  [before s e]
  (let [oid (:ontology-id e)
        parent-ends (fn [state uri] (mapcat edge-ends (state/parent-keys state oid uri)))]
    (case (:event/type e)
      :ontology/concept-created
      (into [[oid (:uri e)]] (when (seq (:broader e)) (parent-ends s (:uri e))))
      :ontology/concept-updated
      (into [[oid (:uri e)]]
            (when (contains? (:changes e) :broader)
              (concat (parent-ends before (:uri e)) (parent-ends s (:uri e)))))
      (:ontology/relationship-created :ontology/relationship-metadata-updated :ontology/relationship-retracted)
      (edge-ends (state/edge-key e))
      (let [changes (:changes e)]
        (concat (keys (get-in changes [:concepts :upserts]))
                (mapcat edge-ends (keys (get-in changes [:relationships :upserts])))
                (mapcat edge-ends (get-in changes [:relationships :removals])))))))

(defn- declared-instances
  "Every existing concept of the ontology that is an instance of the class."
  [s oid class]
  (let [classes (classes-of s oid)]
    (for [uri (get-in s [:indexes :concept-uris oid])
          :let [key [oid uri]]
          :when (contains? (closure classes (concept-class (get-in s [:concepts key]))) class)]
      key)))

(def no-scope {:concepts #{} :declared #{}})

(defn scope
  "What an append's events put under the restrictions: the concepts they affect, which are
   the ones whose restrictions they can break (each event's created or upserted concepts and
   the endpoints of its relationships), and the [ontology-id class] of each class they
   declare, whose existing instances they bring under it. before is the state the events were
   prepared from and s the state they leave."
  [before s events]
  (reduce (fn [found event]
            (let [e (state/event-data event)]
              (if (= :ontology/class-declared (:event/type e))
                (let [classes (classes-of s (:ontology-id e))]
                  (cond-> found
                    (some #(seq (:exactly-once (get classes %))) (closure classes (:class e)))
                    (update :declared conj [(:ontology-id e) (:class e)])))
                (update found :concepts into (event-concepts before s e)))))
          no-scope events))

(defn merge-scopes [& scopes] (apply merge-with into no-scope scopes))

(defn check-restrictions
  "Check the restrictions of every concept in scope against the state the append leaves.
   Returns {:violation message} for the first breach, else {:reads footprint-sets} of the
   relationship sets the check counted. Only the scope is read, except that a declared class
   brings its existing instances under check."
  [s {:keys [concepts declared]}]
  (let [indexed (indexes/ensure-indexed s)
        instances (mapcat (fn [[oid class]] (declared-instances indexed oid class)) declared)
        affected (filter #(get-in indexed [:concepts %]) (sort (into (set instances) concepts)))]
    (or (some #(when-let [message (restriction-violation indexed %)] {:violation message}) affected)
        {:reads (reduce #(merge-with into %1 (restriction-reads indexed %2)) {:outgoing #{} :incoming #{}} affected)})))

;; =============================================================================
;; Write-once fields
;; =============================================================================
(defn- bound-by
  "The [class path] pairs of the write-once fields that bind a concept of the given class: those
   declared by the class and by every superclass, from the declarations of its ontology."
  [classes concept]
  (for [class (sort (closure classes (concept-class concept)))
        path (sort-by pr-str (:write-once (get classes class)))]
    [class path]))

(defn write-once-violation
  "What a change makes of a concept's write-once fields, or nil. The concept as it was before
   the change names the fields that bind it (its class before the change, not after), and
   every field that held a value must hold the same value in the concept after the change.
   Removing a value is a change."
  [classes before after]
  (some (fn [[class path]]
          (let [held (get-in before path)]
            (when (and (some? held) (not= held (get-in after path)))
              (str (:uri before) " holds " (pr-str held) " for " (pr-str path) ", which its class "
                   class " declares write-once; the change would make it " (pr-str (get-in after path))))))
        (bound-by classes before)))

;; =============================================================================
;; Identity-stable classes
;; =============================================================================
(defn identity-holder
  "The class that makes a concept identity-stable, or nil: the first, by name, among its class and
   its superclasses that declares its instances identity-stable."
  [classes concept]
  (first (filter #(:identity-stable? (get classes %)) (sort (closure classes (concept-class concept))))))

(defn identity-class-violation
  "What a change of class makes of an identity-stable concept, or nil: its class cannot change
   to one whose instances are not identity-stable."
  [classes before after]
  (when-let [holder (identity-holder classes before)]
    (when-not (identity-holder classes after)
      (str (:uri before) " is identity-stable as an instance of " holder ", so its class cannot change to "
           (concept-class after) ", whose instances are not"))))
