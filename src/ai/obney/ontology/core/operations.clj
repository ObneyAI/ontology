(ns ai.obney.ontology.core.operations
  "Ontology operations: command dispatch, graph reads, imports, export, and search."
  (:refer-clojure :exclude [ancestors descendants])
  (:require [ai.obney.ontology.core.errors :as errors]
            [ai.obney.ontology.core.commands :as commands]
            [ai.obney.ontology.core.analysis :as analysis]
            [ai.obney.ontology.core.constraints :as constraints]
            [ai.obney.ontology.core.schemas]
            [ai.obney.ontology.core.state :as state]
            [ai.obney.ontology.core.entity-resolver :as entity-resolver]
            [ai.obney.ontology.core.graph :as graph]
            [ai.obney.ontology.core.paging :as paging]
            [ai.obney.ontology.core.graph-evolver :as graph-evolver]
            [ai.obney.ontology.core.index-layer :as index-layer]
            [ai.obney.ontology.core.lossless :as lossless]
            [ai.obney.ontology.core.rdf :as rdf]
            [ai.obney.ontology.reranker :as reranker]
            [ai.obney.grain.command-processor-v2.interface :as cp]
            [ai.obney.grain.command-processor-v2.interface.schemas :as command-schema]
            [malli.core :as m]
            [malli.error :as me]
            [ai.obney.grain.time.interface :as time]
            [clojure.string :as str]
            [clojure.set :as set]))

(def command-names
  {:create-ontology :ontology/create-ontology
   :create-concept :ontology/create-concept
   :update-concept :ontology/update-concept
   :delete-concept :ontology/delete-concept
   :rename-concept :ontology/rename-concept
   :merge-concepts :ontology/merge-concepts
   :create-relationship :ontology/create-relationship
   :update-relationship :ontology/update-relationship
   :retract-relationship :ontology/retract-relationship
   :register-predicate :ontology/register-predicate
   :declare-class :ontology/declare-class
   :update-class :ontology/update-class
   :update-predicate :ontology/update-predicate
   :update-ontology :ontology/update-ontology
   :import-contribution :ontology/import-contribution
   :import-export :ontology/import-export})

(defn command-request
  "The request map a single operation sends its command, from its request and positional
   identifiers (:ontology-id, :concept-id, :relationship-id) gathered in args."
  [operation args]
  (let [normalize (fn [request ks] (reduce (fn [r k] (cond-> r (contains? r k) (update k state/normalize-id)))
                                           request ks))]
    (case operation
      :create-relationship (normalize args [:source-ontology-id :target-ontology-id])
      (normalize args [:ontology-id]))))

