(ns ai.obney.ontology.grain
  "Compose validated graph writes with a host command's events in one Grain append."
  (:require [ai.obney.ontology.core.commands :as commands]
            [ai.obney.ontology.core.errors :as errors]
            [ai.obney.ontology.core.prepare :as prepare]
            [ai.obney.ontology.core.state :as state]
            [ai.obney.ontology.core.api-schemas :as api]
            [malli.core :as m]
            [malli.util :as mu]))

(def ^:private vocabulary
  [:map {:closed true}
   [:ontology [:map {:closed true} [:request-id :uuid] [:name ::api/nonblank-string]
               [:description {:optional true} :string] [:base-uri {:optional true} :string]
               [:version {:optional true} :string] [:license {:optional true} :string]
               [:creator {:optional true} :string] [:prefixes {:optional true} [:map-of :string :string]]
               [:scope {:optional true} ::api/scope] [:predicate-policies {:optional true} ::api/policies]]]
   [:concepts [:vector ::api/concept-definition]]
   [:relationships [:vector [:map {:closed true} [:source-uri ::api/nonblank-string]
                             [:target-uri ::api/nonblank-string] [:predicate ::api/nonblank-string]
                             [:metadata {:optional true} ::api/relationship-metadata]]]]])

(defn- field-set [schema] (set (mu/keys (m/deref (m/schema schema)))))

(defn- reject-unsupported!
  "Name any field the vocabulary request carries outside its schema."
  [request]
  (let [top (m/deref (m/schema vocabulary))
        child (fn [k] (->> (m/children top) (filter #(= k (first %))) first last m/deref))
        check (fn [value allowed label]
                (when (map? value) (errors/reject-unsupported! value allowed label)))]
    (check request (set (mu/keys top)) "vocabulary")
    (check (:ontology request) (set (mu/keys (child :ontology))) "vocabulary ontology")
    (when (sequential? (:concepts request))
      (doseq [c (:concepts request)]
        (check c (field-set ::api/concept-entry) "vocabulary concept entry")))
    (when (sequential? (:relationships request))
      (let [allowed (set (mu/keys (m/deref (first (m/children (child :relationships))))))]
        (doseq [r (:relationships request)] (check r allowed "vocabulary relationship entry"))))))

(defn prepare-vocabulary
  "Prepare an idempotent graph vocabulary for a Grain command. Supply an :ontology
   create request with a stable :request-id, a vector of :concepts, and a vector of
   :relationships with :source-uri, :predicate and :target-uri in that graph.
   Existing concepts and edges are retained. Put new parents before their children
   or supply hierarchy edges separately. Returns a Grain command result or anomaly.
   An unsupported field anywhere in the request is rejected by name; concept
   entries accept the create-concept! fields. The host must append the returned events AND honor the CAS in the same commit."
  [ctx {:keys [ontology concepts relationships] :as request}]
  (errors/call ctx
    (fn []
      (let [key (:request-id ontology)
            _ (reject-unsupported! request)
            _ (errors/require! (m/validate vocabulary request) "Invalid vocabulary request")
            ctx (dissoc ctx :command :ontology/ids)
            head (state/read-head ctx)
            prior (state/read-request ctx nil key)
            existing-id (get-in prior [:result :ontology-id])
            initial (when existing-id (state/read-state-for ctx [existing-id]))
            stage #(prepare/stage-operation ctx %1 %2 %3)
            graph (stage {:state initial :events []} :create-ontology ontology)
            oid (get-in graph [:results 0 :ontology-id])
            nodes (reduce (fn [batch c]
                            (if (get-in batch [:state :concepts [oid (:uri c)]]) batch
                                (stage batch :create-concept (assoc c :ontology-id oid))))
                          graph concepts)
            complete (reduce (fn [batch edge]
                               (let [edge (assoc edge :source-ontology-id oid :target-ontology-id oid)]
                                 (if (some #(= (state/edge-key edge) (state/edge-key %))
                                           (state/relationships (:state batch) oid)) batch
                                     (stage batch :create-relationship edge))))
                             nodes relationships)]
        {:command-result/events (:events complete)
         :command-result/data {:ontology-id oid}
         :command-result/cas (commands/mutation-guard (or initial {:read-head head}) existing-id key)}))))

(defn prepare
  "Validate a batch of library operations as one change against current state, recording
   nothing. operations is a vector of [operation args]: :create-ontology, :create-concept,
   :update-concept, :delete-concept, :rename-concept, :merge-concepts, :create-relationship,
   :update-relationship, :retract-relationship, :register-predicate, :declare-class,
   :update-class, :update-predicate, :update-ontology and :import-contribution.
   An :import-contribution takes the :on-existing and :on-deleted options of the single form,
   and its result carries :conflicts, :deleted and :redirected; a deletion earlier in the same
   batch is reported without :deleted-by, because no event is recorded yet.
   args is the single operation's request, with its positional identifiers (:ontology-id,
   :concept-id, :relationship-id) in the map. Any invalid operation rejects the whole batch.
   Returns a Grain command result: :command-result/events, :command-result/data
   {:results [...]} in operation order, and one guard as :command-result/cas.
   With prior, an earlier prepared result, the operations see the earlier events and the
   result carries the events and results of both, under one guard covering both.
   A guard prepared against an empty history has no :after and covers all history.
   Exactly-once restrictions are checked once per prepared batch, against the state the
   batch leaves, so operations inside it may pass through states that break them, such as a
   chapter created before its relationship. A chained batch is checked against its own final
   state, which includes the prior batch, so each prepared batch satisfies them on its own.
   A batch that changes a class or a property's rules (:update-class, :update-predicate) is
   checked the same way, once, over the whole graph it leaves: a hierarchy that cycles, a
   class whose instances fall under two disjoint classes, a relationship that breaks a
   rule and an instance that breaks a restriction are all reported together as the
   :violations of one rejection. A batch may therefore change the schema first and fix the
   data after, or the reverse. An ordinary batch scans nothing.
   The guard conflicts only with concurrent changes that overlap what the batch read
   or changed. Predicate registration, schema changes, ontology metadata updates, imports
   that resolve by label or by meaning or carry schema records or raw statements, and any
   write pinned to an expected revision conflict with every concurrent change to their
   ontologies. Every footprint also conflicts with a concurrent predicate registration,
   schema change or ontology metadata update.
   Results carry no :revision: an ontology's revision counts appends, and the host's
   append has not happened yet. Read the revision of the append from the log afterwards.
   The host must append the events AND honor the guard in the same append."
  ([ctx operations] (prepare ctx operations nil))
  ([ctx operations prior] (prepare/prepare ctx operations prior)))

(defn merge-guards
  "Combine guards into the single check one Grain append allows. The result rejects
   exactly when at least one input would, and can itself be merged again. A guard
   without :after (prepared against an empty history) covers all history, and so does a
   merge containing one. Types, tags, read positions, as-of bounds, limits and ordering
   apply to each guard's own view, never to the combined read."
  [& guards]
  (try (apply prepare/merge-guards guards)
       (catch clojure.lang.ExceptionInfo e
         (if (:cognitect.anomalies/category (ex-data e)) (ex-data e) (throw e)))))
