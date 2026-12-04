(ns ai.obney.ontology.core.state
  "Tenant-scoped graph projection. Application vocabularies are data."
  (:require [ai.obney.ontology.core.trace :as trace] [ai.obney.grain.event-store-v3.interface :as es]
            [ai.obney.grain.read-model-processor-v2.interface :refer [defreadmodel]]
            [ai.obney.ontology.core.projection :as projection]
            [ai.obney.ontology.core.streams :as streams]
            [ai.obney.ontology.core.delta :as delta]
            [ai.obney.ontology.core.indexes :as indexes]
            [clj-uuid :as uuid]
            [clojure.set :as set]))

(def events
  (into streams/delta-events
        [:ontology/ontology-created :ontology/concept-created :ontology/concept-updated
         :ontology/relationship-created :ontology/predicate-registered :ontology/class-declared
         :ontology/class-updated :ontology/predicate-updated :ontology/ontology-updated
         :ontology/relationship-metadata-updated :ontology/relationship-retracted]))

(def default-predicates
  {"skos:broader" {:hierarchical? true :inverse "skos:narrower"}
   "skos:narrower" {:inverse "skos:broader"}
   "skos:related" {:symmetric? true}
   "owl:sameAs" {:symmetric? true :transitive? true}
   "rdfs:subClassOf" {:hierarchical? true}})

(defn normalize-id [id]
  (if (string? id)
    (try (java.util.UUID/fromString id)
         (catch IllegalArgumentException _
           (java.util.UUID/nameUUIDFromBytes (.getBytes id "UTF-8"))))
    id))

(defn edge-key [edge]
  ((juxt :source-ontology-id :source-uri :predicate :target-ontology-id :target-uri) edge))

(defn edge [oid subject predicate object]
  {:source-ontology-id oid :target-ontology-id oid
   :source-uri subject :target-uri object :predicate predicate})

(defn canonical-edge [e]
  (if (= "skos:narrower" (:predicate e))
    (-> e
        (assoc :source-ontology-id (:target-ontology-id e)
               :target-ontology-id (:source-ontology-id e)
               :source-uri (:target-uri e) :target-uri (:source-uri e)
               :predicate "skos:broader"))
    e))

(defn derived-relationship-id
  "Stable identifier for a relationship recorded before identifiers existed. It depends only
   on the edge's key (which names the recording concept) and the recorded timestamp, so every
   replay of the same history derives the same value."
  [e timestamp]
  (streams/identity-id [:relationship (edge-key e) timestamp]))

(defn- with-identifier [e timestamp]
  (cond-> e (nil? (:relationship-id e)) (assoc :relationship-id (derived-relationship-id e timestamp))))

(defn- with-edge-identifiers
  "Give every upserted edge of a recorded delta an identifier."
  [changes]
  (cond-> changes
    (seq (get-in changes [:relationships :upserts]))
    (update-in [:relationships :upserts]
               (fn [upserts] (into {} (map (fn [[k e]] [k (with-identifier e (:created-at e))])) upserts)))))

(defn put-edge [state e]
  (let [e (canonical-edge e) key (edge-key e) old (get-in state [:edges key])]
    (delta/touch (indexes/edge-change (assoc-in state [:edges key] e) key old e) :edges key)))

(defn remove-edge [state key]
  (let [old (get-in state [:edges key])]
    (delta/touch (indexes/edge-change (update state :edges dissoc key) key old nil) :edges key)))

(defn parent-keys [state oid uri]
  (if (:indexes state)
    (get-in state [:indexes :parents [oid uri]] #{})
    (into #{} (keep (fn [[key e]] (when (and (= oid (:source-ontology-id e))
                                              (= uri (:source-uri e)) (= "skos:broader" (:predicate e))) key)))
          (:edges state))))
(defn add-parents
  "Link uri to each parent. A surviving edge keeps its identifier; a new edge takes the one the
   recording event carried for its parent, or a derived one for an event recorded before
   identifiers existed."
  [state oid uri parents timestamp previous identifiers]
  (reduce (fn [s parent]
            (let [e (edge oid uri "skos:broader" parent)
                  identifier (get identifiers parent)]
              (put-edge s (or (some-> (get previous (edge-key e)) (with-identifier timestamp))
                              (cond-> (assoc e :created-at timestamp)
                                identifier (assoc :relationship-id identifier)
                                (nil? identifier) (with-identifier timestamp)))))) state parents))
(defn replace-parents [state oid uri parents timestamp identifiers]
  (let [previous (:edges state)
        state (reduce remove-edge state (parent-keys state oid uri))]
    (add-parents state oid uri parents timestamp previous identifiers)))