(defn request-anomaly
  "The anomaly a request's envelope fields earn, if any."
  [command-name request]
  (let [import? (contains? #{:ontology/import-contribution :ontology/import-export} command-name)]
    (cond
      (and import? (contains? request :request-id))
      {:cognitect.anomalies/category :cognitect.anomalies/incorrect
       :cognitect.anomalies/message "Imports use contribution-id, not request-id"}

      (and (contains? request :request-id) (not (uuid? (:request-id request))))
      {:cognitect.anomalies/category :cognitect.anomalies/incorrect
       :cognitect.anomalies/message "Request ID must be a UUID"}

      (and (contains? request :expected-revision) (not (int? (:expected-revision request))))
      {:cognitect.anomalies/category :cognitect.anomalies/incorrect
       :cognitect.anomalies/message "Expected revision must be an integer"})))

(defn ->command
  "The command a request becomes: its retry key moves to the command identifier."
  [command-name request]
  (assoc (dissoc request :request-id)
         :command/id (or (:request-id request) (random-uuid))
         :command/timestamp (time/now)
         :command/name command-name))

(defn schema-anomaly
  "The anomaly Grain's command processor returns for a command that fails its registered command
   schema, or nil. A single operation is validated this way when it is dispatched, so a batch
   operation validates its command the same way."
  [command-name command]
  (when-not (and (m/validate command-name command) (m/validate ::command-schema/command command))
    {:cognitect.anomalies/category :cognitect.anomalies/incorrect
     :cognitect.anomalies/message "Invalid Command: Failed Schema Validation"
     :error/explain (me/humanize (or (m/explain command-name command)
                                     (m/explain ::command-schema/command command)))}))

(defn- with-revision
  "Report the revision the request's own append reached, read from the log. Writers never
   stamp revisions: concurrent writes and retries each read the revision of the append
   that recorded them."
  [ctx command-name command result]
  (let [{:keys [oid request-id]} (commands/operation-plan command-name command)
        [request-ontology request] (or (::commands/original-request (meta result)) [oid request-id])
        revision (when (:ontology-id result)
                   (state/request-revision ctx request-ontology request (:ontology-id result)))]
    (cond-> (dissoc result :revision) revision (assoc :revision revision))))

(defn semantic-resolution
  "What an import's similarity matching reads, prepared from the context before the import is
   planned: nil for any other command, and for an import whose policy has no similarity threshold.
   A threshold the context has no vector index for is rejected."
  [ctx command-name request]
  (when (contains? #{:ontology/import-contribution :ontology/import-export} command-name)
    (let [policy (:resolution-policy request)]
      (commands/check-resolution-policy! policy)
      (index-layer/semantic-resolution ctx (:ontology-id request) policy))))

(defn- dispatch! [ctx command-name request]
  (or (request-anomaly command-name request)
      (let [command (->command command-name request)
            semantic (semantic-resolution ctx command-name request)
            result (cp/process-command (cond-> (assoc ctx :command command)
                                         semantic (assoc :ontology/semantic-resolution semantic)))]
        (if-let [exception (::commands/exception result)]
          (throw exception)
          (if (:cognitect.anomalies/category result)
            result
            (with-revision ctx command-name command (:command-result/data result)))))))

(defn create-ontology! [ctx params]
  (dispatch! ctx :ontology/create-ontology (command-request :create-ontology params)))
(defn create-concept! [ctx ontology-id concept]
  (dispatch! ctx :ontology/create-concept (command-request :create-concept (assoc concept :ontology-id ontology-id))))
(defn- concept-command! [ctx operation ontology-id concept-id request]
  (dispatch! ctx (command-names operation)
             (command-request operation (assoc request :ontology-id ontology-id :concept-id concept-id))))
(defn update-concept! [ctx ontology-id concept-id request]
  (concept-command! ctx :update-concept ontology-id concept-id request))
(defn delete-concept! [ctx ontology-id concept-id request]
  (concept-command! ctx :delete-concept ontology-id concept-id request))
(defn merge-concepts! [ctx ontology-id concept-id request]
  (concept-command! ctx :merge-concepts ontology-id concept-id request))
(defn rename-concept! [ctx ontology-id concept-id request]
  (concept-command! ctx :rename-concept ontology-id concept-id request))
(defn create-relationship! [ctx edge]
  (dispatch! ctx :ontology/create-relationship (command-request :create-relationship edge)))
(defn- relationship-command! [ctx operation ontology-id relationship-id request]
  (dispatch! ctx (command-names operation)
             (command-request operation (assoc request :ontology-id ontology-id :relationship-id relationship-id))))
(defn update-relationship! [ctx ontology-id relationship-id request]
  (relationship-command! ctx :update-relationship ontology-id relationship-id request))
(defn retract-relationship! [ctx ontology-id relationship-id request]
  (relationship-command! ctx :retract-relationship ontology-id relationship-id request))
(defn register-predicate! [ctx ontology-id request]
  (dispatch! ctx :ontology/register-predicate (command-request :register-predicate (assoc request :ontology-id ontology-id))))
(defn declare-class! [ctx ontology-id request]
  (dispatch! ctx :ontology/declare-class (command-request :declare-class (assoc request :ontology-id ontology-id))))
(defn update-class! [ctx ontology-id request]
  (dispatch! ctx :ontology/update-class (command-request :update-class (assoc request :ontology-id ontology-id))))
(defn update-predicate! [ctx ontology-id request]
  (dispatch! ctx :ontology/update-predicate (command-request :update-predicate (assoc request :ontology-id ontology-id))))
(defn update-ontology! [ctx ontology-id request]
  (dispatch! ctx :ontology/update-ontology (command-request :update-ontology (assoc request :ontology-id ontology-id))))
(defn import-contribution! [ctx ontology-id request]
  (dispatch! ctx :ontology/import-contribution (command-request :import-contribution (assoc request :ontology-id ontology-id))))

(def graph-event-types state/events)

(defn get-ontology [ctx oid]
  (let [oid (state/normalize-id oid) s (state/metadata-state ctx oid)]
    (when-let [o (get-in s [:ontologies oid])] (assoc o :revision (state/revision s oid)))))
(defn list-ontologies
  ([ctx] (let [s (state/metadata-state ctx nil)]
           (mapv #(assoc % :revision (state/revision s (:ontology-id %)))
                 (sort-by (comp str :ontology-id) (vals (:ontologies s)))))))
(defn ontology-exists? [ctx oid] (boolean (get-ontology ctx oid)))
(defn get-revision [ctx oid]
  (:revision (get-ontology ctx oid)))

(defn- import-export!
  "Import a library export as one command: the schema it declares and its concepts, relationships and
   the statements the reader did not understand are one append, one guard and one revision."
  [ctx ontology-id request {:keys [concepts relationships classes policies rdf-triples]}]
  (dispatch! ctx :ontology/import-export
             (command-request :import-export
                              (cond-> (merge (dissoc request :content)
                                             {:ontology-id ontology-id :concepts concepts
                                              :classes classes :policies policies})
                                (seq relationships) (assoc :relationships relationships)
                                (seq rdf-triples) (assoc :rdf-triples rdf-triples)))))

(defn- library-export
  "The statements of content when it is an export this library wrote, else nil. Content that does
   not mention the export's format statement is never parsed here."
  [content]
  (when (and (string? content) (str/includes? content (lossless/lib "format")))
    (let [triples (rdf/parse-ntriples content)]
      (when (lossless/export? triples) triples))))

(defn import-rdf!
  "Import the supported N-Triples subset without any model or workflow. An export this library
   wrote is read back as the graph it holds; any other RDF imports as concepts and statements."
  [ctx ontology-id {:keys [content source] :as request}]
  (if-let [triples (library-export content)]
    (import-export! ctx ontology-id request (lossless/read-export triples))
    (let [parsed (rdf/extract-concepts-from-rdf (:source-id source) content {})
          concepts (mapv #(-> % (assoc :description (:definition %) :scope (:entity-type %))
                              (dissoc :definition)) (:concepts parsed))]
      (import-contribution! ctx ontology-id (merge (dissoc request :content) parsed {:concepts concepts})))))

(defn- class-acceptor
  "A predicate of a concept's key and stored map for the class selection of a read: the instances of
   the classes asked for (and of their sub-classes), none of the instances of the classes excluded;
   nil when the read selects by no class."
  [s {:keys [class classes exclude-classes]}]
  (let [closure-of (fn [[oid _] c] (constraints/closure (constraints/classes-of s oid) (constraints/concept-class c)))
        wanted (when (or class (seq classes)) (into #{} (map constraints/class-name) (cond-> (vec classes) class (conj class))))
        unwanted (when (seq exclude-classes) (into #{} (map constraints/class-name) exclude-classes))]
    (when (or wanted unwanted)
      (fn [key c]
        (let [closure (closure-of key c)]
          (and (or (nil? wanted) (boolean (some closure wanted)))
               (or (nil? unwanted) (not-any? unwanted closure))))))))

(defn- paged-ontology
  "The one ontology a paged read reads, or nil when it reads none or several: only a read of one
   ontology has a cursor."
  [ids after]
  (let [oid (when (= 1 (count ids)) (first ids))]
    (errors/require! (or oid (nil? after)) "A cursor pages the read of one ontology")
    oid))

(defn- selected-concepts
  "The state a selection of concepts reads and the keys it picks, in order, built from no record.
   A selection with a cursor reads the revision the cursor names."
  [ctx {:keys [ontology-id ontology-ids scope broader-uri uris order after] :as selection}]
  (let [ids (cond ontology-ids (set (map state/normalize-id ontology-ids))
                  ontology-id #{(state/normalize-id ontology-id)})
        oid (paged-ontology ids after)
        cursor (when after (paging/decode :concepts oid after))
        s (cond
            cursor (let [pinned (state/state-at (dissoc ctx :command) oid (:revision cursor))]
                     (cond-> pinned uris (update :concepts select-keys (map #(vector oid %) uris))))
            uris (state/concepts-state (dissoc ctx :command) ids uris)
            :else (state/read-state (assoc (dissoc ctx :command) :ontology/ids ids)))]
    (doseq [id ids] (commands/require-ontology! s id))
    {:state s :oid oid :cursor cursor
     :keys (state/concept-keys s {:ids ids :scope scope :broader-uri broader-uri :order order}
                               (class-acceptor s selection))}))

(defn get-concepts
  ([ctx] (get-concepts ctx {}))
  ([ctx {:keys [order limit] :as selection}]
   (let [{s :state picked :keys :keys [oid cursor]} (selected-concepts ctx selection)
         remaining (cond-> picked cursor (paging/after identity (:key cursor)))
         page (if (and oid limit)
                (paging/page remaining identity limit :concepts oid (or (:revision cursor) (state/revision s oid)))
                (cond->> remaining limit (into [] (take limit))))
         records (state/concept-records s page)]
     (with-meta (if (= :degree order)
                  (mapv (fn [key record] (assoc record :degree (state/degree s key))) page records)
                  records)
                (meta page)))))

(defn count-concepts
  "The number of concepts a selection picks, or with :group-by :class a map from each class to the
   number of its picked concepts. Builds no concept record."
  ([ctx] (count-concepts ctx {}))
  ([ctx {:keys [group-by] :as selection}]
   (let [{s :state picked :keys} (selected-concepts ctx (dissoc selection :group-by))]
     (case group-by
       nil (count picked)
       :class (frequencies (map #(constraints/concept-class (get-in s [:concepts %])) picked))))))

(defn summarize-graph
  "What a reader needs to orient in an ontology, drawn from the graph's indexes and relationships
   and building no concept record: the instance count of each class, the relationship count of
   each property, the attribute keys each class's instances carry, and the most-connected concepts
   (the `top` of them, 10 by default)."
  ([ctx oid] (summarize-graph ctx oid {}))
  ([ctx oid {:keys [top] :or {top 10}}]
   (let [oid (state/normalize-id oid)
         s (state/read-state (assoc (dissoc ctx :command) :ontology/ids #{oid}))
         _ (commands/require-ontology! s oid)
         entries (filter (fn [[[concept-oid _] _]] (= oid concept-oid)) (:concepts s))
         class-of (fn [c] (constraints/concept-class c))
         degrees (into {} (map (fn [[key _]] [key (state/degree s key)])) entries)]
     {:ontology-id oid
      :revision (state/revision s oid)
      :concept-count (count entries)
      :instance-counts (frequencies (map (comp class-of val) entries))
      :relationship-counts (frequencies (map :predicate (state/relationships s oid)))
      :attribute-keys (reduce (fn [acc [_ c]]
                                (update acc (class-of c) (fnil into (sorted-set-by #(compare (str %1) (str %2)))) (keys (:attributes c))))
                              {} entries)
      :most-connected (->> entries
                           (map (fn [[key c]] {:uri (second key) :label (:label c) :class (class-of c) :degree (degrees key)}))
                           (sort-by (juxt (comp - :degree) :uri))
                           (take top) vec)})))
(defn get-concept [ctx oid concept-id]
  (let [oid (state/normalize-id oid)
        s (state/point-id-state ctx oid concept-id)]
    (state/concept-view s (:concept-key s))))
(defn get-concept-by-uri [ctx oid uri]
  (when-not oid (errors/fail! :cognitect.anomalies/incorrect "Concept lookup requires ontology-id"))
  (let [oid (state/normalize-id oid)]
    (state/concept-view (state/point-state ctx oid uri) [oid uri])))
(defn get-concept-map
  ([ctx] (get-concept-map ctx {}))
  ([ctx filters]
   (into {} (map (fn [c] [[(:ontology-id c) (:uri c)] c])) (get-concepts ctx filters))))
(defn- concept-views
  "The distinct views a read shows of the relationships stored with the concept, sorted, read
   through the concept's entry in the concept-edge index: never a scan of the graph's edges."
  [s concept-key]
  (->> (get-in s [:indexes :concept-edges concept-key])
       (keep #(get-in s [:edges %]))
       (mapcat #(state/edge-views s %))
       (reduce (fn [views view] (assoc views (state/edge-key view) view)) {})
       vals
       (sort-by state/edge-key)))

(defn- views-at
  "The views whose subject (:outgoing), object (:incoming) or either (:both) is the concept."
  [views concept-key direction]
  (let [subject? #(= concept-key [(:source-ontology-id %) (:source-uri %)])
        object? #(= concept-key [(:target-ontology-id %) (:target-uri %)])]
    (filterv (case direction :outgoing subject? :incoming object? (some-fn subject? object?)) views)))

(defn- reached
  "The concepts a walk from start reaches over the views of the properties, one side at a time
   (:outgoing or :incoming), each concept expanded once so that a cycle ends the walk. The start
   is never among them: a concept is not related to itself, as no write may relate it so."
  [s start properties side]
  (let [onward (fn [key]
                 (into [] (keep #(when (contains? properties (:predicate %))
                                   (if (= side :outgoing)
                                     [(:target-ontology-id %) (:target-uri %)]
                                     [(:source-ontology-id %) (:source-uri %)])))
                       (views-at (concept-views s key) key side)))]
    (loop [pending [start] expanded #{} found #{}]
      (if-let [key (peek pending)]
        (if (expanded key)
          (recur (pop pending) expanded found)
          (let [next-keys (onward key)]
            (recur (into (pop pending) next-keys) (conj expanded key) (into found next-keys))))
        (disj found start)))))

(defn- inferred
  "The relationships of a transitive property that the walks reach but the views do not state,
   as unstored, marked records from the start (:outgoing) or to it (:incoming)."
  [s start property properties direction stated]
  (->> (for [side (if (= direction :both) [:outgoing :incoming] [direction])
             other (reached s start properties side)
             :let [[[source-oid source-uri] [target-oid target-uri] :as ends]
                   (if (= side :outgoing) [start other] [other start])]
             :when (not (contains? stated ends))]
         [[source-oid source-uri target-oid target-uri]
          {:source-ontology-id source-oid :source-uri source-uri
           :target-ontology-id target-oid :target-uri target-uri
           :predicate property :inferred? true}])
       (into (sorted-map))
       vals vec))

(defn- selected-relationships
  "The state a selection of relationships reads and the views it picks, in order, before any
   paging. A selection with a cursor reads the revision the cursor names."
  [ctx oid {:keys [property concept concepts direction transitive? after] :or {direction :outgoing} :as selection}]
  (let [cursor (when after (paging/decode :relationships oid after))]
    (if (empty? selection)
      (let [s (state/relationship-state ctx oid)]
        (commands/require-ontology! s oid)
        {:state s :views (state/relationships s oid)})
      (let [s (if cursor (state/state-at ctx oid (:revision cursor)) (state/read-state-for ctx #{oid}))
            _ (commands/require-ontology! s oid)
            properties (when property (conj (constraints/refinements s oid property) property))
            views (cond
                    concept (views-at (concept-views s [oid concept]) [oid concept] direction)
                    concepts (->> (into [] (distinct) concepts)
                                  (mapcat #(views-at (concept-views s [oid %]) [oid %] direction))
                                  (reduce (fn [views view] (assoc views (state/edge-key view) view)) {})
                                  vals (sort-by state/edge-key) vec)
                    :else (state/relationships s oid))
            views (cond->> views property (filterv #(contains? properties (:predicate %))))
            views (if transitive?
                    (do (errors/require! (get-in s [:ontologies oid :predicate-policies property :transitive?])
                                         (str property " is not a transitive property"))
                        (let [stated (into #{} (map (juxt (juxt :source-ontology-id :source-uri)
                                                          (juxt :target-ontology-id :target-uri))) views)]
                          (into views (inferred s [oid concept] property properties direction stated))))
                    views)]
        {:state s :cursor cursor :views (vec views)}))))

(defn get-relationships
  ([ctx oid] (get-relationships ctx oid nil))
  ([ctx oid {:keys [limit] :as selection}]
   (let [oid (state/normalize-id oid)
         {s :state :keys [cursor views]} (selected-relationships ctx oid selection)
         remaining (cond-> views cursor (paging/after state/edge-key (:key cursor)))]
     (if (empty? selection)
       views
       (paging/page remaining state/edge-key limit :relationships oid
                    (or (:revision cursor) (state/revision s oid)))))))

(defn count-relationships
  "The number of relationships a selection picks (the size of the read of the same selection), or
   with :group-by :property a map from each property to the number of its relationships."
  ([ctx oid] (count-relationships ctx oid {}))
  ([ctx oid {:keys [group-by] :as selection}]
   (let [oid (state/normalize-id oid)
         {:keys [views]} (selected-relationships ctx oid (dissoc selection :group-by))]
     (case group-by
       nil (count views)
       :property (frequencies (map :predicate views))))))

;; =============================================================================
;; Typed traversal
;; =============================================================================
(defn- property-set
  "The properties a traversal follows: the named ones and their refinements, or nil for every
   property."
  [s oid properties]
  (when (seq properties)
    (into #{} (mapcat #(conj (constraints/refinements s oid %) %)) properties)))

(defn- follow
  "The steps leaving the concept over the given properties (nil for all), as
   {:key :predicate :direction :relationship-id} records sorted by the other end.
   :outgoing follows each view whose subject is the concept, :incoming each view whose object
   is the concept, and :both follows each stored relationship incident to the concept once: by
   its view whose subject is the concept if it has one, otherwise in reverse as stored.
   The concept's relationships are read through the concept-edge index, never by a scan."
  [s concept-key properties direction]
  (let [subject? #(= concept-key [(:source-ontology-id %) (:source-uri %)])
        object? #(= concept-key [(:target-ontology-id %) (:target-uri %)])
        step (fn [view direction]
               {:key (if (= direction :outgoing)
                       [(:target-ontology-id view) (:target-uri view)]
                       [(:source-ontology-id view) (:source-uri view)])
                :predicate (:predicate view) :direction direction
                :relationship-id (:relationship-id view) :metadata (:metadata view)})
        stored (->> (get-in s [:indexes :concept-edges concept-key])
                    (keep #(get-in s [:edges %])))
        steps (case direction
                :outgoing (for [e stored v (state/edge-views s e) :when (subject? v)] (step v :outgoing))
                :incoming (for [e stored v (state/edge-views s e) :when (object? v)] (step v :incoming))
                :both (for [e stored
                            :let [views (state/edge-views s e)
                                  subject (first (filter subject? views))]
                            :when (seq views)]
                        (if subject (step subject :outgoing) (step e :incoming))))]
    (->> steps
         (filter #(or (nil? properties) (contains? properties (:predicate %))))
         distinct
         (sort-by (juxt :key :predicate (comp name :direction) (comp str :relationship-id))))))

(defn- qualified [[ontology-id uri]] {:ontology-id ontology-id :uri uri})

(defn- require-concept!
  "Reject a concept the state does not hold."
  [s [oid uri :as concept-key]]
  (errors/require! (get-in s [:concepts concept-key]) (str "Concept not found: " uri " in " oid)))

(defn neighbours
  [ctx oid {:keys [concept properties direction] :or {direction :outgoing}}]
  (let [oid (state/normalize-id oid)
        s (state/read-state-for ctx #{oid})
        _ (commands/require-ontology! s oid)
        _ (require-concept! s [oid concept])]
    (->> (follow s [oid concept] (property-set s oid properties) direction)
         (mapv #(merge (qualified (:key %)) (select-keys % [:predicate :direction :relationship-id]))))))

(def ^:private default-weights {"skos:broader" 0.9 "skos:narrower" 0.85 "skos:related" 0.7})

(defn- attribute-lookup
  "The value at path in attributes, or nil when any step is absent. A step names a key as a
   keyword or a string, whichever form the attributes carry."
  [attributes path]
  (reduce (fn [m k]
            (if (map? m)
              (let [alt (if (keyword? k) (name k) (keyword k))]
                (cond (contains? m k) (get m k) (contains? m alt) (get m alt) :else (reduced nil)))
              (reduced nil)))
          attributes path))

(defn- relationship-score
  "The number at the path in a relationship's metadata, when it is a finite number; else the
   default score."
  [metadata path default-score]
  (let [value (attribute-lookup metadata path)]
    (if (and (number? value) (Double/isFinite (double value))) (double value) (double default-score))))

(defn- spread
  "Spread activation from seeds over the properties (nil for every property). A nil
   min-activation prunes nothing and a nil max-results caps nothing. A property the weights do
   not name weighs the library's hierarchy default for it (skos:broader, skos:narrower,
   skos:related), else default-weight when one is given, else 1.0. When score-path names a path into relationship metadata, each relationship's activation
   is also scaled by the number there, or by default-score (1.0 unless given) where it has none."
  [ctx oid {:keys [seeds properties weights direction decay max-depth min-activation max-results
                   default-weight score-path default-score]}]
  (let [oid (state/normalize-id oid)
        s (state/read-state-for ctx #{oid})
        _ (commands/require-ontology! s oid)
        properties (property-set s oid properties)
        weight-of (let [merged (merge default-weights weights)] #(double (get merged % (or default-weight 1.0))))
        scale-of (if score-path #(relationship-score (:metadata %) score-path (or default-score 1.0)) (constantly nil))
        seeds (mapv #(vector oid %) seeds)
        reached (loop [queue (into clojure.lang.PersistentQueue/EMPTY
                                   (map (fn [seed] [seed 1.0 0 seed [(second seed)]])) seeds)
                       found (into {} (map (fn [seed] [seed {:score 1.0 :depth 0 :path [(second seed)]
                                                             :source-seed (second seed) :predicate nil}]))
                                   seeds)]
                  (if-let [[key activation depth source-seed path] (peek queue)]
                    (let [queue (pop queue)]
                      (if (< depth max-depth)
                        (let [[queue found]
                              (reduce
                                (fn [[queue found] {:keys [predicate] [_ uri :as to] :key :as step}]
                                  (let [score (* activation (weight-of predicate) (Math/pow decay depth))
                                        score (if score-path (* score (double (scale-of step))) score)]
                                    (if (and (or (nil? min-activation) (> score min-activation))
                                             (or (not (contains? found to)) (> score (:score (found to)))))
                                      (let [path (conj path uri)]
                                        [(conj queue [to score (inc depth) source-seed path])
                                         (assoc found to {:score score :depth (inc depth) :path path
                                                          :source-seed source-seed :predicate predicate})])
                                      [queue found])))
                                [queue found] (follow s key properties direction))]
                          (recur queue found))
                        (recur queue found)))
                    found))]
    (cond->> (->> reached
                  (map (fn [[key r]] (merge (qualified key) r)))
                  (sort-by (juxt (comp - :score) :ontology-id :uri)))
      max-results (take max-results)
      true vec)))

(defn expand
  [ctx oid {:keys [direction decay max-depth min-activation max-results]
            :or {direction :both decay 0.5 max-depth 3 min-activation 0.01 max-results 100}
            :as request}]
  (spread ctx oid (assoc request :direction direction :decay decay :max-depth max-depth
                         :min-activation min-activation :max-results max-results)))

(defn- hierarchical-properties [s oid properties]
  (or (property-set s oid properties)
      (property-set s oid (keep (fn [[p policy]] (when (:hierarchical? policy) p))
                                (get-in s [:ontologies oid :predicate-policies])))))

(defn- closure
  "The concepts a walk from the concept reaches over the properties in one direction, each at
   its smallest depth, never the start, nearest first."
  [ctx oid {:keys [concept properties max-depth]} direction]
  (let [oid (state/normalize-id oid)
        s (state/read-state-for ctx #{oid})
        _ (commands/require-ontology! s oid)
        properties (or (hierarchical-properties s oid properties) #{})
        start [oid concept]
        depths (loop [frontier [start] depth 0 seen {start 0}]
                 (if (or (empty? frontier) (and max-depth (>= depth max-depth)))
                   seen
                   (let [next-keys (into [] (comp (mapcat #(follow s % properties direction))
                                                  (map :key) (remove seen) (distinct))
                                         frontier)]
                     (recur next-keys (inc depth)
                            (into seen (map #(vector % (inc depth))) next-keys)))))]
    (->> (dissoc depths start)
         (map (fn [[key depth]] (assoc (qualified key) :depth depth)))
         (sort-by (juxt :depth :ontology-id :uri)) vec)))

(defn ancestors [ctx oid request] (closure ctx oid request :outgoing))
(defn descendants [ctx oid request] (closure ctx oid request :incoming))

(defn paths
  "The simple routes from one concept to another over the properties, never visiting a concept
   twice, shortest first and in step order within a length, at most max-depth steps and
   max-paths routes. Lengths are enumerated in increasing order, so the cut keeps the shortest
   and stops enumerating once it is full."
  [ctx oid {:keys [from to properties direction max-depth max-paths]
            :or {direction :outgoing max-depth 3 max-paths 10}}]
  (let [oid (state/normalize-id oid)
        to-key (if (map? to)
                 [(state/normalize-id (:ontology-id to)) (:uri to)]
                 [oid to])
        s (state/read-state-for ctx (hash-set oid (first to-key)))
        _ (commands/require-ontology! s oid)
        _ (errors/require! (get-in s [:ontologies (first to-key)]) "Target ontology not found")
        start [oid from]
        _ (require-concept! s start)
        _ (require-concept! s to-key)
        _ (errors/require! (not= start to-key) "A path needs two different concepts")
        properties (property-set s oid properties)
        routes-of (fn [length limit]
                    (let [found (volatile! [])]
                      ((fn walk [at visited steps]
                         (when (< (count @found) limit)
                           (doseq [step (follow s at properties direction)
                                   :while (< (count @found) limit)
                                   :let [key (:key step)]
                                   :when (not (visited key))]
                             (let [steps (conj steps step)]
                               (cond
                                 (= key to-key) (when (= length (count steps)) (vswap! found conj steps))
                                 (< (count steps) length) (walk key (conj visited key) steps))))))
                       start #{start} [])
                      @found))]
    (loop [length 1 result []]
      (if (or (> length max-depth) (>= (count result) max-paths))
        result
        (recur (inc length)
               (into result
                     (map (fn [steps] {:length length
                                       :steps (mapv #(merge (qualified (:key %))
                                                            (select-keys % [:predicate :direction :relationship-id]))
                                                    steps)}))
                     (routes-of length (- max-paths (count result)))))))))

(defn subgraph
  "The concepts within max-depth of the seeds, nearest first then by identity (or, with
   :rank :activation, most activated first as expand scores them, each with its :score), at most
   max-concepts of them (truncated? says when that count cut it), with the stored
   relationships of the followed properties among them, each once. Levels are walked only
   until the count exceeds max-concepts, which settles both the kept set and truncated?."
  [ctx oid {:keys [seeds properties direction max-depth max-concepts rank decay weights default-weight score-path default-score]
            :or {direction :both max-depth 1 max-concepts 100 decay 0.5}}]
  (let [oid (state/normalize-id oid)
        s (state/read-state-for ctx #{oid})
        _ (commands/require-ontology! s oid)
        seed-keys (into (sorted-set) (map #(vector oid %)) seeds)
        _ (run! #(require-concept! s %) seed-keys)
        properties (property-set s oid properties)
        by-activation? (= :activation rank)
        activated (when by-activation?
                    (mapv (fn [{:keys [ontology-id uri score depth]}] [[ontology-id uri] depth score])
                          (spread ctx oid {:seeds seeds :properties properties :weights weights :direction direction
                                           :default-weight default-weight :score-path score-path :default-score default-score
                                           :decay decay :max-depth max-depth})))
        depths (when-not by-activation?
                 (loop [depth 0 frontier (vec seed-keys) seen (zipmap seed-keys (repeat 0))]
                   (if (or (empty? frontier) (>= depth max-depth) (> (count seen) max-concepts))
                     seen
                     (let [next-keys (into (sorted-set)
                                           (comp (mapcat #(follow s % properties direction))
                                                 (map :key) (remove seen))
                                           frontier)]
                       (recur (inc depth) (vec next-keys)
                              (into seen (map #(vector % (inc depth))) next-keys))))))
        ordered (if by-activation?
                  activated
                  (sort-by (fn [[key depth]] [depth key]) depths))
        kept (take max-concepts ordered)
        kept-keys (into #{} (map first) kept)
        followed? (fn [e] (or (nil? properties)
                              (some #(contains? properties (:predicate %)) (state/edge-views s e))))
        edges (->> kept-keys
                   (mapcat #(get-in s [:indexes :concept-edges %]))
                   distinct
                   (keep #(get-in s [:edges %]))
                   (filter #(and (kept-keys [(:source-ontology-id %) (:source-uri %)])
                                 (kept-keys [(:target-ontology-id %) (:target-uri %)])
                                 (followed? %)))
                   (sort-by (comp #(mapv str %) state/edge-key)))]
    {:concepts (mapv (fn [[key depth score]]
                       (cond-> (assoc (qualified key) :depth depth)
                         by-activation? (assoc :score score)))
                     kept)
     :relationships (vec edges)
     :truncated? (> (count (if by-activation? activated depths)) max-concepts)}))

(defn- require-history [ctx oid]
  (commands/require-ontology! (state/metadata-state ctx oid) oid)
  (state/history-state ctx oid))
(defn get-contributions [ctx oid]
  (let [oid (state/normalize-id oid)
        history (require-history ctx oid)
        revisions (:request-revisions (state/metadata-state ctx oid))]
    (->> (:contributions history)
         (keep (fn [[[id _] c]]
                 (when (= id oid)
                   (let [revision (get-in revisions [[oid (:contribution-id c)] oid])]
                     (cond-> (update c :result dissoc :revision)
                       revision (assoc-in [:result :revision] revision))))))
         (sort-by (juxt :recorded-at (comp str :contribution-id)))
         (mapv #(select-keys % [:contribution-id :ontology-id :source :input
                               :canonical-map :resolution :result :recorded-at])))))
(defn get-sources [ctx oid]
  (let [oid (state/normalize-id oid)]
    (->> (:sources (require-history ctx oid))
         (keep (fn [[[id _ _] c]] (when (= id oid) c)))
         (sort-by (juxt (comp str :source-id) :content-hash)) vec)))
(defn get-canonical-mappings [ctx oid]
  (let [oid (state/normalize-id oid)] (get-in (require-history ctx oid) [:mappings oid] {})))

(defn- exported
  "The graph at a revision and the lossless statements it is written as."
  [ctx oid revision]
  (let [oid (state/normalize-id oid) s (state/state-at (dissoc ctx :command) oid revision)
        o (get-in s [:ontologies oid])]
    (when-not o (errors/fail! :cognitect.anomalies/not-found "Ontology not found"))
    (when (and revision (not= revision (state/revision s oid)))
      (errors/fail! :cognitect.anomalies/not-found "Graph revision not found"))
    (let [concepts (filterv #(= oid (:ontology-id %)) (state/concepts s))
          relationships (state/relationships s oid)
          local? #(and (= oid (:source-ontology-id %)) (= oid (:target-ontology-id %)))
          stored (filterv local? (sort-by state/edge-key (vals (:edges s))))
          tbox (get-in s [:tbox oid] {}) abox (get-in s [:abox oid] [])
          result (graph-evolver/generate-owl-ttl-snapshot
                   {:ontology (select-keys o [:name :description :scope :version :license :creator :prefixes])
                    :concepts (into {} (map (juxt :uri identity)) concepts)
                    :stored-relationships stored
                    :relationships (into [] (comp (remove local?)
                                                  (map #(assoc % :subject (:source-uri %) :object (:target-uri %))))
                                         relationships)
                    :classes (:classes o) :policies (:predicate-policies o)
                    :tbox tbox :abox abox :rdf-triples (get-in s [:rdf-triples oid])}
                   {:base-uri (or (:base-uri o) (str "urn:ontology:" oid)) :include-metadata? true})]
      {:ontology-id oid :revision (state/revision s oid)
       :concepts concepts :relationships relationships :tbox tbox :abox abox
       :rdf-triples (get-in s [:rdf-triples oid] [])
       :result result})))

(defn export-snapshot
  ([ctx oid] (export-snapshot ctx oid nil))
  ([ctx oid revision]
   (let [{:keys [result] :as exported} (exported ctx oid revision)]
     (assoc (dissoc exported :result)
            :ttl-output (:ttl-string result) :triple-count (:triple-count result) :checksum (:checksum result)))))

(defn export-turtle
  ([ctx oid] (export-turtle ctx oid nil))
  ([ctx oid revision]
   (let [{:keys [result ontology-id revision]} (exported ctx oid revision)
         {:keys [turtle triple-count]} (lossless/turtle (:env result) (:lines result))]
     {:ontology-id ontology-id :revision revision :turtle-output turtle :triple-count triple-count})))

(defn bm25-scores
  "BM25 over documents [{:id :text}] for the query string. Document frequencies and the
   average document length come from the given documents. Returns [{:id :score}] for the
   documents containing at least one query term, highest score first, then by id."
  [documents query {:keys [k1 b analyzer] :or {k1 1.2 b 0.75}}]
  (let [tokenize (analysis/tokenizer analyzer)
        q (set (tokenize query))]
    (when (and (seq q) (seq documents))
      (let [docs (mapv (fn [{:keys [id text]}]
                         (let [terms (tokenize text)]
                           {:id id :length (count terms) :matches (frequencies (filter q terms))}))
                       documents)
            document-count (count docs)
            average-length (/ (double (reduce + (map :length docs))) document-count)
            df (frequencies (mapcat (comp keys :matches) docs))
            idf (into {} (map (fn [[term hits]]
                                [term (Math/log1p (/ (+ (- document-count hits) 0.5) (+ hits 0.5)))]) df))]
        (->> (for [{:keys [id length matches]} docs :when (seq matches)]
               (let [norm (* k1 (+ (- 1.0 b) (* b (/ length average-length))))
                     score (reduce + (for [[term tf] (sort-by key matches)]
                                       (* (idf term) (/ (* (+ k1 1.0) tf) (+ tf norm)))))]
                 {:id id :score score}))
             (sort-by (juxt (comp - :score) :id))
             vec)))))

(defn cosine-similarity
  "Cosine similarity of two vectors, or nil when they cannot be compared."
  [a b]
  (entity-resolver/cosine-similarity a b))

(defn fuse
  "Weighted reciprocal rank fusion of named ranked lists."
  [ranked-lists {:keys [weights k] :or {k 60}}]
  (let [identity-of (juxt :ontology-id :uri)
        fused (reduce
                (fn [acc [list-name items]]
                  (let [weight (double (get weights list-name 1.0))]
                    (reduce (fn [acc [i item]]
                              (let [rank (inc i)]
                                (update acc (identity-of item)
                                        (fn [entry]
                                          (-> (or entry {:item item :score 0.0 :ranks {}})
                                              (update :item #(merge item %))
                                              (update :score + (/ weight (+ (double k) rank)))
                                              (update :ranks assoc list-name rank))))))
                            acc (map-indexed vector items))))
                {} ranked-lists)]
    (->> (vals fused)
         (map (fn [{:keys [item score ranks]}] (assoc item :score score :ranks ranks)))
         (sort-by (fn [item] [(- (:score item)) (str (:ontology-id item)) (:uri item)]))
         vec)))

(defn- signal-unservable
  "Why a signal cannot be served by the request and configuration, or nil when it can."
  [signal {:keys [query-text seed-uris]} index-id li-index-id]
  (case signal
    :lexical (when (nil? query-text) "it needs :query-text")
    :graph (when (empty? seed-uris) "it needs nonempty :seed-uris")
    :embedding (when-not (and (some? query-text) (some? index-id))
                 "it needs :query-text and a vector index")
    :late-interaction (when-not (and (some? query-text) (some? li-index-id))
                        "it needs :query-text and a late-interaction index")))

(defn- signal-failure [signal e]
  (str "Signal " (name signal) " failed: " (or (ex-message e) (str e))))

(defn- well-formed-answer?
  "True when a reranker's answer is {:status :ok :ranked [{:uri string :score number
   :annotations map} ...] :excluded [string ...]}, with annotations and exclusions optional and no
   URI both ranked and excluded."
  [answer]
  (and (map? answer) (= :ok (:status answer)) (sequential? (:ranked answer))
       (every? (fn [r] (and (map? r) (string? (:uri r)) (number? (:score r))
                            (or (not (contains? r :annotations)) (map? (:annotations r)))))
               (:ranked answer))
       (or (not (contains? answer :excluded))
           (let [ex (:excluded answer)]
             (and (coll? ex) (not (map? ex)) (every? string? ex)
                  (not-any? (set ex) (map :uri (:ranked answer))))))))

(defn- apply-rerank
  "Rerank the top depth candidates through the reranker. Returns {:status :ok :candidates [...]}
   or {:status :failed :message string}; a reported failure, a throw and a malformed answer are
   all a failed rerank."
  [reranker-key reranker query candidates depth]
  (let [top (subvec candidates 0 (min depth (count candidates)))
        fail (fn [cause] {:status :failed
                          :message (str "Search rerank by " (pr-str (name reranker-key)) " failed: " cause)})
        [answer thrown] (try [(reranker/rerank reranker query top) nil]
                             (catch Exception e [nil e]))]
    (cond
      thrown (fail (or (ex-message thrown) (str thrown)))
      (and (map? answer) (= :failed (:status answer)))
      (fail (if (string? (:message answer)) (:message answer) "the reranker reported a failure"))
      (not (well-formed-answer? answer))
      (fail "the reranker's answer is not {:status :ok :ranked [{:uri string :score number :annotations map} ...] :excluded [string ...]}, or ranks and excludes the same URI")
      :else
      (let [by-uri (into {} (map (juxt :uri identity)) top)
            ranked (into [] (comp (filter (comp by-uri :uri)) (let [seen (volatile! #{})] (filter (fn [{:keys [uri]}] (when-not (@seen uri) (vswap! seen conj uri) true))))) (:ranked answer))
            seen (set (map :uri ranked))
            excluded (set (:excluded answer))]
        {:status :ok
         :candidates (into (mapv (fn [{:keys [uri score annotations]}]
                                   (cond-> (assoc (by-uri uri) :rerank-score score)
                                     annotations (assoc :rerank-annotations annotations)))
                                 ranked)
                           (remove (comp (some-fn seen excluded) :uri))
                           candidates)}))))

(defn- requirement-properties
  "The properties a requirement names, as one collection."
  [{:keys [property properties]}]
  (if property [property] (vec properties)))

(defn- validate-search-filters!
  "Reject by name an excluded class or a required property the ontology does not declare."
  [ctx ontology-id {:keys [exclude-classes related]}]
  (when (or (seq exclude-classes) (seq related))
    (let [oid (state/normalize-id ontology-id)
          s (state/schema-state ctx oid)]
      (commands/require-ontology! s oid)
      (let [declared (set (map constraints/class-name (keys (get-in s [:ontologies oid :classes]))))
            unknown (remove (comp declared constraints/class-name) exclude-classes)]
        (errors/require! (empty? unknown)
                         (str "Search :exclude-classes names classes the ontology does not declare: "
                              (str/join ", " (map pr-str (sort-by pr-str unknown))))))
      (let [policies (get-in s [:ontologies oid :predicate-policies])
            unknown (remove #(contains? policies %) (distinct (mapcat requirement-properties related)))]
        (errors/require! (empty? unknown)
                         (str "Search :related names properties the ontology does not declare: "
                              (str/join ", " (map pr-str (sort unknown)))))))))

(defn- related-filter
  "The concepts that satisfy every relationship requirement. The graph is read once for all the
   requirements and all the candidates, however many properties a requirement names, so the reads
   do not grow with their number. A requirement is met through a named property or one of its
   sub-properties, in the views a read reports."
  [ctx ontology-id related concepts]
  (let [oid (state/normalize-id ontology-id)
        s (state/read-state-for ctx #{oid})]
    (commands/require-ontology! s oid)
    (reduce
      (fn [remaining {:keys [direction concepts] :as requirement}]
        (let [others (some-> concepts set)
              properties (into #{} (mapcat #(conj (constraints/refinements s oid %) %)) (requirement-properties requirement))
              [mine theirs] (if (= direction :outgoing)
                              [[:source-ontology-id :source-uri] [:target-ontology-id :target-uri]]
                              [[:target-ontology-id :target-uri] [:source-ontology-id :source-uri]])
              satisfied? (fn [concept]
                           (some (fn [v]
                                   (and (contains? properties (:predicate v))
                                        (= oid (get v (first mine)))
                                        (or (nil? others) (contains? others (get v (second theirs))))))
                                 (views-at (concept-views s [oid (:uri concept)]) [oid (:uri concept)] direction)))]
          (filterv satisfied? remaining)))
      concepts related)))

(defn- attributes-filter [attributes concepts]
  (filterv (fn [c] (every? (fn [{:keys [path values]}]
                             (contains? (set values) (attribute-lookup (:attributes c) path)))
                           attributes))
           concepts))

(defn search
  "Scoped concept search over the signals the request selects, fused by weighted reciprocal
   rank fusion. See the public docstring."
  [ctx ontology-id {:keys [query-text lexical-method analyzer seed-uris limit max-depth weights classes exclude-classes related attributes graph-options
                           min-scores windows signals on-signal-failure index freshness rerank rerank-depth]
        :or {limit 10 max-depth 2 weights {:lexical 1.0 :graph 1.0 :embedding 1.0} on-signal-failure :fail rerank-depth 20}
        :as request}]
  (when-not ontology-id (errors/fail! :cognitect.anomalies/incorrect "Search requires ontology-id"))
  (when-not (pos-int? limit) (errors/fail! :cognitect.anomalies/incorrect "Search limit must be positive"))
  (when-not (nat-int? max-depth) (errors/fail! :cognitect.anomalies/incorrect "Search depth must be nonnegative"))
  (when-not (and (map? weights)
                (every? #(and (number? %) (Double/isFinite (double %)) (not (neg? %))) (vals weights)))
    (errors/fail! :cognitect.anomalies/incorrect "Search weights must be finite and nonnegative"))
  (when (and (contains? request :rerank-depth) (not rerank))
    (errors/fail! :cognitect.anomalies/incorrect "Search :rerank-depth is valid only with :rerank"))
  (when-not (pos-int? rerank-depth)
    (errors/fail! :cognitect.anomalies/incorrect "Search :rerank-depth must be a positive integer"))
  (when (and rerank (not (get-in ctx [:ontology/rerankers rerank])))
    (errors/fail! :cognitect.anomalies/incorrect (str "Search :rerank " (pr-str rerank) " is not defined in :ontology/rerankers")))
  (let [index-id (index-layer/servable-index ctx request)
        li-index-id (index-layer/servable-late-interaction-index ctx request)]
  (when (and index-id (or (nil? signals) (contains? signals :embedding)))
    (index-layer/validate! ctx ontology-id index-id :vector))
  (when (and li-index-id (or (nil? signals) (contains? signals :late-interaction)))
    (index-layer/validate! ctx ontology-id li-index-id :late-interaction))
  (doseq [signal (sort signals)]
    (when-let [why (signal-unservable signal request index-id li-index-id)]
      (errors/fail! :cognitect.anomalies/incorrect (str "Signal " (name signal) " cannot be served: " why))))
  (let [selected (if signals
                   (filter signals [:lexical :graph :embedding :late-interaction])
                   (remove #(signal-unservable % request index-id li-index-id) [:lexical :graph :embedding :late-interaction]))
        _ (validate-search-filters! ctx ontology-id request)
        oid (state/normalize-id ontology-id)
        s (state/read-state (assoc (dissoc ctx :command) :ontology/ids #{oid}))
        _ (commands/require-ontology! s oid)
        acceptor (class-acceptor s {:classes classes :exclude-classes exclude-classes})
        filtered? (boolean (or classes exclude-classes related attributes))
        admitted (fn [uris]
                   (let [concepts (into [] (keep (fn [uri]
                                                   (let [key [oid uri] c (get-in s [:concepts key])]
                                                     (when (and c (or (nil? acceptor) (acceptor key c))) c))))
                                        uris)]
                     (into #{} (map :uri)
                           (cond->> concepts
                             (seq related) (related-filter ctx ontology-id related)
                             (seq attributes) (attributes-filter attributes)))))
        admitted-in (fn [items] (let [ok (admitted (distinct (map :uri items)))] (filterv (comp ok :uri) items)))
        cs (delay (let [entries (sort-by (comp second key) (filter (fn [[key _]] (= oid (first key))) (:concepts s)))]
                    (if filtered?
                      (let [ok (admitted (map (comp second key) entries))]
                        (into [] (comp (map val) (filter (comp ok :uri))) entries))
                      (mapv val entries))))
        compute {:lexical
                 #(->> (if (= lexical-method :bm25)
                         (map (fn [{:keys [id score]}] {:uri id :score score})
                              (bm25-scores (map (fn [c] {:id (:uri c) :text (str (:label c) " " (:description c))}) @cs)
                                           query-text {:analyzer analyzer}))
                         (let [tokenize (analysis/tokenizer analyzer)
                               q (set (tokenize query-text))]
                           (keep (fn [c]
                                   (let [n (count (set/intersection q (set (tokenize (str (:label c) " " (:description c))))))]
                                     (when (pos? n) {:uri (:uri c) :score n}))) @cs)))
                       (sort-by (juxt (comp - :score) :uri)))
                 :graph
                 #(->> (spread ctx ontology-id (merge {:direction :both :decay 0.5 :max-depth max-depth :min-activation nil :max-results nil}
                                                      graph-options
                                                      {:seeds (distinct seed-uris)}))
                       (filter (fn [r] (= oid (:ontology-id r))))
                       admitted-in)
                 :embedding
                 #(cond->> (index-layer/search-items ctx ontology-id index-id query-text freshness cosine-similarity)
                    filtered? admitted-in)
                 :late-interaction
                 #(cond->> (index-layer/search-late-interaction-items ctx ontology-id li-index-id query-text freshness)
                    filtered? admitted-in)}
        outcomes (into (array-map)
                       (map (fn [signal]
                              [signal (try {:status :ok :items (cond->> (mapv #(assoc (select-keys % [:uri :score :best-passage]) :ontology-id oid) ((compute signal)))
                                                 (contains? min-scores signal) (filterv #(>= (double (:score %)) (double (min-scores signal))))
                                                 (contains? windows signal) (into [] (take (windows signal))))}
                                           (catch Exception e {:status :failed :message (signal-failure signal e) :cause e}))]))
                       selected)
        failed (filter (comp #(= :failed (:status %)) val) outcomes)
        _ (when (and (seq failed) (not= :partial on-signal-failure))
            (throw (ex-info (str/join "; " (map (comp :message val) failed))
                            {:cognitect.anomalies/category :cognitect.anomalies/fault
                             :cognitect.anomalies/message (str/join "; " (map (comp :message val) failed))
                             :signal (key (first failed))}
                            (:cause (val (first failed))))))
        fused (fuse (into (array-map) (keep (fn [[signal {:keys [status items]}]] (when (= :ok status) [signal items]))) outcomes)
                    {:weights weights :k 60})
        signal-scores (reduce (fn [acc [signal {:keys [status items]}]]
                                (if (= :ok status)
                                  (reduce (fn [acc {:keys [uri score]}] (update acc uri #(if (contains? % signal) % (assoc % signal score))))
                                          acc items)
                                  acc))
                              {} outcomes)
        best-passages (reduce (fn [acc {:keys [uri best-passage]}]
                                (if (and best-passage (not (contains? acc uri))) (assoc acc uri best-passage) acc))
                              {} (get-in outcomes [:late-interaction :items]))
        returnable (admitted (distinct (map :uri fused)))
        candidates (into [] (comp (keep (fn [{:keys [uri score]}]
                                          (when (returnable uri)
                                            (cond-> (assoc (state/concept-record s [oid uri]) :score score)
                                              (seq (signal-scores uri)) (assoc :signal-scores (signal-scores uri))
                                              (best-passages uri) (assoc :best-passage (best-passages uri))))))
                                  (take (if rerank (max limit rerank-depth) limit)))
                         fused)
        reranked (when rerank (apply-rerank rerank (get-in ctx [:ontology/rerankers rerank]) query-text candidates rerank-depth))
        _ (when (= :failed (:status reranked))
            (when-not (= :partial on-signal-failure)
              (throw (ex-info (:message reranked)
                              {:cognitect.anomalies/category :cognitect.anomalies/fault
                               :cognitect.anomalies/message (:message reranked)
                               :rerank rerank}))))
        results (into [] (take limit) (if (= :ok (:status reranked)) (:candidates reranked) candidates))]
    (if (= :partial on-signal-failure)
      (cond->
      {:results results
       :signals (into {} (map (fn [[signal {:keys [status message]}]]
                                [signal (cond-> {:status status} message (assoc :message message))])) outcomes)}
        reranked (assoc :rerank (cond-> {:status (:status reranked)} (:message reranked) (assoc :message (:message reranked)))))
      results))))
