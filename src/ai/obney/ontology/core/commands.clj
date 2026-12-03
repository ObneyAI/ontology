(ns ai.obney.ontology.core.commands
  (:require [ai.obney.ontology.core.trace :as trace] [ai.obney.ontology.core.state :as state]
            [ai.obney.ontology.core.streams :as streams]
            [ai.obney.ontology.core.delta :as delta]
            [ai.obney.ontology.core.footprint :as footprint]
            [ai.obney.ontology.core.constraints :as constraints]
            [ai.obney.ontology.core.indexes :as indexes]
            [ai.obney.ontology.core.import-options :as import-options]
            [ai.obney.ontology.core.schemas :as schemas]
            [ai.obney.ontology.core.lifecycle :as lifecycle]
            [ai.obney.ontology.core.rdf :as rdf]
            [ai.obney.ontology.core.lossless :as lossless]
            [ai.obney.ontology.core.tagged :as tagged]
            [ai.obney.ontology.core.entity-resolver :as entity-resolver]
            [ai.obney.ontology.core.source-registry :as source-registry]
            [ai.obney.grain.command-processor-v2.interface :refer [defcommand]]
            [ai.obney.grain.event-store-v3.interface :as es]
            [clojure.string :as str]
            [clojure.walk :as walk]
            [cognitect.anomalies :as anom]
            [malli.core :as m]))

(defn tenant-scoped? [ctx] (some? (:tenant-id ctx)))
(defn fail! [category message]
  (throw (ex-info message {::anom/category category ::anom/message message})))
(defn require! [pred message]
  (when-not pred (fail! ::anom/incorrect message)))