(defn put-concept [state oid c]
  (let [old (get-in state [:concepts [oid (:uri c)]])
        c (-> (merge old c)
              (assoc :ontology-id oid)
              (update :concept-id #(or (:concept-id old) %
                              (java.util.UUID/nameUUIDFromBytes
                               (.getBytes (str oid "|" (:uri c)) "UTF-8")))))]
    (let [record (dissoc c :broader :narrower :related :parent-relationship-ids)
          state (delta/touch
                 (indexes/concept-change (assoc-in state [:concepts [oid (:uri c)]] record) [oid (:uri c)] old record)
                 :concepts [oid (:uri c)])]
      (if (contains? c :broader)
        (if (and (:indexes state) (nil? old))
          (add-parents state oid (:uri c) (:broader c) (or (:updated-at c) (:created-at c)) {} (:parent-relationship-ids c))
          (replace-parents state oid (:uri c) (:broader c) (or (:updated-at c) (:created-at c)) (:parent-relationship-ids c))) state))))

(defn- redirect-mappings [mappings old-uri new-uri]
  (into {} (keep (fn [[source target]]
                   (if (= old-uri target)
                     (when new-uri [source new-uri])
                     [source target]))) mappings))

(defn- retired-ids
  "Concept identifiers a lifecycle event removes for good: removed concepts whose
   identifier no upsert carries forward (a rename keeps its identifier)."
  [state oid changes]
  (let [carried (into #{} (keep :concept-id) (vals (get-in changes [:concepts :upserts])))]
    (into #{}
          (keep (fn [key]
                  (let [id (get-in state [:concepts key :concept-id])]
                    (when (and id (not (carried id))) [oid id]))))
          (get-in changes [:concepts :removals]))))

(defn- note-fates
  "Remember which identity last held the URI a lifecycle event vacates, and what became of
   an identity that did not survive: merged into another, or deleted by the recorded event.
   A rename keeps its identity, so it records only the vacated URI. An event still in an
   unappended batch has no :event/id yet (Grain adds it at append), so its deletion carries none. Reads the state
   from before the event is applied."
  [state event e]
  (let [oid (:ontology-id e)
        id (get-in state [:concepts [oid (:old-uri e)] :concept-id])]
    (cond-> state
      id (assoc-in [:uri-holders [oid (:old-uri e)]] id)
      (and id (= :ontology/concept-deleted (:event/type event)))
      (assoc-in [:identity-fates [oid id]]
                (cond-> {:fate :deleted} (:event/id event) (assoc :by (:event/id event))))
      (and id (= :ontology/concepts-merged (:event/type event)))
      (assoc-in [:identity-fates [oid id]] {:fate :merged :into (get-in e [:result :concept-id])}))))

(defn resolve-uri
  "What an import naming uri in ontology oid means. :live when a concept holds the URI now.
   Otherwise the way follows identities, never URIs: the identity that last held the URI is
   :redirected to wherever it lives now, follows the identity it was merged into, or is
   :deleted (with :deleted-by when the deleting event is recorded). :unknown when no
   concept ever left the URI."
  [state oid uri]
  (if (get-in state [:concepts [oid uri]])
    {:status :live}
    (loop [id (get-in state [:uri-holders [oid uri]]) seen #{}]
      (if (or (nil? id) (seen id))
        {:status :unknown}
        (if-let [key (first (get-in state [:indexes :concept-ids [oid id]]))]
          {:status :redirected :survivor (second key)}
          (let [fate (get-in state [:identity-fates [oid id]])]
            (case (:fate fate)
              :merged (recur (:into fate) (conj seen id))
              :deleted (cond-> {:status :deleted} (:by fate) (assoc :deleted-by (:by fate)))
              {:status :unknown})))))))

(def ^:private report-defaults {:conflicts [] :deleted [] :redirected []})

(defn- with-report
  "An import result always carries its report; results recorded before it existed read as empty."
  [result]
  (merge report-defaults result))

(defn- request-result [event e]
  (cond-> (:result e) (= :ontology/contribution-imported (:event/type event)) with-report))

(defn- retired-relationship-ids
  "Relationship identifiers a delta removes for good: removed edges whose identifier no upsert
   carries forward (a rename or a merge redirect keeps its identifier)."
  [state changes]
  (let [carried (into #{} (keep :relationship-id) (vals (get-in changes [:relationships :upserts])))]
    (into #{}
          (comp (keep (fn [key]
                        (let [e (get-in state [:edges key])]
                          (when-let [id (:relationship-id e)] (when-not (carried id) e)))))
                (mapcat (fn [e] (map #(vector % (:relationship-id e))
                                     (distinct ((juxt :source-ontology-id :target-ontology-id) e))))))
          (get-in changes [:relationships :removals]))))

(defn- record-definition
  "Remember the definition a caller-chosen identifier was created from, with its result."
  [state key e]
  (cond-> state
    (:definition-hash e) (assoc-in [:definitions key] {:hash (:definition-hash e) :result (:result e)
                                                      :request [(streams/request-ontology-id e) (:request-id e)]})))

(defn- affected-ontologies [event]
  (or (some-> (:affected-ontology-ids event) set)
      (set (keep event [:ontology-id :source-ontology-id :target-ontology-id]))))

(def marker-type
  "Grain writes one of these after the events of every append, listing their identifiers."
  :grain/tx)
(def marker-events #{marker-type})

(defn- marker-ids [marker] (:event-ids (merge marker (:body marker))))

(defn- note-pending
  "Remember an event of the append in progress. Revisions advance when the append's marker
   arrives, because an ontology's revision counts appends, not events."
  [state event e affected]
  (update state :pending
          (fn [pending]
            (cond-> (-> pending
                        (update :ids (fnil conj #{}) (:event/id event))
                        (update :ontologies (fnil into #{}) affected))
              (:request-id e) (update-in [:requests [(streams/request-ontology-id e) (:request-id e)]]
                                         (fnil into #{}) affected)))))

(defn- settle
  "Advance each ontology the append just ended changed, once, in commit order. Returns the
   state with the pending append cleared, or unchanged when the marker closes an append
   this state saw none of."
  [state marker advance]
  (let [{:keys [ids ontologies requests] :as pending} (:pending state)]
    (if (and pending (some #(contains? ids %) (marker-ids marker)))
      (-> (reduce #(advance %1 %2 marker) state ontologies)
          (dissoc :pending)
          (assoc ::settled requests))
      state)))

(defn- advance-revision [state oid _marker]
  (update-in state [:revisions oid] (fnil inc 0)))

(defn class-declaration
  "The declaration a class-declared event records, as it reads back."
  [e]
  (-> (select-keys e [:class :super-classes :disjoint-with :equivalent-to :exactly-once :write-once :identity-stable? :uri-stable?])
      (update :super-classes #(vec %)) (update :disjoint-with #(vec %)) (update :equivalent-to #(vec %)) (update :exactly-once #(vec %))
      (update :write-once #(vec %)) (update :identity-stable? boolean) (update :uri-stable? boolean)))

(defn apply-policy-changes
  "A property's policy after changes to its rules: a nil value removes a rule."
  [policy changes]
  (reduce-kv (fn [policy rule value] (if (nil? value) (dissoc policy rule) (assoc policy rule value)))
             (or policy {}) changes))

(defn- update-policy
  "A predicate-updated event: its changes replace the named rules of the property's policy."
  [state oid e]
  (let [previous (get-in state [:ontologies oid :predicate-policies (:predicate e)])]
    (-> state
        (update-in [:ontologies oid :predicate-policies (:predicate e)] apply-policy-changes (:changes e))
        (indexes/reindex-policy oid (:predicate e) previous))))

(defn- update-ontology
  "An ontology-updated event: its changes replace the named metadata fields."
  [state oid e]
  (update-in state [:ontologies oid] merge (:changes e)))

(defn- update-class
  "A class-updated event: its changes replace the named parts of the class's declaration."
  [state oid e]
  (update-in state [:ontologies oid :classes (:class e)] #(class-declaration (merge % (:changes e)))))

(defn- created-identities
  "The [ontology-id concept-id] of each concept an event writes, read from the state after it.
   The position of the creating event is kept per identity, so a rename or a merge keeps it and
   a concept created again after a deletion has a new one."
  [result event e]
  (let [oid (:ontology-id e)]
    (cond
      (= :ontology/concept-created (:event/type event))
      (when-let [id (get-in result [:concepts [oid (:uri e)] :concept-id])] [[oid id]])
      (contains? streams/delta-events (:event/type event))
      (into [] (keep (fn [[[o _] c]] (when (:concept-id c) [o (:concept-id c)])))
            (get-in e [:changes :concepts :upserts])))))

(defn- note-origins
  "Record the event as the origin of each identity it writes that no concept held before it. An
   event not yet appended has no :event/id and records none."
  [state result event e]
  (if-let [position (and (:indexes state) (:event/id event))]
    (reduce (fn [result [oid id :as identity]]
              (cond-> result
                (empty? (get-in state [:indexes :concept-ids identity]))
                (assoc-in [:concept-origins identity] position)))
            result (created-identities result event e))
    result))

(defn- apply-graph-event [state event]
  (trace/span :ontology.trace/apply-event
    (let [e (merge event (:body event))
          oid (:ontology-id e)
          state (or state {})
          result
          (case (:event/type event)
            :ontology/ontology-created
            (-> state
                (assoc-in [:ontologies oid]
                          (-> (select-keys e [:ontology-id :name :scope :description :base-uri :created-at
                                                   :version :license :creator :prefixes])
                              (assoc :predicate-policies (merge default-predicates (:predicate-policies e)))))
                (record-definition oid e))

            :ontology/predicate-registered
            (indexes/reindex-policy
              (assoc-in state [:ontologies oid :predicate-policies (:predicate e)] (:policy e))
              oid (:predicate e) (get-in state [:ontologies oid :predicate-policies (:predicate e)]))

            :ontology/class-declared
            (assoc-in state [:ontologies oid :classes (:class e)] (class-declaration e))

            :ontology/class-updated (update-class state oid e)

            :ontology/predicate-updated (update-policy state oid e)

            :ontology/ontology-updated (update-ontology state oid e)

            :ontology/concept-created
            (-> (put-concept state oid
                             (-> (select-keys e [:uri :label :description :scope :broader :indicators
                                                 :provenance :attributes :created-at :entity-type :alt-labels
                                                 :labels :comments :see-also :is-defined-by
                                                 :parent-relationship-ids])
                                 (assoc :concept-id (:concept-id e))))
                (record-definition [oid (:concept-id e)] e))

            :ontology/concept-updated
            (if-let [uri (or (:uri e)
                            (some (fn [[[_ uri] c]] (when (and (= oid (:ontology-id c)) (= (:concept-id e) (:concept-id c))) uri))
                                  (:concepts state)))]
              (put-concept state oid (assoc (delta/without-vectors (:changes e)) :uri uri :updated-at (:updated-at e)
                                            :parent-relationship-ids (:parent-relationship-ids e)))
              state)

            :ontology/relationship-created
            (-> (put-edge state (-> (select-keys e [:source-ontology-id :target-ontology-id :source-uri
                                                    :target-uri :predicate :metadata :relationship-id :created-at])
                                    (with-identifier (:created-at e))))
                (record-definition [:relationship oid (:relationship-id e)] e))

            :ontology/relationship-metadata-updated
            (if-let [old (get-in state [:edges (edge-key e)])]
              (put-edge state (if (some? (:metadata e)) (assoc old :metadata (:metadata e)) (dissoc old :metadata)))
              state)

            :ontology/relationship-retracted
            (if-let [old (get-in state [:edges (edge-key e)])]
              (-> (remove-edge state (edge-key e))
                  (update :retired-relationship-ids (fnil into #{})
                          (map #(vector % (:relationship-id old)))
                          (distinct ((juxt :source-ontology-id :target-ontology-id) old))))
              state)

            (:ontology/concept-deleted :ontology/concept-renamed :ontology/concepts-merged)
            (cond-> (let [changes (with-edge-identifiers (:changes e))]
                      (-> (delta/apply-changes (note-fates state event e) oid changes)
                          (update :retired-ids (fnil into #{}) (retired-ids state oid changes))
                          (update :retired-relationship-ids (fnil into #{}) (retired-relationship-ids state changes))))
              (get-in state [:mappings oid])
              (update-in [:mappings oid] redirect-mappings (:old-uri e) (:new-uri e)))

            :ontology/contribution-imported
            (let [state (delta/apply-changes state oid (with-edge-identifiers (:changes e)))]
              (-> state
                  (update-in [:mappings oid] merge (:canonical-map e))
                  (update-in [:sources [oid (get-in e [:source :source-id])
                                       (get-in e [:source :content-hash])]]
                             (fn [prior] (assoc (:source e) :registered-at
                                               (or (:registered-at prior) (:recorded-at e)))))
                  (assoc-in [:contributions [oid (:contribution-id e)]]
                            (-> (select-keys e [:contribution-id :ontology-id :source :input :canonical-map
                                                :resolution :result :request-hash :recorded-at])
                                (update :result with-report)
                                (cond-> (seq (get-in e [:input :concepts])) (update-in [:input :concepts] (partial mapv delta/without-vectors)))))))
            state)
          affected (affected-ontologies e)]
      (if (contains? events (:event/type event))
        (cond-> (note-pending (update (note-origins state result event e) :event-count (fnil inc 0)) event e affected)
          (:request-id e)
          (assoc-in [:requests [(streams/request-ontology-id e) (:request-id e)]]
                    {:request-hash (:request-hash e) :result (request-result event e)}))
        result))))

(defn apply-event [state event]
  (if (= marker-type (:event/type event))
    (dissoc (settle (or state {}) event advance-revision) ::settled)
    (apply-graph-event state event)))

(def graph-keys [:indexes :ontologies :concepts :edges :revisions :requests :event-count :tbox :abox :rdf-triples
                 :definitions :retired-ids :retired-relationship-ids :pending
                 :uri-holders :identity-fates :concept-origins])
(def policy-events #{:ontology/ontology-created :ontology/predicate-registered :ontology/class-declared
                     :ontology/class-updated :ontology/predicate-updated :ontology/ontology-updated})
(def contribution-events #{:ontology/contribution-imported})
(def history-events (into contribution-events streams/lifecycle-events))
(defn event-data [e] (dissoc (merge e (:body e)) :body))

(defreadmodel :ontology.graph state
  {:events events :version 1}
  [s e] (select-keys (apply-event (indexes/ensure-indexed (or s {})) e) graph-keys))

(defn- advance-metadata [state oid marker]
  (let [revision (inc (get-in state [:revisions oid] 0))]
    (-> state
        (assoc-in [:revisions oid] revision)
        (assoc-in [:revision-events oid revision] (:event/id marker)))))

(defn- metadata-event [s event]
  (let [e (event-data event) oid (:ontology-id e)
        affected (affected-ontologies e)]
    (if (= marker-type (:event/type e))
      (let [settled (settle s e advance-metadata)]
        (-> (reduce (fn [state [request-key oids]]
                      (assoc-in state [:request-revisions request-key] (select-keys (:revisions state) oids)))
                    settled (::settled settled))
            (dissoc ::settled)))
      (let [s (case (:event/type e)
                :ontology/ontology-created (assoc-in s [:ontologies oid]
                                             (assoc (select-keys e [:ontology-id :name :scope :description :base-uri :created-at
                                                   :version :license :creator :prefixes])
                                                    :predicate-policies (merge default-predicates (:predicate-policies e))))
                :ontology/predicate-registered (assoc-in s [:ontologies oid :predicate-policies (:predicate e)] (:policy e))
                :ontology/class-declared (assoc-in s [:ontologies oid :classes (:class e)] (class-declaration e))
                :ontology/class-updated (update-class s oid e)
                :ontology/predicate-updated (update-policy s oid e)
                :ontology/ontology-updated (update-ontology s oid e)
                s)]
        (cond-> s
          (contains? events (:event/type e)) (note-pending event e affected))))))
(defreadmodel :ontology.graph metadata {:events events :version 1}
  [s e] (metadata-event s e))
(defreadmodel :ontology.graph policies {:events policy-events :version 1}
  [s e] (select-keys (metadata-event s e) [:ontologies]))
(defreadmodel :ontology.graph schema {:events policy-events :version 1}
  [s e]
  (let [wanted (:ontology-ids (:projection/options e))]
    (select-keys (if (contains? wanted (:ontology-id (event-data e))) (metadata-event s e) s) [:ontologies])))
(defreadmodel :ontology.graph history {:events history-events :version 1}
  [s e]
  (select-keys (apply-event s (assoc (event-data e) :changes {}))
               [:sources :contributions :mappings]))
(defreadmodel :ontology.graph requests {:events events :version 1}
  [s event]
  (let [e (event-data event)]
    (assoc s [(streams/request-ontology-id e) (:request-id e)]
           {:request-hash (:request-hash e) :result (request-result e e)})))

(defreadmodel :ontology.graph relationships {:events events :version 1}
  [s event]
  (let [e (event-data event)
        e (cond-> e
            (streams/delta-events (:event/type e))
            (assoc :changes {:concepts {} :relationships (get-in e [:changes :relationships])}))]
    (select-keys (apply-event s e) [:edges])))

(defn revision [state oid] (get-in state [:revisions oid] 0))
(defn- queries [types ids tag as-of]
  (mapv #(cond-> {:types types}
           % (assoc :tags #{[tag %]})
           as-of (assoc :as-of as-of))
        (if (nil? ids) [nil] (sort ids))))
(defn- with-markers
  "Revisions count appends, so projections that report them also read the markers that end each
   append. The marker query comes first: the in-memory store runs a batch's queries one after
   another, so a marker read before the events means its append's events are read too, and an
   append seen only partly stays pending until its marker arrives."
  [queries as-of]
  (into [(cond-> {:types marker-events} as-of (assoc :as-of as-of))] queries))
(defn metadata-state [ctx oid]
  (projection/project ctx :ontology.graph/metadata
                      (with-markers (queries events (when oid #{oid}) :ontology nil) nil)))
(defn request-revision
  "The revision an ontology reached with the append that recorded a request, read from the log."
  [ctx request-ontology-id request-id oid]
  (get-in (metadata-state ctx oid) [:request-revisions [request-ontology-id request-id] oid]))
(defn history-state [ctx oid]
  (projection/project ctx :ontology.graph/history (queries history-events #{oid} :ontology nil)))
(defn read-request [ctx oid request-id]
  (trace/span :ontology.trace/retry-read
    (get (projection/project ctx :ontology.graph/requests
                             [{:types events :tags #{(streams/request-tag oid request-id)}}]) [oid request-id])))
(defn- policy-state
  "The policies of the ontologies. Asked of the schema events by type, which the stores index;
   the ontology-wide tag cannot filter by type, so a check through it scans every event since the
   last schema change. A past position keeps the tagged read."
  [ctx origins as-of]
  (if as-of
    (projection/project ctx :ontology.graph/policies (queries policy-events origins :ontology as-of))
    (projection/project ctx :ontology.graph/schema [{:types policy-events}]
                        {:ontology-ids (set origins)})))
(defn- with-policies
  "The state with the policies of its ontologies applied. Policies the state already holds for an
   ontology are not read again."
  [ctx s ids as-of]
  (let [origins (set/union (set ids) (set (map :source-ontology-id (vals (:edges s)))))
        missing (remove #(get-in s [:ontologies % :predicate-policies]) origins)
        policies (when (seq missing) (policy-state ctx missing as-of))]
    (let [joined (update s :ontologies #(merge-with merge (:ontologies policies) %))]
      (reduce (fn [result oid]
                (reduce (fn [result predicate]
                          (indexes/reindex-policy result oid predicate
                            (get-in s [:ontologies oid :predicate-policies predicate])))
                        result (keys (get-in joined [:ontologies oid :predicate-policies]))))
              joined origins))))
(defn- graph-state [ctx ids as-of]
  (projection/project ctx :ontology.graph/state (with-markers (queries events ids :ontology as-of) as-of)))
(defn- selection
  "The named concepts of the ontology's graph state, the relationships incident to them, the
   positions that created them and the ontology's definition."
  [g oid keys]
  (let [edge-keys (into #{} (mapcat #(get-in g [:indexes :concept-edges %])) keys)
        concepts (into {} (keep #(when-let [c (get-in g [:concepts %])] [% c])) keys)]
    {:concepts concepts
     :edges (select-keys (:edges g) edge-keys)
     :revisions (select-keys (:revisions g) [oid])
     :concept-origins (select-keys (:concept-origins g)
                                   (into [] (map (fn [[k c]] [(first k) (:concept-id c)])) concepts))
     :ontologies (select-keys (:ontologies g) [oid])}))
(defn- join-selections [a b]
  (-> a
      (update :concepts merge (:concepts b))
      (update :revisions merge (:revisions b))
      (update :edges merge (:edges b))
      (update :concept-origins merge (:concept-origins b))
      (update :ontologies #(merge-with merge % (:ontologies b)))))
(defn concepts-state
  "The state of the named concepts of the ontologies and the relationships incident to them,
   each selected from its ontology's one stable projection and carrying its policies: one
   check of the store for changes per ontology, whatever the number of concepts named."
  [ctx oids uris]
  (let [named (into [] (distinct) uris)]
    (reduce (fn [joined oid]
              (join-selections
               joined
               (with-policies ctx (selection (graph-state ctx #{oid} nil) oid (mapv #(vector oid %) named)) #{oid} nil)))
            {} (sort-by str oids))))
(defn point-state
  "The state of one concept, by URI, selected from the ontology's one stable projection, so a
   process keeps a fixed number of cache entries however many concepts it reads. Policies are
   read only when the concept exists."
  [ctx oid uri]
  (let [s (selection (graph-state ctx #{oid} nil) oid [[oid uri]])]
    (if (seq (:concepts s)) (with-policies ctx s #{oid} nil) s)))
(defn schema-state
  "The ontology's definition, classes and predicate policies, without reading its concepts or
   relationships: the work follows the schema events, not the size of the graph."
  [ctx oid]
  (projection/project ctx :ontology.graph/policies (queries policy-events #{oid} :ontology nil)))
(defn point-id-state
  "The state of one concept, by id, with its :concept-key; the ontology's id index follows the
   concept through renames and merges."
  [ctx oid concept-id]
  (let [g (graph-state ctx #{oid} nil)
        key (first (filter #(= concept-id (get-in g [:concepts % :concept-id]))
                           (get-in g [:indexes :concept-ids [oid concept-id]])))
        s (selection g oid (if key [key] []))]
    (assoc (if key (with-policies ctx s #{oid} nil) s) :concept-key key)))
(defn relationship-state [ctx oid]
  (with-policies ctx
    (projection/project ctx :ontology.graph/relationships
                        [{:types events :tags #{[:ontology-relationships oid]}}]) #{oid} nil))
(defn- connected-state [ctx initial]
  (loop [ids initial]
    (let [s (graph-state ctx ids nil)
          dependencies (set (mapcat #(keys (get-in s [:indexes :connections %])) ids))
          expanded (set/union ids dependencies)]
      (if (= ids expanded) (assoc s :read-ontology-ids ids)
          (recur expanded)))))
(defn read-events [ctx]
  (projection/authorize! ctx)
  (into [] (es/read (:event-store ctx) {:tenant-id (:tenant-id ctx) :types events})))
(defn read-changes-after
  "The ontology's graph events after the given event id (all of them for nil), oldest first."
  [ctx oid after]
  (projection/authorize! ctx)
  (into [] (es/read (:event-store ctx)
                    (cond-> {:tenant-id (:tenant-id ctx) :types events :tags #{[:ontology oid]}}
                      after (assoc :after after)))))
(defn read-head
  "The id of the last graph event in the tenant's history, or nil for an empty history."
  [ctx]
  (:event/id (first (into [] (es/read (:event-store ctx)
                                      {:tenant-id (:tenant-id ctx) :types events :reverse? true :limit 1})))))
(defn read-state-for
  "Graph state connected to the given ontology IDs, with the read position it was taken at.
   The position is read first, so the state is at least as new as the position."
  [ctx ids]
  (projection/authorize! ctx)
  (let [head (read-head ctx)]
    (assoc (connected-state ctx (set ids)) :read-head head)))
(defn read-state [ctx]
  (trace/span :ontology.trace/load-state
    (projection/authorize! ctx)
    (if-let [command (:command ctx)]
      (read-state-for ctx (remove nil? [(or (:ontology-id command) (:source-ontology-id command))
                                        (:target-ontology-id command)]))
      (let [ids (:ontology/ids ctx)]
        (with-policies ctx (graph-state ctx ids nil) ids nil)))))
(defn state-at [ctx oid requested-revision]
  (if (nil? requested-revision)
    (read-state (assoc ctx :ontology/ids #{oid}))
    (let [metadata (metadata-state ctx oid)
          event-id (when (pos-int? requested-revision) (get-in metadata [:revision-events oid requested-revision]))]
      (when-not event-id (throw (ex-info "Graph revision not found"
                                      {:cognitect.anomalies/category :cognitect.anomalies/not-found
                                       :cognitect.anomalies/message "Graph revision not found"
                                       :revision requested-revision})))
      (with-policies ctx (graph-state ctx #{oid} event-id) #{oid} event-id))))

(def ^:dynamic *edge-views-computed*
  "A seam for tests: when bound to a function, it is called each time the views of a stored
   relationship are derived. Unbound by default."
  nil)
(defn edge-views [state e]
  (when *edge-views-computed* (*edge-views-computed*))
  (let [policy (get-in state [:ontologies (:source-ontology-id e) :predicate-policies (:predicate e)])]
    (cond-> [e]
      (or (:symmetric? policy) (:inverse policy))
      (conj (assoc e :source-ontology-id (:target-ontology-id e)
                     :target-ontology-id (:source-ontology-id e)
                     :source-uri (:target-uri e) :target-uri (:source-uri e)
                     :predicate (or (:inverse policy) (:predicate e)))))))

(defn- logical-edges [state]
  (->> (:edges state) vals
       (mapcat #(edge-views state %))
       (reduce (fn [m e] (assoc m (edge-key e) e)) {}) vals))
(defn relationships [state oid]
  (->> (logical-edges state)
       (filter #(or (= oid (:source-ontology-id %)) (= oid (:target-ontology-id %))))
       (sort-by edge-key) vec))
(defn- adjacency [state]
  (reduce (fn [index e]
            (let [source [(:source-ontology-id e) (:source-uri e)]
                  target [(:target-ontology-id e) (:target-uri e)] predicate (:predicate e)]
              (cond-> (update-in index [source :relations predicate] (fnil conj #{}) target)
                (= predicate "skos:broader") (update-in [source :broader] (fnil conj #{}) (:target-uri e))
                (= predicate "skos:broader") (update-in [target :narrower] (fnil conj #{}) (:source-uri e))
                (= predicate "skos:related") (update-in [source :related] (fnil conj #{}) (:target-uri e)))))
          {} (logical-edges state)))
(def ^:dynamic *record-built*
  "A seam for tests: when bound to a function, it is called with the key of every concept record a
   read builds, so a test can assert which reads build records. Unbound by default."
  nil)
(defn- concept-record-view [key c relations]
  (when *record-built* (*record-built* key))
  (merge c
         {:broader #{} :narrower #{} :related #{} :relations {}}
         relations))
(defn concept-view [state key]
  (when-let [c (get-in state [:concepts key])]
    (concept-record-view key c (get (adjacency state) key))))
(defn- by-position
  "Compare the positions of two events, an absent position first."
  [a b]
  (cond (= a b) 0 (nil? a) -1 (nil? b) 1 (uuid/< a b) -1 :else 1))
(defn- ordering
  "The comparator of [key concept] entries for an order: :uri (the default), or :oldest or
   :newest by the position of the event that created each concept, ties by key."
  [state order]
  (let [position (fn [[[oid _] c]] (get-in state [:concept-origins [oid (:concept-id c)]]))]
    (case order
      (nil :uri) #(compare (key %1) (key %2))
      :oldest (fn [a b] (let [c (by-position (position a) (position b))] (if (zero? c) (compare (key a) (key b)) c)))
      :newest (fn [a b] (let [c (by-position (position b) (position a))] (if (zero? c) (compare (key a) (key b)) c))))))
(defn concepts
  ([state] (concepts state {}))
  ([state {:keys [ids scope broader-uri order]}]
   (let [index (adjacency state)]
     (->> (:concepts state)
          (filter (fn [[[oid _] c]] (and (or (nil? ids) (contains? ids oid)) (or (nil? scope) (= scope (:scope c))))))
          (sort (ordering state order))
          (map (fn [[key c]] (concept-record-view key c (get index key))))
          (filter #(or (nil? broader-uri) (contains? (:broader %) broader-uri))) vec))))

;; ================================================================================
;; Selecting keys before building records
;; ================================================================================
(defn- incident-edges
  "The stored relationships incident to a concept, through the concept-edge index; a state without
   indexes (a selection of named concepts) holds only incident edges and is scanned."
  [state key]
  (if (contains? state :indexes)
    (keep #(get-in state [:edges %]) (get-in state [:indexes :concept-edges key]))
    (filter #(or (= key [(:source-ontology-id %) (:source-uri %)])
                 (= key [(:target-ontology-id %) (:target-uri %)]))
            (vals (:edges state)))))

(defn incident-views
  "The distinct views a read shows of the relationships incident to the concept, in either
   direction, read through its entries in the concept-edge index."
  [state key]
  (->> (incident-edges state key)
       (mapcat #(edge-views state %))
       (reduce (fn [views view] (assoc views (edge-key view) view)) {})
       vals))

(defn degree
  "The number of relationships reads show for the concept, in either direction."
  [state key]
  (count (incident-views state key)))

(defn- adjacency-entry
  "What `adjacency` holds for one concept, from the views incident to it."
  [views key]
  (reduce (fn [entry view]
            (let [source [(:source-ontology-id view) (:source-uri view)]
                  target [(:target-ontology-id view) (:target-uri view)]
                  predicate (:predicate view)
                  entry (if (= source key)
                          (cond-> (update-in entry [:relations predicate] (fnil conj #{}) target)
                            (= predicate "skos:broader") (update :broader (fnil conj #{}) (:target-uri view))
                            (= predicate "skos:related") (update :related (fnil conj #{}) (:target-uri view)))
                          entry)]
              (cond-> entry
                (and (= target key) (= predicate "skos:broader")) (update :narrower (fnil conj #{}) (:source-uri view)))))
          nil views))

(defn concept-record
  "The record a read shows of one concept, built from its own incident relationships alone."
  [state key]
  (when-let [c (get-in state [:concepts key])]
    (concept-record-view key c (adjacency-entry (incident-views state key) key))))

(defn concept-records
  "The records of the concepts at keys, in that order. A read that builds a quarter or more of the
   state's concepts derives every concept's relationship views in one pass over the
   relationships; a smaller one builds each record from its own incident relationships."
  [state keys]
  (if (>= (* 4 (count keys)) (count (:concepts state)))
    (let [index (adjacency state)]
      (mapv #(concept-record-view % (get-in state [:concepts %]) (get index %)) keys))
    (mapv #(concept-record state %) keys)))

(defn concept-keys
  "The keys of the concepts a selection picks, in its order, without building a record.
   :ids, :scope and :broader-uri select as `concepts` does; `accept?`, when given, is a predicate
   of a concept's key and stored map that further selects. The order is :uri (the default),
   :oldest, :newest or :degree (most connected first, ties by key)."
  [state {:keys [ids scope broader-uri order]} accept?]
  (let [broader? (fn [key] (contains? (:broader (adjacency-entry (incident-views state key) key)) broader-uri))
        entries (into [] (filter (fn [[[oid _ :as key] c]]
                                   (and (or (nil? ids) (contains? ids oid))
                                        (or (nil? scope) (= scope (:scope c)))
                                        (or (nil? accept?) (accept? key c))
                                        (or (nil? broader-uri) (broader? key)))))
                      (:concepts state))]
    (if (= :degree order)
      (let [degrees (into {} (map (fn [[key _]] [key (degree state key)])) entries)]
        (mapv key (sort-by (fn [[key _]] [(- (degrees key)) key]) entries)))
      (mapv key (sort (ordering state order) entries)))))
