(ns ai.obney.ontology.core.constraints
  "The rules a graph's declared classes and properties impose, as pure functions of graph state.

   A concept's class is its entity type. An ontology's class declarations give each class its
   superclasses, and a class's instances are instances of all its superclasses. A property's
   policy may refine other properties, declare a domain and a range, and be functional or
   inverse-functional; its rules cover the properties that refine it."
  (:require [ai.obney.ontology.core.indexes :as indexes]
            [ai.obney.ontology.core.state :as state]
            [clojure.string :as str]))

(defn class-name
  "A class's name: a keyword is compared by its string form without the colon."
  [x]
  (if (keyword? x) (subs (str x) 1) x))

(defn concept-class [concept] (class-name (indexes/entity-type concept)))

(defn classes-of [s oid] (get-in s [:ontologies oid :classes]))

(defn- equivalent-to
  "The names equivalent to one in a set of declarations, both ways: those its own declaration
   lists, and every declaration that lists it."
  [declarations name]
  (-> (vec (:equivalent-to (get declarations name)))
      (into (keep (fn [[other declaration]] (when (some #{name} (:equivalent-to declaration)) other)))
            declarations)))

(defn closure
  "The class and every class its instances are also instances of: its superclasses, followed
   transitively, and the classes equivalent to it or to any of them, which hold the same instances.
   Equivalence holds both ways, whichever declaration states it."
  [classes name]
  (loop [pending [name] seen #{}]
    (if-let [c (peek pending)]
      (recur (if (seen c)
               (pop pending)
               (into (pop pending) (concat (:super-classes (get classes c)) (equivalent-to classes c))))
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
  "The property and every property it refines, followed transitively, with the properties
   equivalent to it or to any of them, which hold the same relationships. Equivalence holds both
   ways, whichever policy states it."
  [s oid predicate]
  (let [policies (get-in s [:ontologies oid :predicate-policies])]
    (loop [pending [predicate] seen #{}]
      (if-let [p (peek pending)]
        (recur (if (seen p)
                 (pop pending)
                 (into (pop pending) (concat (:refines (get policies p)) (equivalent-to policies p))))
               (conj seen p))
        seen))))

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

(defn- rule-breaks
  "The rules of property p that a view breaks, in order: domain, range, functional,
   inverse-functional. A read shows every stored relationship and its view (the reverse of a
   symmetric relationship, or of one whose property declares an inverse), so each rule is
   checked over views, looked up in the ontology that stores the relationship. Each break names
   its rule, the URI that breaks it, the property and a message; the sequence is lazy, so asking
   for the first break checks no more rules than it needs."
  [s origin view p]
  (let [[subject object] (view-ends view)
        shown (str "the " (:predicate view) " relationship from " (:source-uri view) " to " (:target-uri view))
        {:keys [domain range functional? inverse-functional?]} (policy s origin p)
        break (fn [rule uri message] {:rule rule :uri uri :property p :message message})]
    (sequence
      (keep #(%))
      [#(when (and domain (not (class-instance? s subject domain)))
          (break :domain (:source-uri view)
                 (str (:source-uri view) " is not an instance of " domain ", the domain of " p ", in " shown)))
       #(when (and range (not (class-instance? s object range)))
          (break :range (:target-uri view)
                 (str (:target-uri view) " is not an instance of " range ", the range of " p ", in " shown)))
       #(when (and functional? (< 1 (count (distinct-values s subject :outgoing (refinements s origin p) origin))))
          (break :functional (:source-uri view)
                 (str (:source-uri view) " would have two values of the functional property " p ", in " shown)))
       #(when (and inverse-functional? (< 1 (count (distinct-values s object :incoming (refinements s origin p) origin))))
          (break :inverse-functional (:target-uri view)
                 (str (:target-uri view) " would have two subjects of the inverse-functional property " p ", in " shown)))])))

(defn- view-breaks
  "Every rule a view breaks among the rules of its property and the properties it refines."
  [s origin view]
  (mapcat #(rule-breaks s origin view %) (sort (generalisations s origin (:predicate view)))))

(defn- view-violation
  "What a view breaks among its property's rules, as a message, or nil."
  [s origin view]
  (some :message (view-breaks s origin view)))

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

(defn- restriction-break
  "What a concept breaks of one restriction, or nil: the distinct endpoints over the views of the
   property and of every property refining it must number exactly one."
  [s [oid uri :as concept-key] {:keys [property direction]}]
  (let [n (count (distinct-values s concept-key direction (refinements s oid property) oid))]
    (when-not (= 1 n)
      {:rule :exactly-once :uri uri :property property
       :message (str uri " has " n " distinct " (if (= direction :outgoing) "objects" "subjects")
                     " of " property ", which its class requires exactly once")})))

(defn restriction-violation
  "What a concept breaks among the restrictions that bind it, or nil: for each restriction,
   the distinct endpoints over the views of the property and of every property refining it
   must number exactly one."
  [s concept-key]
  (some #(:message (restriction-break s concept-key %)) (restrictions s concept-key)))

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

;; =============================================================================
;; URI-stable classes
;; =============================================================================
(defn uri-holder
  "The class that makes a concept's URI stable, or nil: the first, by name, among its class and its
   superclasses that declares its instances URI-stable or identity-stable (an identity-stable
   instance is never renamed either)."
  [classes concept]
  (first (filter #(let [d (get classes %)] (or (:uri-stable? d) (:identity-stable? d)))
                 (sort (closure classes (concept-class concept))))))

(defn uri-class-violation
  "What a change of class makes of a URI-stable concept, or nil: its class cannot change to one
   whose instances are not URI-stable."
  [classes before after]
  (when-let [holder (uri-holder classes before)]
    (when-not (uri-holder classes after)
      (str (:uri before) " is URI-stable as an instance of " holder ", so its class cannot change to "
           (concept-class after) ", whose instances are not"))))

;; =============================================================================
;; Schema changes
;; =============================================================================
(defn- class-cycles [classes]
  (for [[name declaration] (sort-by key classes)
        :when (some #(contains? (closure classes %) name) (:super-classes declaration))]
    {:rule :cycle :class name
     :message (str "The class " name " is its own superclass through " (str/join ", " (sort (:super-classes declaration))))}))

(defn- property-cycles [s oid]
  (for [[predicate {:keys [refines]}] (sort-by key (get-in s [:ontologies oid :predicate-policies]))
        :when (some #(contains? (generalisations s oid %) predicate) refines)]
    {:rule :cycle :property predicate
     :message (str "The property " predicate " refines itself through " (str/join ", " (sort refines)))}))

(defn- disjoint-classes [classes]
  (for [[name declaration] (sort-by key classes)
        :let [[a b] (disjoint-pair classes declaration)]
        :when a]
    {:rule :disjoint :class name
     :message (str "Instances of " name " would belong to the disjoint classes " a " and " b)}))

(defn- relationship-breaks
  "Every rule broken by a relationship incident to the ontology, one entry for each rule, URI and
   property."
  [s oid]
  (->> (sort (get-in s [:indexes :incident oid]))
       (keep #(get-in s [:edges %]))
       (mapcat (fn [edge] (mapcat #(view-breaks s (:source-ontology-id edge) %) (state/edge-views s edge))))
       (reduce (fn [found break]
                 (let [id ((juxt :rule :uri :property) break)]
                   (if (contains? (:seen found) id)
                     found
                     (-> found (update :seen conj id) (update :breaks conj break)))))
               {:seen #{} :breaks []})
       :breaks))

(defn- restriction-breaks [s oid]
  (for [uri (sort (get-in s [:indexes :concept-uris oid]))
        :let [key [oid uri]]
        restriction (restrictions s key)
        :let [break (restriction-break s key restriction)]
        :when break]
    break))

(defn- cross-ontology-breaks
  "Every stored relationship of a property that does not permit cross-ontology relationships but
   connects two ontologies."
  [s oid]
  (for [key (sort (get-in s [:indexes :outgoing oid]))
        :let [[so su predicate to tu] key]
        :when (and (not= so to) (not (:cross-ontology? (policy s oid predicate))))]
    {:rule :cross-ontology :uri su :property predicate
     :message (str "The " predicate " relationship from " su " to " tu " in another graph breaks the property, "
                   "which does not permit cross-ontology relationships")}))

(defn- hierarchy-reaches? [adjacency from goal]
  (loop [pending [from] seen #{}]
    (when-let [node (peek pending)]
      (cond (= node goal) true
            (seen node) (recur (pop pending) seen)
            :else (recur (into (pop pending) (keys (get adjacency node))) (conj seen node))))))

(defn- hierarchy-cycles
  "Every stored relationship of a hierarchical property of the ontology that closes a cycle in the
   hierarchy."
  [s oid]
  (let [adjacency (get-in s [:indexes :hierarchy])]
    (for [[predicate {:keys [hierarchical?]}] (sort-by key (get-in s [:ontologies oid :predicate-policies]))
          :when hierarchical?
          key (sort (get-in s [:indexes :predicate-edges [oid predicate]]))
          :let [[so su _ to tu] key]
          :when (hierarchy-reaches? adjacency [to tu] [so su])]
      {:rule :hierarchy-cycle :uri su :property predicate
       :message (str "The hierarchical " predicate " relationship from " su " to " tu " closes a cycle in the hierarchy")})))

(defn schema-violations
  "Every rule the ontology's declarations break over the whole graph in state s, which must be
   indexed: a class hierarchy or a refinement hierarchy that cycles, a declared class whose
   closure holds two disjoint classes, a relationship, as every read shows it, that breaks a rule
   of its property (including a cross-graph relationship of a property that does not permit one,
   and a hierarchical relationship closing a cycle), and an instance that breaks an exactly-once restriction. Each violation is a
   map with its :rule, a human :message and what it concerns (:class, or :uri and :property).
   This scans the ontology: it is meant for schema changes, not for ordinary writes."
  [s oid]
  (let [classes (classes-of s oid)]
    (-> []
        (into (class-cycles classes))
        (into (property-cycles s oid))
        (into (disjoint-classes classes))
        (into (cross-ontology-breaks s oid))
        (into (hierarchy-cycles s oid))
        (into (relationship-breaks s oid))
        (into (restriction-breaks s oid)))))
