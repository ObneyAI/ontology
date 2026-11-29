(ns ai.obney.ontology.core.footprint
  "What a write read and changed, and which concurrent changes overlap it.

   A footprint is plain data, so guards that carry one can be compared, de-duplicated and
   merged. Its sets are
     :ontologies          ontologies the write was validated against
     :claimed-ontologies  ontology identifiers it claims
     :concepts            [ontology-id uri] of every concept it read or changed
     :concept-ids         [ontology-id concept-id] it claims or changes
     :structural          [ontology-id uri] of every concept it removes or redirects, whose
                          incident relationships it therefore depends on
     :edges               canonical relationship keys it touched, with every view of them
     :relationship-ids    [ontology-id relationship-id] it claims or changes
     :hierarchy           [ontology-id uri] of every ancestor it visited while validating
                          the hierarchy
     :hierarchical        the predicates its ontologies declare hierarchical
     :outgoing            [ontology-id uri predicate] for each outgoing relationship set a
                          functional rule counted: the relationships from the concept whose
                          predicate is the one, or any property refining the rule's property
     :incoming            the same for each incoming relationship set an inverse-functional
                          rule counted: [ontology-id uri predicate] of the object

   A recorded event is summarised by what it changed in the same terms (changed), plus
   :incident, the endpoints of the relationships it changed, and :outgoing and :incoming, the
   [ontology-id uri predicate] of each changed relationship's source and target. A footprint
   overlaps an event when that change touches anything the footprint holds, or when the event
   changed a relationship incident to a concept the write removes or redirects."
  (:require [ai.obney.ontology.core.constraints :as constraints]
            [ai.obney.ontology.core.delta :as delta]
            [ai.obney.ontology.core.state :as state]
            [ai.obney.ontology.core.streams :as streams]
            [clojure.set :as set]))

;; =============================================================================
;; Shapes
;; =============================================================================
(defn- key->edge [[so su predicate to tu]]
  {:source-ontology-id so :source-uri su :predicate predicate :target-ontology-id to :target-uri tu})

(defn- canonical-key [edge] (state/edge-key (state/canonical-edge edge)))

(defn- endpoints [edge]
  [[(:source-ontology-id edge) (:source-uri edge)] [(:target-ontology-id edge) (:target-uri edge)]])

(defn- connected [edge] (distinct [(:source-ontology-id edge) (:target-ontology-id edge)]))

(defn schema-change?
  "Whether a recorded change alters an ontology's schema, individuals or RDF triples."
  [e]
  (let [c (:changes e)]
    (boolean (or (seq (:tbox c)) (seq (:tbox-removals c))
                 (delta/changed? (:abox c)) (delta/changed? (:rdf-triples c))))))

(defn- ontologies-of [e]
  (set (concat (keep e [:ontology-id :source-ontology-id :target-ontology-id]) (:affected-ontology-ids e))))

