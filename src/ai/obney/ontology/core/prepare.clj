(ns ai.obney.ontology.core.prepare
  "Prepare library operations as batches against current state without recording anything,
   and combine the guards of prepared work into the single check one Grain append allows."
  (:require [ai.obney.ontology.core :as core]
            [ai.obney.ontology.core.commands :as commands]
            [ai.obney.ontology.core.constraints :as constraints]
            [ai.obney.ontology.core.footprint :as footprint]
            [ai.obney.ontology.core.errors :as errors]
            [ai.obney.ontology.core.operations :as operations]
            [ai.obney.ontology.core.state :as state]
            [clojure.set :as set]))

;; =============================================================================
;; Guards
;; =============================================================================
(defn- leaves
  "The guards a (possibly merged) guard was built from. A merged guard's own query is a
   superset read; only its leaves carry meaning."
  [guard]
  (if-let [children (:guards guard)] (mapcat leaves children) [guard]))

(defn- id<
  "Event IDs are time-ordered UUIDs. The stores compare their canonical lowercase text
   (SQLite) or unsigned bytes (memory); both give the same order as comparing the text."
  [a b]
  (neg? (compare (str a) (str b))))

(defn- view
  "What one guard would have read from the combined events: its types, tags, position,
   then its as-of bound, ordering and limit."
  [{:keys [types tags after as-of limit reverse?]} events]
  (cond->> events
    types (filter #(contains? types (:event/type %)))
    (seq tags) (filter #(set/subset? tags (:event/tags %)))
    after (filter #(id< after (:event/id %)))
    as-of (remove #(id< as-of (:event/id %)))
    reverse? reverse
    limit (take limit)))

(defn merge-guards
  "Combine guards into the single check one Grain append allows. The result rejects exactly
   when at least one of its guards would, and can itself be merged again. A guard without
   :after (prepared against an empty history) covers all history, and so does a merge
   containing one. Types, tags, read positions, as-of bounds, limits and ordering apply to
   each guard's own view, never to the combined read."
  [& guards]
  (let [all (vec (mapcat leaves guards))]
    (errors/require! (seq all) "At least one guard is required")
    (doseq [g all]
      (errors/require! (fn? (:predicate-fn g)) "Every guard must carry a predicate"))
    (let [types (when (every? :types all) (apply set/union (map :types all)))
          tags (apply set/intersection (map #(set (:tags %)) all))
          after (when (every? :after all) (reduce #(if (id< %2 %1) %2 %1) (map :after all)))]
      (cond-> {:guards all
               :predicate-fn (fn [events]
                               (let [events (into [] events)]
                                 (every? (fn [g] ((:predicate-fn g) (view g events))) all)))}
        after (assoc :after after)
        (seq types) (assoc :types types)
        (seq tags) (assoc :tags tags)))))

;; =============================================================================
;; Staging
;; =============================================================================
(defn- anomaly! [anomaly]
  (throw (ex-info (:cognitect.anomalies/message anomaly) anomaly)))

(defn- stage-validated
  "Stage an operation whose arguments passed validation against the batch's state, and
   return the batch with its events applied, its result recorded and its guard added."
  [ctx batch {:keys [command-name request]}]
  (let [_ (some->  (operations/request-anomaly command-name request) anomaly!)
        command (operations/->command command-name request)
        {:keys [oid request-id change]} (commands/operation-plan command-name command
                                                                 (operations/semantic-resolution ctx command-name request))
        explicit? (or (contains? request :request-id) (some? (:contribution-id request)))
        cached (when explicit? (state/read-request ctx oid request-id))
        result (commands/prepare-change (:state batch) command oid request-id cached change {:defer-restrictions? true})]
    (when (:cognitect.anomalies/category result) (anomaly! result))
    (let [events (:command-result/events result)]
      (cond-> (-> batch
                  (update :state #(reduce state/apply-event % events))
                  (update :events into events)
                  (update :results (fnil conj []) (:command-result/data result))
                  (update :scope #(constraints/merge-scopes (or % constraints/no-scope) (::commands/restriction-scope result)))
                  (update :schema-ontologies (fnil into #{}) (::commands/schema-ontologies result)))
        (:command-result/cas result) (update :guards (fnil conj []) (:command-result/cas result))))))

(defn stage-operation
  "Validate one operation exactly as its single form would, then stage it against the
   batch's state. The one path every operation takes, whether single, batched or part of
   a vocabulary."
  [ctx batch operation args]
  (stage-validated ctx batch (core/validated-command operation args)))

(defn- operation-ids [{:keys [request]}]
  (set (remove nil? [(or (:ontology-id request) (:source-ontology-id request)) (:target-ontology-id request)])))

(defn- check-operations! [operations]
  (errors/require! (sequential? operations) "Operations must be a vector of [operation args]")
  (doseq [op operations]
    (errors/require! (and (sequential? op) (= 2 (count op)) (keyword? (first op)))
                     "Each operation must be [operation args]")))

(defn prepare
  "Validate a batch of library operations as one change against current state, recording
   nothing. Returns a Grain command result: the events, each operation's result and one
   guard. With prior (an earlier prepared result), the operations see the earlier events
   and the result carries both batches' events, results and one guard covering both."
  [ctx operations prior]
  (errors/call ctx
    (fn []
      (check-operations! operations)
      (let [prepared (when prior
                       (when (:cognitect.anomalies/category prior) (anomaly! prior))
                       (or (::prepared prior) (errors/fail! :cognitect.anomalies/incorrect "Prior is not a prepared batch")))
            checked (mapv (fn [[operation args]] (core/validated-command operation args)) operations)
            ids (into (set (:read-ids prepared)) (mapcat operation-ids) checked)
            ctx (dissoc ctx :command :ontology/ids)
            fresh (state/read-state-for ctx ids)
            head (if prepared (:read-head prepared) (:read-head fresh))
            start {:state (reduce state/apply-event (assoc fresh :read-head head) (:command-result/events prior))
                   :events (vec (:command-result/events prior))
                   :results (vec (get-in prior [:command-result/data :results]))}
            batch (reduce #(stage-validated ctx %1 %2) start checked)
            own (vals (into {} (map (juxt #(dissoc % :predicate-fn) identity)) (:guards batch)))
            _ (when (seq (:schema-ontologies batch)) (commands/check-schema! (:state batch) (:schema-ontologies batch)))
            counted-by-restrictions (commands/check-restrictions! (:state batch) (:scope batch constraints/no-scope))
            counted (when (some seq (vals (:reads counted-by-restrictions)))
                      (commands/footprint-guard (:state batch) nil (footprint/with-reads footprint/empty-footprint (:reads counted-by-restrictions))))
            guards (concat (some-> (:command-result/cas prior) vector) own (some-> counted vector))
            guard (cond (next guards) (apply merge-guards guards)
                        (seq guards) (first guards)
                        :else (commands/mutation-guard (:state batch) ::batch nil))]
        {:command-result/events (:events batch)
         :command-result/data {:results (:results batch)}
         :command-result/cas guard
         ::prepared {:read-ids ids :read-head head}}))))