(defn nonblank? [s] (and (string? s) (not (str/blank? s))))
(defn digest [value]
  (trace/span :ontology.trace/request-or-record-hash
    (let [canonical (walk/postwalk (fn [v]
                                     (cond (map? v) (into (sorted-map-by #(compare (pr-str %1) (pr-str %2))) v)
                                           (set? v) (vec (sort-by pr-str v))
                                           :else v)) value)]
      (source-registry/sha256 (pr-str canonical)))))

(defn require-ontology! [s oid]
  (when-not (get-in s [:ontologies oid]) (fail! ::anom/not-found "Ontology not found")))

(defn- affected-relationship-keys [s event]
  (let [e (state/event-data event) oid (:ontology-id e)]
    (case (:event/type e)
      :ontology/relationship-created [(state/edge-key (state/canonical-edge e))]
      :ontology/concept-created (state/parent-keys s oid (:uri e))
      :ontology/concept-updated (when (contains? (:changes e) :broader)
                                  (state/parent-keys s oid (:uri e)))
      :ontology/predicate-registered (get-in s [:indexes :predicate-edges [oid (:predicate e)]])
      :ontology/ontology-created (mapcat #(get-in s [:indexes :predicate-edges [oid %]])
                                         (keys (get-in s [:ontologies oid :predicate-policies])))
      (when (streams/delta-events (:event/type e))
        (keys (get-in e [:changes :relationships :upserts]))))))

(defn validate-hierarchy-edge! [adjacency start target]
  (loop [pending [target] seen #{}]
    (when-let [node (peek pending)]
      (require! (not= start node) "Hierarchy cycle")
      (recur (if (seen node) (pop pending)
                 (into (pop pending) (keys (get adjacency node))))
             (conj seen node)))))

(defn- hierarchy-additions
  "The [source target] hierarchy links an event adds to the graph."
  [before s event]
  (let [adjacency (get-in s [:indexes :hierarchy])]
    (into #{}
          (keep (fn [[so su _ to tu]]
                  (let [source [so su] target [to tu]]
                    (when (and (get-in adjacency [source target])
                               (not (get-in before [:indexes :hierarchy source target])))
                      [source target]))))
          (affected-relationship-keys s event))))

(defn validate-hierarchy! [before s event]
  (trace/span :ontology.trace/validate-hierarchy
    (let [adjacency (get-in s [:indexes :hierarchy])]
      (doseq [[start target] (hierarchy-additions before s event)]
        (validate-hierarchy-edge! adjacency start target)))))

(defn hierarchy-ancestors
  "Every ancestor validating an event's new hierarchy links visits: each link's target and
   everything above it. A concurrent change to any of their outgoing hierarchical
   relationships can close a cycle through this change."
  [before s event]
  (let [adjacency (get-in s [:indexes :hierarchy])]
    (into #{}
          (mapcat (fn [[_ target]]
                    (loop [pending [target] seen #{}]
                      (if-let [node (peek pending)]
                        (recur (if (seen node) (pop pending) (into (pop pending) (keys (get adjacency node))))
                               (conj seen node))
                        seen))))
          (hierarchy-additions before s event))))

(defn validate-concept! [c]
  (require! (and (nonblank? (:uri c)) (nonblank? (:label c)) (nonblank? (:description c)))
            "Concept URI, label and description must be nonblank"))

(defn validate-relationship! [s e]
  (let [source [(:source-ontology-id e) (:source-uri e)]
        target [(:target-ontology-id e) (:target-uri e)]
        policy (get-in s [:ontologies (:source-ontology-id e) :predicate-policies (:predicate e)])]
    (when-not (and (get-in s [:concepts source]) (get-in s [:concepts target]))
      (fail! ::anom/not-found "Relationship endpoints must exist"))
    (require! policy (str "Undeclared predicate: " (:predicate e)))
    (require! (or (= (first source) (first target)) (:cross-ontology? policy))
              "Predicate does not permit cross-ontology relationships")
    (require! (not= source target) "Self relationships are not supported")))

(defn validate-graph! [s oid before event]
  (trace/span :ontology.trace/validate-graph
    (let [s (indexes/ensure-indexed s)
          e (state/event-data event)
          delta? (streams/delta-events (:event/type e))
          concepts (case (:event/type e)
                     (:ontology/concept-created :ontology/concept-updated) [[oid (:uri e)]]
                     (when delta? (keys (get-in e [:changes :concepts :upserts]))))
          removed (when delta? (get-in e [:changes :concepts :removals]))
          dependencies (mapcat #(get-in before [:indexes :concept-edges %]) removed)
          reclassified (filter #(not= (some-> (get-in before [:concepts %]) constraints/concept-class)
                                      (some-> (get-in s [:concepts %]) constraints/concept-class))
                               concepts)
          edges (-> (set (affected-relationship-keys s event))
                    (into dependencies)
                    (into (mapcat #(get-in s [:indexes :concept-edges %])) reclassified))]
      (doseq [key concepts] (validate-concept! (get-in s [:concepts key])))
      (doseq [key concepts
              :let [after (get-in s [:concepts key])
                    prior (get-in before [:concepts (first (get-in (indexes/ensure-indexed before)
                                                                   [:indexes :concept-ids [oid (:concept-id after)]]))])]
              :when (and after prior)]
        (when-let [message (let [classes (constraints/classes-of before (first key))]
                             (or (constraints/write-once-violation classes prior after)
                                 (constraints/identity-class-violation classes prior after)
                                 (constraints/uri-class-violation classes prior after)))]
          (fail! ::anom/incorrect message)))
      (doseq [key edges :let [edge (get-in s [:edges key])] :when edge]
        (validate-relationship! s edge)
        (when-let [message (constraints/violation s edge)] (fail! ::anom/incorrect message)))
      (validate-hierarchy! before s event))
    s))

(defn mutation-guard
  "Guard a creation retry key or the connected graph state used for validation.
   Every guard records the read position it was validated against as :after; a guard
   prepared against an empty history has none and covers all history."
  [s oid request-id]
  (let [ids (:read-ontology-ids s)
        guard (cond-> {:types state/events :limit 1
                       :predicate-fn #(empty? (into [] (take 1) %))}
                (:read-head s) (assoc :after (:read-head s)))]
    (if (nil? oid)
      (assoc guard :tags #{(streams/request-tag nil request-id)})
      (cond-> guard
        (= 1 (count ids)) (assoc :tags #{[:ontology (first ids)]})))))

(defn footprint-guard
  "Guard a write by the footprint it read and changed: it fails only when a change recorded
   after the write's read position overlaps that footprint. The guard stays a single Grain
   guard of the same shape as mutation-guard, so it merges with others."
  [s oid footprint]
  (let [ids (:read-ontology-ids s)]
    (cond-> {:types state/events :footprint footprint
             :predicate-fn (footprint/predicate footprint)}
      (:read-head s) (assoc :after (:read-head s))
      (= 1 (count ids)) (assoc :tags #{[:ontology (first ids)]}))))

(def ^:private schema-events
  "The events that change an ontology's declarations, property rules or metadata."
  #{:ontology/predicate-registered :ontology/class-declared :ontology/class-updated
    :ontology/predicate-updated :ontology/ontology-updated})

(defn- whole-ontology?
  "Writes that keep the whole-ontology guard: predicate registration, class declarations, changes to classes,
   property rules and ontology metadata, schema changes,
   imports that resolve by label or similarity, and anything pinned to a revision."
  [command event]
  (let [e (state/event-data event)
        policy (:resolution-policy command)]
    (boolean (or (contains? command :expected-revision)
                 (contains? schema-events (:event/type e))
                 (:match-labels? policy) (contains? policy :similarity-threshold)
                 (some #(seq (get command %)) [:tbox :abox :rdf-triples])
                 (footprint/schema-change? e)))))

(defn check-restrictions!
  "Check the exactly-once restrictions of everything in scope against the state an append
   leaves, failing as incorrect on a breach. Returns {:reads sets} of what the check counted."
  [candidate scope]
  (let [{:keys [violation] :as checked} (constraints/check-restrictions candidate scope)]
    (when violation (fail! ::anom/incorrect violation))
    checked))

(defn check-schema!
  "Check every ontology a schema change touched against the state an append leaves, over the whole
   graph, failing as incorrect when it breaks any rule. The anomaly lists every violation."
  [candidate ontology-ids]
  (let [indexed (indexes/ensure-indexed candidate)
        violations (into [] (mapcat #(constraints/schema-violations indexed %)) (sort ontology-ids))]
    (when (seq violations)
      (let [message (str "The change leaves " (count violations) " violation" (when (< 1 (count violations)) "s")
                         " in the graph, the first: " (:message (first violations)))]
        (throw (ex-info message {::anom/category ::anom/incorrect ::anom/message message
                                 :violations violations}))))))

(def ^:private checked-schema-events
  "The events whose change the whole graph must satisfy."
  #{:ontology/class-updated :ontology/predicate-updated})

(defn- checked-schema-change?
  "Whether the whole graph must satisfy a change: an update to a class or a property, or a
   declaration or registration of one equivalent to others, whose rules then bind their instances
   and relationships."
  [type body]
  (or (contains? checked-schema-events type)
      (and (= :ontology/class-declared type) (boolean (seq (:equivalent-to body))))
      (and (= :ontology/predicate-registered type) (boolean (seq (get-in body [:policy :equivalent-to]))))))

(defn- write-guard [s command guarded request-id event candidate reads]
  (if (or (nil? guarded) (whole-ontology? command event))
    (mutation-guard s guarded request-id)
    (footprint-guard s guarded
                     (cond-> (footprint/of-event s event (hierarchy-ancestors s (indexes/ensure-indexed candidate) event))
                       reads (footprint/with-reads reads)))))

(defn prepare-change
  "Validate one mutation against the supplied graph state and construct its Grain result."
  ([s command oid request-id cached make-change]
   (prepare-change s command oid request-id cached make-change nil))
  ([s command oid request-id cached make-change {:keys [defer-restrictions?]}]
  (let [request-hash (digest (dissoc command :command/id :command/timestamp))
        prior (or cached (get-in s [:requests [oid request-id]]))]
    (if prior
      (if (= request-hash (:request-hash prior))
        {:command-result/events [] :command-result/data (:result prior)}
        {::anom/category ::anom/conflict ::anom/message "Idempotency key reused with different payload"})
      (do
        (when oid (require-ontology! s oid))
        (when (and (contains? command :expected-revision)
                   (not= (:expected-revision command) (state/revision s oid)))
          (fail! ::anom/conflict "Stale ontology revision"))
        (let [change (make-change s)]
          (if (contains? change :replay)
            {:command-result/events []
             :command-result/data (cond-> (:replay change)
                                    (:request change) (vary-meta assoc ::original-request (:request change)))}
            (let [{:keys [type body result]} change
                  request-ontology-id oid
                  oid (or oid (:ontology-id result))
                  result (assoc result :ontology-id oid)
                  body (assoc body :ontology-id oid :request-id request-id :request-hash request-hash :result result)
                  event (es/->event {:type type :tags #{} :body body})
                  tracked (state/apply-event (delta/track s) event)
                  touched (::delta/touched tracked)
                  candidate (dissoc tracked ::delta/touched)
                  event (assoc event :event/tags (streams/event-tags s candidate (state/event-data event) touched))]
              (validate-graph! candidate oid s event)
              (let [scope (constraints/scope s candidate [event])
                    schema-ontologies (when (checked-schema-change? type body) #{oid})
                    checked (when-not defer-restrictions? (check-restrictions! candidate scope))]
                (when (and schema-ontologies (not defer-restrictions?)) (check-schema! candidate schema-ontologies))
                (cond-> {:command-result/events [event]
                         :command-result/data result
                         :command-result/cas (write-guard s command (or request-ontology-id (:ontology-id command))
                                                          request-id event candidate (:reads checked))}
                  defer-restrictions? (assoc ::restriction-scope scope ::schema-ontologies schema-ontologies)))))))))))

(defn definition-hash
  "Fingerprint of what a creation request defines, ignoring retry and concurrency options
   and the command envelope."
  [request]
  (digest (into {} (remove (fn [[k _]] (or (#{:request-id :expected-revision} k)
                                            (and (keyword? k) (= "command" (namespace k))))))
                request)))

(defn- claim-identifier
  "Decide a creation that chose its own identifier: replay the original result when a live
   entity was created from the same definition; otherwise conflict when the identifier is taken."
  [s definition-key live? retired? hash message]
  (let [prior (get-in s [:definitions definition-key])]
    (cond
      (and live? prior (= hash (:hash prior))) {:replay (:result prior) :request (:request prior)}
      (or live? retired?) (fail! ::anom/conflict message))))

(defn command-result [ctx oid request-id make-change]
  (trace/span :ontology.trace/command-handler
    (try
      (when-not (tenant-scoped? ctx) (fail! ::anom/forbidden "A tenant-id is required"))
      (let [command (:command ctx)
            cached (state/read-request ctx oid request-id)
            s (when-not cached (state/read-state ctx))]
        (prepare-change s command oid request-id cached make-change))
      (catch Exception e
        (if (::anom/category (ex-data e)) (ex-data e)
            {::anom/category ::anom/fault ::anom/message (.getMessage e) ::exception e})))))

(defn- validate-initial-policies!
  "Initial predicate policies follow the registration rules: a refinement names a policy of the
   same set or a default predicate, refinements do not cycle, and a new ontology has no declared
   class to name as a domain or a range."
  [policies]
  (let [known (into (set (keys state/default-predicates)) (keys policies))]
    (doseq [[predicate policy] policies]
      (doseq [general (:refines policy)]
        (require! (known general) (str "Refined predicate is not registered: " general)))
      (doseq [other (:equivalent-to policy)]
        (require! (known other) (str "Equivalent predicate is not registered: " other)))
      (doseq [field [:domain :range] :when (some? (get policy field))]
        (fail! ::anom/incorrect (str "Undeclared " (clojure.core/name field) " class: " (get policy field)
                                     " (a new ontology declares no classes)")))
      (let [reaches? (fn reaches? [from seen]
                       (some #(or (= predicate %) (and (not (seen %)) (reaches? % (conj seen %))))
                             (:refines (get policies from))))]
        (require! (not (reaches? predicate #{})) (str "Refinement cycle through: " predicate))))))

(defn create-ontology-change [{:keys [name] :as p}]
  (let [chosen (:ontology-id p)
        id (or chosen (random-uuid))]
    (fn [s]
      (require! (nonblank? name) "Ontology name must be nonblank")
      (tagged/check-header! p)
      (validate-initial-policies! (:predicate-policies p))
      (let [hash (when chosen (definition-hash p))]
        (or (when chosen
              (claim-identifier s id (boolean (get-in s [:ontologies id])) false hash "Ontology ID already exists"))
            {:type :ontology/ontology-created
             :body (cond-> (assoc (select-keys p [:name :scope :description :base-uri :predicate-policies
                                                  :version :license :creator :prefixes])
                                  :ontology-id id :created-at (str (java.time.Instant/now)))
                     hash (assoc :definition-hash hash))
             :result {:ontology-id id}})))))


(defn- parent-identifiers
  "Identifiers for the hierarchy relationships a concept change may create, fixed when the
   change is prepared so that replaying history reproduces them."
  [parents]
  (into {} (map (fn [parent] [parent (random-uuid)])) parents))

(defn create-concept-change [{:keys [ontology-id uri] :as p}]
  (let [chosen (:concept-id p)
        id (or chosen (random-uuid))]
    (fn [s]
      (require-ontology! s ontology-id)
      (tagged/check-concept! p)
      (let [hash (when chosen (definition-hash p))]
        (or (when chosen
              (claim-identifier s [ontology-id id]
                                (boolean (seq (get-in s [:indexes :concept-ids [ontology-id id]])))
                                (contains? (:retired-ids s) [ontology-id id])
                                hash "Concept ID already exists"))
            (do
              (when (get-in s [:concepts [ontology-id uri]]) (fail! ::anom/conflict "Concept URI already exists"))
              {:type :ontology/concept-created
               :body (cond-> (assoc (select-keys p [:ontology-id :uri :label :description :scope :broader
                                                    :indicators :attributes :provenance :entity-type :alt-labels
                                                    :labels :comments :see-also :is-defined-by])
                                    :concept-id id :created-at (str (java.time.Instant/now)))
                       (contains? p :broader) (assoc :parent-relationship-ids (parent-identifiers (:broader p)))
                       hash (assoc :definition-hash hash))
               :result {:concept-id id :uri uri}}))))))

(defn update-concept-change [{:keys [ontology-id concept-id changes]}]
  (fn [s]
    (require-ontology! s ontology-id)
    (let [key (first (get-in s [:indexes :concept-ids [ontology-id concept-id]]))
          c (get-in s [:concepts key])
          changes (select-keys changes [:label :description :broader :indicators :attributes
                                        :scope :alt-labels :provenance :entity-type
                                        :labels :comments :see-also :is-defined-by])]
      (when-not c (fail! ::anom/not-found "Concept not found"))
      (require! (seq changes) "No mutable fields supplied")
      (tagged/check-concept! changes)
      {:type :ontology/concept-updated
       :body (cond-> {:ontology-id ontology-id :concept-id concept-id :uri (:uri c) :changes changes
                      :updated-at (str (java.time.Instant/now))}
               (contains? changes :broader) (assoc :parent-relationship-ids (parent-identifiers (:broader changes))))
       :result {:concept-id concept-id :uri (:uri c)}})))

(defn- relationship-taken? [s oid relationship-id]
  (boolean (seq (get-in s [:indexes :relationship-ids [oid relationship-id]]))))

(defn- relationship-exists?
  "Whether a stored relationship, or its symmetric or inverse view, already has this edge's key.
   Such a view starts at the edge's source concept, so only the edges incident to that concept
   are looked at, not the whole graph."
  [s e]
  (let [key (state/edge-key e)]
    (boolean (some (fn [stored-key]
                     (when-let [stored (get-in s [:edges stored-key])]
                       (some #(= key (state/edge-key %)) (state/edge-views s stored))))
                   (get-in s [:indexes :concept-edges [(:source-ontology-id e) (:source-uri e)]])))))

(defn create-relationship-change [{:keys [source-ontology-id target-ontology-id] :as p}]
  (let [chosen (:relationship-id p)
        relationship-id (or chosen (random-uuid))]
    (fn [s]
      (require-ontology! s source-ontology-id)
      (require-ontology! s target-ontology-id)
      (let [e (select-keys p [:source-ontology-id :target-ontology-id :source-uri :target-uri :predicate :metadata])
            hash (when chosen (definition-hash p))
            connected (distinct [source-ontology-id target-ontology-id])]
        (or (when chosen
              (claim-identifier s [:relationship source-ontology-id relationship-id]
                                (boolean (some #(relationship-taken? s % relationship-id) connected))
                                (boolean (some #(contains? (:retired-relationship-ids s) [% relationship-id]) connected))
                                hash "Relationship ID already exists"))
            (do
              (when (relationship-exists? s e)
                (fail! ::anom/conflict "Relationship already exists"))
              {:type :ontology/relationship-created
               :body (cond-> (assoc e :relationship-id relationship-id :created-at (str (java.time.Instant/now)))
                       hash (assoc :definition-hash hash))
               :result (assoc e :relationship-id relationship-id)}))))))

(defn- stored-relationship!
  "The stored relationship an identifier names within its source ontology."
  [s oid relationship-id]
  (let [key (first (get-in s [:indexes :relationship-ids [oid relationship-id]]))]
    (or (get-in s [:edges key])
        (fail! ::anom/not-found "Relationship not found in this ontology"))))

(defn- relationship-event-body [e]
  (select-keys e [:relationship-id :source-ontology-id :source-uri :predicate :target-ontology-id :target-uri]))

(defn- relationship-result [e]
  (select-keys e [:relationship-id :source-ontology-id :source-uri :predicate :target-ontology-id :target-uri :metadata]))

(defn update-relationship-change [{:keys [ontology-id relationship-id metadata]}]
  (fn [s]
    (require-ontology! s ontology-id)
    (let [e (stored-relationship! s ontology-id relationship-id)
          updated (if (some? metadata) (assoc e :metadata metadata) (dissoc e :metadata))]
      {:type :ontology/relationship-metadata-updated
       :body (assoc (relationship-event-body e) :metadata metadata
                    :updated-at (str (java.time.Instant/now)))
       :result (relationship-result updated)})))

(defn retract-relationship-change [{:keys [ontology-id relationship-id]}]
  (fn [s]
    (require-ontology! s ontology-id)
    (let [e (stored-relationship! s ontology-id relationship-id)]
      {:type :ontology/relationship-retracted
       :body (assoc (relationship-event-body e) :retracted-at (str (java.time.Instant/now)))
       :result (relationship-result e)})))

(defn register-predicate-change [{:keys [ontology-id predicate policy]}]
  (fn [s]
    (require-ontology! s ontology-id)
    (require! (nonblank? predicate) "Predicate must be nonblank")
    (when (get-in s [:ontologies ontology-id :predicate-policies predicate])
      (fail! ::anom/conflict "Predicate policy already exists"))
    (doseq [general (:refines policy)]
      (require! (get-in s [:ontologies ontology-id :predicate-policies general])
                (str "Refined predicate is not registered: " general)))
    (doseq [other (:equivalent-to policy)]
      (require! (get-in s [:ontologies ontology-id :predicate-policies other])
                (str "Equivalent predicate is not registered: " other)))
    (doseq [[field label] [[:domain "domain"] [:range "range"]] :let [class (get policy field)] :when (some? class)]
      (require! (get-in s [:ontologies ontology-id :classes class])
                (str "Undeclared " label " class: " class)))
    {:type :ontology/predicate-registered
     :body {:ontology-id ontology-id :predicate predicate :policy policy}
     :result {:predicate predicate :policy policy}}))

(defn update-ontology-change
  "Change an ontology's name, description, scope or base URI: a named field replaces the old one,
   a field the request leaves out or names as nil stays. The event records only what changed."
  [{:keys [ontology-id] :as request}]
  (fn [s]
    (require-ontology! s ontology-id)
    (let [changes (into {} (remove (comp nil? val))
                        (select-keys request [:name :description :scope :base-uri :version :license :creator :prefixes]))]
      (require! (seq changes) "No ontology fields supplied")
      (tagged/check-header! changes)
      (when (contains? changes :name) (require! (nonblank? (:name changes)) "Ontology name must be nonblank"))
      (doseq [field [:description :base-uri]]
        (when (contains? changes field) (require! (string? (get changes field)) (str "Ontology " (clojure.core/name field) " must be a string"))))
      (when (contains? changes :scope)
        (require! (or (keyword? (:scope changes)) (string? (:scope changes))) "Ontology scope must be a keyword or string"))
      {:type :ontology/ontology-updated
       :body {:ontology-id ontology-id :changes changes}
       :result (select-keys (merge (get-in s [:ontologies ontology-id]) changes)
                           [:name :scope :description :base-uri :version :license :creator :prefixes])})))

(def ^:private changeable-rules [:symmetric? :inverse :hierarchical? :cross-ontology? :refines :equivalent-to :transitive? :domain :range :functional? :inverse-functional?])

(defn update-predicate-change
  "Change the schema rules of a registered predicate: a named rule is replaced, a nil one removed,
   the rest stay. That includes whether it is symmetric, hierarchical or cross-ontology and its inverse. The event
   records only what changed. Whether the graph the change leaves satisfies it is checked per append."
  [{:keys [ontology-id predicate policy]}]
  (fn [s]
    (require-ontology! s ontology-id)
    (let [old (get-in s [:ontologies ontology-id :predicate-policies predicate])]
      (when-not old (fail! ::anom/not-found (str "Predicate not registered: " predicate)))
      (require! (map? policy) "Policy changes must be a map")
      (let [unsupported (remove (set changeable-rules) (keys policy))]
        (require! (empty? unsupported)
                  (str "A registered policy keeps its " (str/join ", " (map pr-str (sort-by str unsupported)))
                       "; only " (str/join ", " (map pr-str changeable-rules)) " may change")))
      (require! (seq policy) "No policy rules supplied")
      (require! (m/validate schemas/rule-changes policy) "Invalid policy rules")
      (doseq [general (:refines policy)]
        (require! (get-in s [:ontologies ontology-id :predicate-policies general])
                  (str "Refined predicate is not registered: " general)))
      (doseq [other (:equivalent-to policy)]
        (require! (get-in s [:ontologies ontology-id :predicate-policies other])
                  (str "Equivalent predicate is not registered: " other)))
      (when-let [inverse (:inverse policy)]
        (require! (get-in s [:ontologies ontology-id :predicate-policies inverse])
                  (str "Inverse predicate is not registered: " inverse)))
      (doseq [[field label] [[:domain "domain"] [:range "range"]] :let [class (get policy field)] :when (some? class)]
        (require! (get-in s [:ontologies ontology-id :classes class])
                  (str "Undeclared " label " class: " class)))
      {:type :ontology/predicate-updated
       :body {:ontology-id ontology-id :predicate predicate :changes policy}
       :result {:predicate predicate :policy (state/apply-policy-changes old policy)}})))

(defn- check-class-references!
  "The declarations a class change names must exist: its superclasses and disjoint classes are
   declared, its restricted properties registered, its directions known and its write-once
   paths valid."
  [s ontology-id {:keys [super-classes disjoint-with equivalent-to exactly-once write-once]}]
  (let [declared? #(get-in s [:ontologies ontology-id :classes %])]
    (doseq [general super-classes]
      (require! (declared? general) (str "Undeclared superclass: " general)))
    (doseq [other disjoint-with]
      (require! (declared? other) (str "Undeclared disjoint class: " other)))
    (doseq [other equivalent-to]
      (require! (declared? other) (str "Undeclared equivalent class: " other)))
    (doseq [{:keys [property direction]} exactly-once]
      (require! (get-in s [:ontologies ontology-id :predicate-policies property])
                (str "Restricted property is not registered: " property))
      (require! (#{:outgoing :incoming} direction) (str "Unknown restriction direction: " direction)))
    (doseq [path write-once]
      (require! (m/validate schemas/write-once-path path) (str "Invalid write-once path: " (pr-str path))))))

(defn declare-class-change [{:keys [ontology-id] :as request}]
  (fn [s]
    (require-ontology! s ontology-id)
    (let [name (:class request)
          superclasses (get request :super-classes [])
          disjoint-with (get request :disjoint-with [])
          equivalent (get request :equivalent-to [])
          restrictions (get request :exactly-once [])
          write-once (get request :write-once [])
          identity-stable? (boolean (:identity-stable? request))
          uri-stable? (boolean (:uri-stable? request))]
      (require! (nonblank? name) "Class must be nonblank")
      (when (get-in s [:ontologies ontology-id :classes name]) (fail! ::anom/conflict "Class already declared"))
      (check-class-references! s ontology-id {:super-classes superclasses :disjoint-with disjoint-with
                                              :equivalent-to equivalent :exactly-once restrictions})
      (let [declaration {:class name :super-classes (vec superclasses) :disjoint-with (vec disjoint-with)
                         :equivalent-to (vec equivalent)
                         :exactly-once (mapv #(select-keys % [:property :direction]) restrictions)
                         :write-once (vec write-once) :identity-stable? identity-stable?
                         :uri-stable? uri-stable?}]
        (when-let [[a b] (constraints/disjoint-pair (constraints/classes-of s ontology-id) declaration)]
          (fail! ::anom/incorrect (str "Instances of " name " would belong to the disjoint classes " a " and " b)))
        {:type :ontology/class-declared
         :body (assoc declaration :ontology-id ontology-id)
         :result declaration}))))

(def ^:private class-fields [:super-classes :disjoint-with :equivalent-to :exactly-once :write-once :identity-stable? :uri-stable?])

(defn update-class-change
  "Change a declared class: the named parts replace the old ones, the rest stay. The event records
   only what changed. Whether the graph the change leaves satisfies it is checked per append."
  [{:keys [ontology-id] :as request}]
  (fn [s]
    (require-ontology! s ontology-id)
    (let [name (:class request)
          old (get-in s [:ontologies ontology-id :classes name])
          named (select-keys request class-fields)]
      (when-not old (fail! ::anom/not-found (str "Class not declared: " name)))
      (require! (seq named) "No class fields supplied")
      (check-class-references! s ontology-id named)
      (let [changes (cond-> {}
                      (contains? named :super-classes) (assoc :super-classes (vec (:super-classes named)))
                      (contains? named :disjoint-with) (assoc :disjoint-with (vec (:disjoint-with named)))
                      (contains? named :equivalent-to) (assoc :equivalent-to (vec (:equivalent-to named)))
                      (contains? named :exactly-once)
                      (assoc :exactly-once (mapv #(select-keys % [:property :direction]) (:exactly-once named)))
                      (contains? named :write-once) (assoc :write-once (vec (:write-once named)))
                      (contains? named :identity-stable?) (assoc :identity-stable? (boolean (:identity-stable? named)))
                      (contains? named :uri-stable?) (assoc :uri-stable? (boolean (:uri-stable? named))))]
        {:type :ontology/class-updated
         :body {:ontology-id ontology-id :class name :changes changes}
         :result (state/class-declaration (merge old changes))}))))

(defn merge-records [old new]
  (->> (concat old new)
       (reduce (fn [m x] (assoc m (or (:uri x) (:id x) (pr-str x)) x)) {})
       (sort-by (comp str key)) (mapv val)))

(defn- rewrite-fields [record fields rewrite]
  (reduce (fn [r k] (if (contains? r k) (update r k rewrite) r)) record fields))

(defn- validate-schema! [concept-uris tbox abox]
  (require! (every? #{:classes :object-properties :datatype-properties} (keys tbox))
            "Unsupported TBox section")
  (doseq [[_ records] tbox]
    (require! (and (vector? records) (every? #(and (map? %) (nonblank? (:uri %))) records))
              "TBox records require a URI"))
  (let [known (into (or concept-uris #{}) (map :uri (:classes tbox)))
        known? #(or (known %) (rdf/built-in-schema-uri? %))]
    (doseq [property (concat (:object-properties tbox) (:datatype-properties tbox))
            reference (keep property [:domain :range :datatype])]
      (require! (known? reference) (str "Unknown schema reference: " reference)))
    (doseq [individual abox]
      (require! (nonblank? (:uri individual)) "Individual URI must be nonblank")
      (when-let [type (:type individual)]
        (require! (known? type) (str "Unknown individual type: " type)))
      (when (contains? individual :properties)
        (require! (map? (:properties individual)) "Individual properties must be a map")))))

(defn prepare-schema [s candidate ontology-id rewrite tbox abox rdf-triples]
  (trace/span :ontology.trace/schema-rdf
    (let [schema (into {} (map (fn [[k records]]
                                [k (mapv #(rewrite-fields % [:uri :domain :range :datatype] rewrite) records)]))
                       (merge-with merge-records (get-in s [:tbox ontology-id] {}) (or tbox {})))
          instances (mapv #(cond-> (rewrite-fields % [:uri :type] rewrite)
                             (:properties %) (update :properties
                                                    (fn [properties] (into {} (map (fn [[k v]] [(rewrite k) v])) properties))))
                          (merge-records (get-in s [:abox ontology-id]) abox))
          triples (mapv #(rewrite-fields % [:subject :predicate :object-uri :datatype] rewrite)
                        (distinct (concat (get-in s [:rdf-triples ontology-id]) rdf-triples)))
          _ (validate-schema! (get-in candidate [:indexes :concept-uris ontology-id]) schema instances)
          result (-> candidate
                        (assoc-in [:tbox ontology-id] (update-vals schema #(delta/ordered (delta/index %))))
                        (assoc-in [:abox ontology-id] (delta/ordered (delta/index instances)))
                        (assoc-in [:rdf-triples ontology-id] (vec (sort-by pr-str (set triples)))))]
      result)))

(defn- matching-edge
  "The stored edge an import entry denotes: the entry itself, or the same relationship seen
   through a symmetric or inverse view (the identity edge-delta uses for merge collisions)."
  [st edge]
  (let [key (state/edge-key edge)
        views (into #{} (map state/edge-key) (state/edge-views st edge))]
    (some (fn [stored-key]
            (when-let [stored (get-in st [:edges stored-key])]
              (when (or (views stored-key)
                        (some #{key} (map state/edge-key (state/edge-views st stored))))
                stored)))
          (sort (get-in st [:indexes :concept-edges [(:source-ontology-id edge) (:source-uri edge)]])))))

(defn- import-failure!
  "Fail an :on-existing :fail import: nothing is recorded, and the anomaly carries the report."
  [conflicts report]
  (let [message (import-options/conflict-message conflicts)]
    (throw (ex-info message (merge {::anom/category ::anom/conflict ::anom/message message} report)))))

(defn check-resolution-policy!
  "Reject a resolution policy whose similarity threshold is not a finite number between zero and one."
  [resolution-policy]
  (when (contains? resolution-policy :similarity-threshold)
    (let [threshold (:similarity-threshold resolution-policy)]
      (require! (and (number? threshold) (Double/isFinite (double threshold)) (<= 0 threshold 1))
                "Resolution threshold must be finite and between zero and one"))))

(defn- with-resolution-vectors
  "The incoming concepts and the existing candidates, each carrying the vector the host's vector
   index gives it, for the resolver's comparison alone. Incoming concepts are embedded from the
   index's covered text; existing candidates take the vectors the caught-up index holds, and
   concepts of an incoming entity type that the index holds are candidates too. Nothing returned
   here is stored."
  [s ontology-id incoming candidates {:keys [model entries text-of embed]}]
  (let [classes (constraints/classes-of s ontology-id)
        texts (mapv #(text-of classes %) incoming)
        vectors (embed (into (sorted-set) (remove nil?) texts))
        types (into #{} (map :entity-type) incoming)
        held (into {} (keep (fn [[key {:keys [vector]}]]
                              (when-let [c (get-in s [:concepts key])]
                                (when (contains? types (indexes/entity-type c))
                                  [key (assoc c :entity-type (indexes/entity-type c)
                                              :embedding vector :embedding-model model)]))))
                   entries)]
    {:incoming (mapv (fn [c text] (if-let [v (get vectors text)]
                                    (assoc c :embedding v :embedding-model model) c))
                     incoming texts)
     :candidates (->> (concat (map #(get held [ontology-id (:uri %)] %) candidates) (vals held))
                      (reduce (fn [found c] (if (contains? found (:uri c)) found (assoc found (:uri c) c))) (sorted-map))
                      vals
                      vec)}))

(defn prepare-contribution
  "The change an import makes. semantic is what the policy's similarity matching reads (see
   index-layer/semantic-resolution), or nil."
  [s {:keys [ontology-id contribution-id source relationships
             tbox abox resolution-policy rdf-triples] :as p} semantic]
  (trace/span :ontology.trace/prepare-contribution
    (require-ontology! s ontology-id)
    (require! (nonblank? (:content-hash source)) "Source content hash must be nonblank")
    (check-resolution-policy! resolution-policy)
    (rdf/validate-triples! (or rdf-triples []))
    (doseq [concept (:concepts p)] (tagged/check-concept! concept))
    (doseq [individual abox :when (contains? individual :properties)]
      (require! (map? (:properties individual)) "Individual properties must be a map"))
    (let [{:keys [on-existing on-deleted]} (import-options/options! p)
          fates (import-options/fates s ontology-id (import-options/named-uris p))
          redirects (import-options/redirects fates)
          redirect #(get redirects % %)
          {:keys [concepts relationships]} (cond-> p
                                             (= :skip on-deleted) (import-options/skip-deleted (import-options/deleted-uris fates)))
          conflicts (volatile! [])
          recorded-at (str (java.time.Instant/now))
          incoming (mapv #(-> % (assoc :source-id (:source-id source))
                               (cond-> (not (:preserve-entity-types? p))
                                 (update :entity-type (fn [t] (or t (:scope %) "Concept"))))
                               (update :uri redirect)
                               (cond-> (contains? % :broader) (update :broader (fn [xs] (mapv redirect xs)))))
                         concepts)
          existing-uris (get-in s [:indexes :concept-uris ontology-id] #{})
          resolution (if (:match-labels? resolution-policy)
                       (let [candidates (indexes/resolution-candidates s ontology-id incoming)
                             {compared :incoming candidates :candidates}
                             (if semantic
                               (with-resolution-vectors s ontology-id incoming candidates semantic)
                               {:incoming incoming :candidates candidates})]
                         (entity-resolver/resolve-incremental compared candidates existing-uris
                                                              {:similarity-threshold (or (:similarity-threshold resolution-policy) 0.85)}))
                       {:canonical-map {} :exact-matches 0 :semantic-matches 0})
          canonical (:canonical-map resolution)
          _ (when (some (fn [[uri target]] (and (existing-uris uri) (not= uri target))) canonical)
              (fail! ::anom/conflict "Resolution would collapse distinct existing identities"))
          rewrite #(let [uri (redirect %)] (get canonical uri uri))
          incoming (mapv #(cond-> (assoc % :uri (rewrite (:uri %))
                                          :provenance {:kind :source-extracted
                                                       :source-reference (str (:source-id source))
                                                       :producer (:producer source)})
                            (contains? % :broader) (update :broader (fn [xs] (mapv rewrite xs))))
                         (sort-by (juxt :uri #(digest (dissoc % :source-id))) incoming))
          claimed (volatile! #{})
          incoming (into []
                         (keep (fn [c]
                                 (let [existing (get-in s [:concepts [ontology-id (:uri c)]])
                                       chosen (:concept-id c)]
                                   (when (and existing chosen (not= chosen (:concept-id existing)))
                                     (fail! ::anom/conflict "Import entry resolves to a concept with a different identifier"))
                                   (when (and chosen (not existing))
                                     (when (or (seq (get-in s [:indexes :concept-ids [ontology-id chosen]]))
                                               (contains? (:retired-ids s) [ontology-id chosen])
                                               (@claimed chosen))
                                       (fail! ::anom/conflict "Concept ID already exists"))
                                     (vswap! claimed conj chosen))
                                   (when existing
                                     (vswap! conflicts into (import-options/concept-conflicts s ontology-id existing c)))
                                   (if (and existing (= :keep on-existing))
                                     (import-options/keep-entry s ontology-id existing c recorded-at)
                                     (cond-> (assoc c :concept-id (or (:concept-id existing) chosen (random-uuid))
                                                      :created-at (or (:created-at existing) recorded-at))
                                       existing (assoc :updated-at recorded-at))))))
                         incoming)
          candidate (reduce #(state/put-concept %1 ontology-id
                                                (cond-> %2
                                                  (contains? %2 :broader)
                                                  (assoc :parent-relationship-ids (parent-identifiers (:broader %2)))))
                            (delta/track s) incoming)
          claimed-relationships (volatile! #{})
          candidate (reduce (fn [candidate e]
                              (doseq [k [:source-ontology-id :target-ontology-id]
                                      :when (contains? e k)]
                                (require! (= ontology-id (get e k))
                                          "Contributions contain local edges; use create-relationship! for cross-ontology edges"))
                              (let [edge (state/canonical-edge
                                           (state/edge ontology-id (rewrite (or (:subject e) (:source-uri e)))
                                                       (:predicate e) (rewrite (or (:object e) (:target-uri e)))))
                                    existing (matching-edge s edge)
                                    current (matching-edge candidate edge)
                                    chosen (:relationship-id e)]
                                (when chosen
                                  (require! (uuid? chosen) "Relationship ID must be a UUID")
                                  (when (@claimed-relationships chosen)
                                    (fail! ::anom/conflict "Relationship ID already exists"))
                                  (vswap! claimed-relationships conj chosen))
                                (when (and existing chosen (not= chosen (:relationship-id existing)))
                                  (fail! ::anom/conflict "Import entry resolves to a relationship with a different identifier"))
                                (when (and chosen (not existing)
                                           (or (relationship-taken? s ontology-id chosen)
                                               (contains? (:retired-relationship-ids s) [ontology-id chosen])))
                                  (fail! ::anom/conflict "Relationship ID already exists"))
                                (when existing
                                  (vswap! conflicts into (import-options/relationship-conflicts existing e)))
                                (cond
                                  (and existing (= :keep on-existing))
                                  (if (and (import-options/has-none? (:metadata existing))
                                           (not (import-options/has-none? (:metadata e))))
                                    (state/put-edge candidate (assoc (or current existing) :metadata (:metadata e)))
                                    candidate)

                                  :else
                                  (state/put-edge candidate
                                    (-> (or (some-> current (select-keys [:source-ontology-id :target-ontology-id :source-uri
                                                                           :target-uri :predicate]))
                                            edge)
                                        (merge (select-keys e [:metadata]))
                                        (assoc :created-at recorded-at
                                               :relationship-id (or (:relationship-id existing) chosen
                                                                    (:relationship-id current)
                                                                    (random-uuid))))))))
                            candidate relationships)
          candidate (prepare-schema s candidate ontology-id rewrite tbox abox rdf-triples)
          report (import-options/report @conflicts fates)]
      (when (and (= :fail on-existing) (seq (:conflicts report)))
        (import-failure! (:conflicts report) report))
      {:type :ontology/contribution-imported
       :body {:ontology-id ontology-id :contribution-id contribution-id :source source
              :input (dissoc p :command/name :command/id :command/timestamp)
              :changes (delta/changes s candidate ontology-id)
              :canonical-map canonical :resolution (select-keys resolution [:exact-matches :semantic-matches :matches])
              :recorded-at recorded-at}
       :result (merge {:contribution-id contribution-id :concept-count (count (get-in candidate [:indexes :concept-uris ontology-id]))
                       :relationship-count (count (get-in candidate [:indexes :outgoing ontology-id])) :canonical-map canonical}
                      report)})))

(defn operation-plan
  "How one command mutates the graph: the ontology it is scoped to (nil for ontology
   creation), the key that makes it idempotent, and the change constructor. Every path
   that validates a mutation (single commands, prepared batches, vocabularies) uses it.
   An import's similarity matching reads semantic, prepared from the context (see
   index-layer/semantic-resolution); no other command uses it."
  ([command-name command] (operation-plan command-name command nil))
  ([command-name {:keys [command/id] :as command} semantic]
  (let [scoped (fn [oid change] {:oid oid :request-id id :change change})
        lifecycle (fn [event-type] (scoped (:ontology-id command) #(lifecycle/prepare % command event-type)))]
    (case command-name
      :ontology/create-ontology (scoped nil (create-ontology-change command))
      :ontology/create-concept (scoped (:ontology-id command) (create-concept-change command))
      :ontology/update-concept (scoped (:ontology-id command) (update-concept-change command))
      :ontology/delete-concept (lifecycle :ontology/concept-deleted)
      :ontology/rename-concept (lifecycle :ontology/concept-renamed)
      :ontology/merge-concepts (lifecycle :ontology/concepts-merged)
      :ontology/create-relationship (scoped (:source-ontology-id command) (create-relationship-change command))
      :ontology/update-relationship (scoped (:ontology-id command) (update-relationship-change command))
      :ontology/retract-relationship (scoped (:ontology-id command) (retract-relationship-change command))
      :ontology/register-predicate (scoped (:ontology-id command) (register-predicate-change command))
      :ontology/declare-class (scoped (:ontology-id command) (declare-class-change command))
      :ontology/update-ontology (scoped (:ontology-id command) (update-ontology-change command))
      :ontology/update-predicate (scoped (:ontology-id command) (update-predicate-change command))
      :ontology/update-class (scoped (:ontology-id command) (update-class-change command))
      :ontology/import-contribution {:oid (:ontology-id command) :request-id (:contribution-id command)
                                     :change #(prepare-contribution % command semantic)}
      :ontology/import-export {:oid (:ontology-id command) :request-id (:contribution-id command)
                               :change (fn [_] (fail! ::anom/incorrect "An export import is staged, not a single change"))}))))

(defn- stage-change
  "Stage one change against the batch's state: its events applied, its restriction scope and schema
   ontologies carried forward. A failure throws, failing the whole command."
  [batch command oid request-id change]
  (let [result (prepare-change (:state batch) command oid request-id nil change {:defer-restrictions? true})]
    (when (::anom/category result) (throw (ex-info (::anom/message result) result)))
    (-> batch
        (update :state #(reduce state/apply-event % (:command-result/events result)))
        (update :events into (:command-result/events result))
        (assoc :data (:command-result/data result))
        (update :scope constraints/merge-scopes (::restriction-scope result))
        (update :schema-ontologies into (::schema-ontologies result)))))

(defn- stage-export-import
  "The result of importing an export whose schema must change: each schema operation, then the
   contribution, staged against the state the one before leaves, as one command result with a single
   guard over the whole ontology."
  [s oid request-id contribution plan semantic]
  (let [schema-batch (reduce (fn [batch [command-name request]]
                               (let [command (assoc request :ontology-id oid :command/id (random-uuid)
                                                            :command/name command-name)
                                     {:keys [request-id change]} (operation-plan command-name command)]
                                 (stage-change batch command oid request-id change)))
                             {:state s :events [] :scope constraints/no-scope :schema-ontologies #{}}
                             plan)
        {:keys [change]} (operation-plan :ontology/import-contribution contribution semantic)
        batch (stage-change schema-batch contribution oid request-id change)]
    (when (seq (:schema-ontologies batch)) (check-schema! (:state batch) (:schema-ontologies batch)))
    (check-restrictions! (:state batch) (:scope batch))
    {:command-result/events (:events batch)
     :command-result/data (:data batch)
     :command-result/cas (mutation-guard s oid request-id)}))

(defn- run-export-import
  "Import an export: the schema it declares applies in the same append as its data."
  [ctx]
  (try
    (when-not (tenant-scoped? ctx) (fail! ::anom/forbidden "A tenant-id is required"))
    (let [command (:command ctx)
          oid (:ontology-id command)
          request-id (:contribution-id command)
          contribution (assoc command :command/name :ontology/import-contribution :preserve-entity-types? true)
          semantic (:ontology/semantic-resolution ctx)
          cached (state/read-request ctx oid request-id)]
      (if cached
        (prepare-change nil contribution oid request-id cached nil)
        (let [s (state/read-state ctx)
              _ (require-ontology! s oid)
              plan (lossless/schema-plan (get-in s [:ontologies oid]) (:classes command) (:policies command))]
          (if (empty? plan)
            (prepare-change s contribution oid request-id nil #(prepare-contribution % contribution semantic))
            (stage-export-import s oid request-id contribution plan semantic)))))
    (catch Exception e
      (if (::anom/category (ex-data e)) (ex-data e)
          {::anom/category ::anom/fault ::anom/message (.getMessage e) ::exception e}))))

(defn- run-plan [ctx command-name]
  (let [{:keys [oid request-id change]} (operation-plan command-name (:command ctx) (:ontology/semantic-resolution ctx))]
    (command-result ctx oid request-id change)))

(defcommand :ontology create-ontology {:authorized? tenant-scoped?} [ctx] (run-plan ctx :ontology/create-ontology))
(defcommand :ontology create-concept {:authorized? tenant-scoped?} [ctx] (run-plan ctx :ontology/create-concept))
(defcommand :ontology update-concept {:authorized? tenant-scoped?} [ctx] (run-plan ctx :ontology/update-concept))
(defcommand :ontology delete-concept {:authorized? tenant-scoped?} [ctx] (run-plan ctx :ontology/delete-concept))
(defcommand :ontology rename-concept {:authorized? tenant-scoped?} [ctx] (run-plan ctx :ontology/rename-concept))
(defcommand :ontology merge-concepts {:authorized? tenant-scoped?} [ctx] (run-plan ctx :ontology/merge-concepts))
(defcommand :ontology create-relationship {:authorized? tenant-scoped?} [ctx] (run-plan ctx :ontology/create-relationship))
(defcommand :ontology update-relationship {:authorized? tenant-scoped?} [ctx] (run-plan ctx :ontology/update-relationship))
(defcommand :ontology retract-relationship {:authorized? tenant-scoped?} [ctx] (run-plan ctx :ontology/retract-relationship))
(defcommand :ontology register-predicate {:authorized? tenant-scoped?} [ctx] (run-plan ctx :ontology/register-predicate))
(defcommand :ontology declare-class {:authorized? tenant-scoped?} [ctx] (run-plan ctx :ontology/declare-class))
(defcommand :ontology update-ontology {:authorized? tenant-scoped?} [ctx] (run-plan ctx :ontology/update-ontology))
(defcommand :ontology update-predicate {:authorized? tenant-scoped?} [ctx] (run-plan ctx :ontology/update-predicate))
(defcommand :ontology update-class {:authorized? tenant-scoped?} [ctx] (run-plan ctx :ontology/update-class))
(defcommand :ontology import-contribution {:authorized? tenant-scoped?} [ctx] (run-plan ctx :ontology/import-contribution))
(defcommand :ontology import-export {:authorized? tenant-scoped?} [ctx] (run-export-import ctx))