(defn- relationship-event [e]
  (let [edge (select-keys e [:source-ontology-id :source-uri :predicate :target-ontology-id :target-uri])]
    {:edges #{(canonical-key edge)}
     :relationship-ids (into #{} (keep #(when (:relationship-id e) [% (:relationship-id e)])) (connected edge))}))

(defn- parent-edges [oid uri parents]
  (into #{} (map #(canonical-key (state/edge oid uri "skos:broader" %))) parents))

(defn- delta-changes [e]
  (let [oid (:ontology-id e)
        c (:changes e)
        upserted (get-in c [:concepts :upserts])
        edges (get-in c [:relationships :upserts])]
    {:concepts (into (set (get-in c [:concepts :removals])) (keys upserted))
     :concept-ids (into #{} (keep (fn [[[o _] concept]] (when (:concept-id concept) [o (:concept-id concept)]))) upserted)
     :edges (into (set (map #(canonical-key (key->edge %)) (get-in c [:relationships :removals])))
                  (map #(canonical-key (key->edge %))) (keys edges))
     :relationship-ids (into #{} (mapcat (fn [edge] (when (:relationship-id edge)
                                                       (map #(vector % (:relationship-id edge)) (connected edge)))))
                             (vals edges))
     :whole (when (schema-change? e) (conj (ontologies-of e) oid))}))

(defn- changed-sets
  [event]
  (let [e (state/event-data event)
        oid (:ontology-id e)]
    (case (:event/type e)
      :ontology/ontology-created {:claimed-ontologies #{oid}}
      (:ontology/predicate-registered :ontology/class-declared :ontology/class-updated
       :ontology/predicate-updated :ontology/ontology-updated)
      {:whole #{oid}}
      :ontology/concept-created
      (cond-> {:concepts #{[oid (:uri e)]}
               :concept-ids #{[oid (:concept-id e)]}
               :relationship-ids (into #{} (map (fn [id] [oid id])) (vals (:parent-relationship-ids e)))}
        (seq (:broader e)) (assoc :edges (parent-edges oid (:uri e) (:broader e))
                                  :hierarchy-sources #{[oid (:uri e)]}))
      :ontology/concept-updated
      (cond-> {:concepts #{[oid (:uri e)]}}
        (contains? (:changes e) :broader)
        (assoc :edges (parent-edges oid (:uri e) (get-in e [:changes :broader]))
               :relationship-ids (into #{} (map (fn [id] [oid id])) (vals (:parent-relationship-ids e)))
               :hierarchy-sources #{[oid (:uri e)]}))
      (:ontology/relationship-created :ontology/relationship-metadata-updated :ontology/relationship-retracted)
      (relationship-event e)
      (if (contains? streams/delta-events (:event/type e)) (delta-changes e) {}))))

(defn changed
  "What a recorded graph event changed, in footprint terms. Predicate registrations and
   schema changes are :whole, which overlaps every footprint over that ontology. :incident
   holds the endpoints of the relationships it changed."
  [event]
  (let [c (changed-sets event)]
    (cond-> c
      (seq (:edges c)) (assoc :incident (into #{} (mapcat #(endpoints (key->edge %))) (:edges c))
                              :outgoing (into #{} (map (fn [[so su predicate]] [so su predicate])) (:edges c))
                              :incoming (into #{} (map (fn [[_ _ predicate to tu]] [to tu predicate])) (:edges c))))))

(defn- edge-sources [edges hierarchical]
  (into #{} (keep (fn [[so su predicate]] (when (hierarchical predicate) [so su]))) edges))

(defn overlaps?
  "Whether a recorded event changed anything the footprint read, changed or claimed."
  [footprint event]
  (let [c (changed event)
        touches? (fn [k] (boolean (seq (set/intersection (get c k) (get footprint k)))))]
    (boolean
      (or (seq (set/intersection (:whole c) (:ontologies footprint)))
          (touches? :claimed-ontologies) (touches? :concepts) (touches? :concept-ids)
          (touches? :edges) (touches? :relationship-ids) (touches? :outgoing) (touches? :incoming)
          (boolean (seq (set/intersection (:incident c) (:structural footprint))))
          (seq (set/intersection (set/union (:hierarchy-sources c)
                                            (edge-sources (:edges c) (:hierarchical footprint)))
                                 (:hierarchy footprint)))))))

;; =============================================================================
;; Footprint of a write
;; =============================================================================
(defn- hierarchical-predicates [s]
  (into #{} (comp (mapcat (comp :predicate-policies val))
                  (keep (fn [[predicate policy]] (when (:hierarchical? policy) predicate))))
        (:ontologies s)))

(defn- views [s edge]
  (into #{} (map canonical-key) (state/edge-views s edge)))

(defn- read-concepts
  "The concepts a change read besides the ones it changed: the endpoints of every
   relationship it touched, the parents it linked, the entries an import named, their
   parent links, and the surviving concepts it was redirected to."
  [e edges]
  (let [oid (:ontology-id e)
        input (:input e)]
    (-> (into #{} (mapcat #(endpoints (key->edge %))) edges)
        (into (map #(vector oid (:uri %))) (:concepts input))
        (into (comp (mapcat :broader) (map #(vector oid %))) (:concepts input))
        (into (map #(vector oid (:survivor %))) (get-in e [:result :redirected]))
        (into (mapcat #(vector [oid (or (:subject %) (:source-uri %))] [oid (or (:object %) (:target-uri %))]))
              (:relationships input)))))

(defn- counted
  "The relationship sets the functional and inverse-functional rules of the given edges
   counted: for every view of a changed relationship, the sets of its subject (functional
   rules) or object (inverse-functional rules), over each rule's property and every property
   refining it, in both stored directions so that symmetric and inverse views are covered."
  [s edges]
  (reduce (fn [found {:keys [source-ontology-id] :as edge}]
            (reduce (fn [found view]
                      (reduce (fn [found p]
                                (let [{:keys [functional? inverse-functional?]}
                                      (get-in s [:ontologies source-ontology-id :predicate-policies p])
                                      refining (when (or functional? inverse-functional?)
                                                 (constraints/refinements s source-ontology-id p))
                                      merge-reads (fn [found reads] (merge-with into found reads))]
                                  (cond-> found
                                    functional?
                                    (merge-reads (constraints/counted-reads s source-ontology-id :outgoing refining
                                                                           [(:source-ontology-id view) (:source-uri view)]))
                                    inverse-functional?
                                    (merge-reads (constraints/counted-reads s source-ontology-id :incoming refining
                                                                           [(:target-ontology-id view) (:target-uri view)])))))
                              found (constraints/generalisations s source-ontology-id (:predicate view))))
                    found (state/edge-views s edge)))
          {:outgoing #{} :incoming #{}} edges))

(defn of-event
  "The footprint of a prepared event: what it changed, what it read to validate that change,
   and the hierarchy it visited, against the state it was prepared from."
  [s event visited]
  (let [e (state/event-data event)
        c (changed event)
        edge-maps (map key->edge (:edges c))
        expanded (into #{} (mapcat #(views s %)) edge-maps)
        edges (into (set (:edges c)) expanded)]
    {:ontologies (into (set (:read-ontology-ids s)) (ontologies-of e))
     :claimed-ontologies (set (:claimed-ontologies c))
     :concepts (into (set (:concepts c)) (read-concepts e edges))
     :concept-ids (set (:concept-ids c))
     :structural (if (contains? streams/lifecycle-events (:event/type e))
                   (into (set (get-in e [:changes :concepts :removals])) (keys (get-in e [:changes :concepts :upserts])))
                   #{})
     :edges edges
     :relationship-ids (set (:relationship-ids c))
     :hierarchy (set visited)
     :hierarchical (hierarchical-predicates s)
     :outgoing (:outgoing (counted s edge-maps))
     :incoming (:incoming (counted s edge-maps))}))

(def empty-footprint
  "A footprint that holds nothing, which no change overlaps."
  {:ontologies #{} :claimed-ontologies #{} :concepts #{} :concept-ids #{} :structural #{} :edges #{}
   :relationship-ids #{} :hierarchy #{} :hierarchical #{} :outgoing #{} :incoming #{}})

(defn with-reads
  "The footprint, also covering the relationship sets a restriction check counted."
  [footprint {:keys [outgoing incoming]}]
  (-> footprint
      (update :outgoing (fnil into #{}) outgoing)
      (update :incoming (fnil into #{}) incoming)))

(defn predicate
  "A guard predicate that accepts when none of the events it is given overlaps the footprint."
  [footprint]
  (fn [events]
    (not (reduce (fn [_ event] (when (overlaps? footprint event) (reduced true))) false events))))
