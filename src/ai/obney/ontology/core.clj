(ns ai.obney.ontology.core
  "Validated public operations and expected-error handling."
  (:refer-clojure :exclude [ancestors descendants])
  (:require [ai.obney.ontology.core.api-schemas :as-alias api]
            [ai.obney.ontology.core.errors :as errors]
            [malli.core :as m]
            [malli.util :as mu]
            [ai.obney.ontology.core.analysis :as analysis]
            [ai.obney.ontology.core.index-layer :as index-layer]
            [ai.obney.ontology.core.operations :as operations]
            [clojure.string :as str]))

(defn- nonblank? [x] (and (string? x) (not (str/blank? x))))
(defn- ontology-id! [id]
  (errors/require! (or (uuid? id) (nonblank? id)) "Ontology ID must be a UUID or nonblank string"))
(defn- request! [request]
  (errors/require! (map? request) "Request must be a map"))
(defn- scoped [ctx ontology-id f]
  (errors/call ctx #(do (ontology-id! ontology-id) (f))))
(defn- scoped-request [ctx ontology-id request f]
  (scoped ctx ontology-id #(do (request! request) (f))))

(defn- schema-keys
  "The keys a request schema declares, looking through :and."
  [schema]
  (let [schema (m/deref (m/schema schema))]
    (case (m/type schema)
      :map (set (mu/keys schema))
      :and (into #{} (mapcat schema-keys) (m/children schema))
      #{})))
(def ^:private entry-fields
  (delay (apply disj (schema-keys ::api/concept-request) [:request-id :expected-revision])))
(def ^:private operation-fields
  (delay {:create-ontology! (schema-keys ::api/ontology-request)
          :create-concept! (schema-keys ::api/concept-request)
          :update-concept! (schema-keys ::api/update-request)
          :changes (schema-keys ::api/changes)
          :create-relationship! (schema-keys ::api/relationship-request)
          :import-contribution! (schema-keys ::api/contribution-request)
          :import-rdf! (schema-keys ::api/rdf-request)
          :delete-concept! (schema-keys ::api/delete-request)
          :rename-concept! (schema-keys ::api/rename-request)
          :merge-concepts! (schema-keys ::api/merge-request)
          :update-relationship! (schema-keys ::api/update-relationship-request)
          :retract-relationship! (schema-keys ::api/retract-relationship-request)
          :register-predicate! (schema-keys ::api/predicate-request)
          :declare-class! (schema-keys ::api/class-request)
          :update-class! (schema-keys ::api/update-class-request)
          :update-predicate! (schema-keys ::api/update-predicate-request)
          :update-ontology! (schema-keys ::api/update-ontology-request)
          :concept-entry @entry-fields
          :relationship-entry (schema-keys ::api/local-edge)}))

(defn- supported!
  "Reject any key of request that the operation does not support, naming each one."
  [request operation label]
  (errors/reject-unsupported! request (get @operation-fields operation) label))

(defn- supported-entries! [entries operation label]
  (doseq [entry entries :when (map? entry)] (supported! entry operation label)))

(defn- supported-import! [request operation]
  (supported! request operation (name operation))
  (when (= operation :import-contribution!)
    (supported-entries! (:concepts request) :concept-entry "import concept entry")
    (supported-entries! (:relationships request) :relationship-entry "import relationship entry")))

(defn- check-create-ontology! [_ request]
  (request! request)
  (supported! request :create-ontology! "create-ontology!")
  (when (contains? request :ontology-id) (ontology-id! (:ontology-id request))))
(defn- check-create-concept! [{:keys [ontology-id]} request]
  (ontology-id! ontology-id)
  (request! request)
  (supported! request :create-concept! "create-concept!")
  (when (contains? request :concept-id)
    (errors/require! (uuid? (:concept-id request)) "Concept ID must be a UUID")))
(defn- check-concept-command! [fields {:keys [ontology-id concept-id]} request]
  (ontology-id! ontology-id)
  (request! request)
  (supported! request fields (name fields))
  (errors/require! (uuid? concept-id) "Concept ID must be a UUID"))
(defn- check-update-concept! [positional request]
  (request! request)
  (supported! request :update-concept! "update-concept!")
  (when (map? (:changes request))
    (supported! (:changes request) :changes "update-concept! changes"))
  (check-concept-command! :update-concept! positional request))
(defn- check-create-relationship! [_ request]
  (request! request)
  (supported! request :create-relationship! "create-relationship!")
  (when (contains? request :relationship-id)
    (errors/require! (uuid? (:relationship-id request)) "Relationship ID must be a UUID"))
  (ontology-id! (:source-ontology-id request))
  (ontology-id! (:target-ontology-id request)))
(defn- check-relationship-command! [fields {:keys [ontology-id relationship-id]} request]
  (ontology-id! ontology-id)
  (request! request)
  (supported! request fields (name fields))
  (errors/require! (uuid? relationship-id) "Relationship ID must be a UUID"))
(defn- check-register-predicate! [{:keys [ontology-id]} request]
  (ontology-id! ontology-id)
  (request! request)
  (supported! request :register-predicate! "register-predicate!"))
(defn- check-declare-class! [{:keys [ontology-id]} request]
  (ontology-id! ontology-id)
  (request! request)
  (supported! request :declare-class! "declare-class!"))
(defn- check-update-class! [{:keys [ontology-id]} request]
  (ontology-id! ontology-id)
  (request! request)
  (supported! request :update-class! "update-class!"))
(defn- check-update-predicate! [{:keys [ontology-id]} request]
  (ontology-id! ontology-id)
  (request! request)
  (supported! request :update-predicate! "update-predicate!"))
(defn- check-update-ontology! [{:keys [ontology-id]} request]
  (ontology-id! ontology-id)
  (request! request)
  (supported! request :update-ontology! "update-ontology!"))
(defn- check-import! [operation {:keys [ontology-id]} request]
  (ontology-id! ontology-id)
  (request! request)
  (supported-import! request operation))

(def ^:private operation-checks
  "Each batchable operation: the positional identifiers its single form takes, and the
   validation that single form runs before dispatching."
  {:create-ontology {:positional [] :check check-create-ontology!}
   :create-concept {:positional [:ontology-id] :check check-create-concept!}
   :update-concept {:positional [:ontology-id :concept-id] :check check-update-concept!}
   :delete-concept {:positional [:ontology-id :concept-id] :check (partial check-concept-command! :delete-concept!)}
   :rename-concept {:positional [:ontology-id :concept-id] :check (partial check-concept-command! :rename-concept!)}
   :merge-concepts {:positional [:ontology-id :concept-id] :check (partial check-concept-command! :merge-concepts!)}
   :create-relationship {:positional [] :check check-create-relationship!}
   :update-relationship {:positional [:ontology-id :relationship-id]
                         :check (partial check-relationship-command! :update-relationship!)}
   :retract-relationship {:positional [:ontology-id :relationship-id]
                          :check (partial check-relationship-command! :retract-relationship!)}
   :register-predicate {:positional [:ontology-id] :check check-register-predicate!}
   :declare-class {:positional [:ontology-id] :check check-declare-class!}
   :update-class {:positional [:ontology-id] :check check-update-class!}
   :update-predicate {:positional [:ontology-id] :check check-update-predicate!}
   :update-ontology {:positional [:ontology-id] :check check-update-ontology!}
   :import-contribution {:positional [:ontology-id] :check (partial check-import! :import-contribution!)}})

(defn validated-command
  "Validate [operation args] exactly as the operation's single form would, and return the
   command name and request it sends. Throws an anomaly for an unknown operation or invalid args."
  [operation args]
  (let [{:keys [positional check]} (get operation-checks operation)]
    (errors/require! (some? check) (str "Unknown operation: " (pr-str operation)))
    (errors/require! (map? args) "Request must be a map")
    (let [fixed (select-keys args positional)
          request (apply dissoc args positional)]
      (check fixed request)
      (let [command-name (operations/command-names operation)
            request (operations/command-request operation args)]
        (when-let [anomaly (or (operations/request-anomaly command-name request)
                               (operations/schema-anomaly command-name (operations/->command command-name request)))]
          (throw (ex-info (:cognitect.anomalies/message anomaly) anomaly)))
        {:command-name command-name :request request}))))

(defn create-ontology! [ctx request]
  (errors/call ctx #(do (check-create-ontology! nil request)
                        (operations/create-ontology! ctx request))))
(defn create-concept! [ctx ontology-id request]
  (errors/call ctx #(do (check-create-concept! {:ontology-id ontology-id} request)
                        (operations/create-concept! ctx ontology-id request))))
(defn update-concept! [ctx ontology-id concept-id request]
  (errors/call ctx #(do (check-update-concept! {:ontology-id ontology-id :concept-id concept-id} request)
                        (operations/update-concept! ctx ontology-id concept-id request))))
(defn delete-concept! [ctx ontology-id concept-id request]
  (errors/call ctx #(do (check-concept-command! :delete-concept! {:ontology-id ontology-id :concept-id concept-id} request)
                        (operations/delete-concept! ctx ontology-id concept-id request))))
(defn merge-concepts! [ctx ontology-id concept-id request]
  (errors/call ctx #(do (check-concept-command! :merge-concepts! {:ontology-id ontology-id :concept-id concept-id} request)
                        (operations/merge-concepts! ctx ontology-id concept-id request))))
(defn rename-concept! [ctx ontology-id concept-id request]
  (errors/call ctx #(do (check-concept-command! :rename-concept! {:ontology-id ontology-id :concept-id concept-id} request)
                        (operations/rename-concept! ctx ontology-id concept-id request))))
(defn create-relationship! [ctx request]
  (errors/call ctx #(do (check-create-relationship! nil request)
                        (operations/create-relationship! ctx request))))
(defn update-relationship! [ctx ontology-id relationship-id request]
  (errors/call ctx #(do (check-relationship-command! :update-relationship!
                                                     {:ontology-id ontology-id :relationship-id relationship-id} request)
                        (operations/update-relationship! ctx ontology-id relationship-id request))))
(defn retract-relationship! [ctx ontology-id relationship-id request]
  (errors/call ctx #(do (check-relationship-command! :retract-relationship!
                                                     {:ontology-id ontology-id :relationship-id relationship-id} request)
                        (operations/retract-relationship! ctx ontology-id relationship-id request))))
(defn register-predicate! [ctx ontology-id request]
  (errors/call ctx #(do (check-register-predicate! {:ontology-id ontology-id} request)
                        (operations/register-predicate! ctx ontology-id request))))
(defn declare-class! [ctx ontology-id request]
  (errors/call ctx #(do (check-declare-class! {:ontology-id ontology-id} request)
                        (operations/declare-class! ctx ontology-id request))))
(defn update-class! [ctx ontology-id request]
  (errors/call ctx #(do (check-update-class! {:ontology-id ontology-id} request)
                        (operations/update-class! ctx ontology-id request))))
(defn update-predicate! [ctx ontology-id request]
  (errors/call ctx #(do (check-update-predicate! {:ontology-id ontology-id} request)
                        (operations/update-predicate! ctx ontology-id request))))
(defn update-ontology! [ctx ontology-id request]
  (errors/call ctx #(do (check-update-ontology! {:ontology-id ontology-id} request)
                        (operations/update-ontology! ctx ontology-id request))))
(defn import-contribution! [ctx ontology-id request]
  (errors/call ctx #(do (check-import! :import-contribution! {:ontology-id ontology-id} request)
                        (operations/import-contribution! ctx ontology-id request))))
(defn import-rdf! [ctx ontology-id request]
  (scoped-request ctx ontology-id request
    #(do (supported-import! request :import-rdf!)
         (operations/import-rdf! ctx ontology-id request))))

(def graph-event-types operations/graph-event-types)

(defn get-ontology [ctx ontology-id]
  (scoped ctx ontology-id #(operations/get-ontology ctx ontology-id)))
(defn list-ontologies [ctx]
  (errors/call ctx #(operations/list-ontologies ctx)))
(defn ontology-exists? [ctx ontology-id]
  (scoped ctx ontology-id #(operations/ontology-exists? ctx ontology-id)))
(defn get-revision [ctx ontology-id]
  (scoped ctx ontology-id #(operations/get-revision ctx ontology-id)))
(def ^:private concept-selection-keys
  #{:ontology-id :ontology-ids :scope :broader-uri :class :classes :exclude-classes :uris :order :limit :after})
(def ^:private concept-count-keys (conj (disj concept-selection-keys :order :limit :after) :group-by))
(defn- with-concept-filters
  ([ctx filters f] (with-concept-filters ctx filters f concept-selection-keys))
  ([ctx filters f allowed]
  (errors/call ctx
    #(do (request! filters)
         (errors/reject-unsupported! filters allowed "concept selection")
         (when (contains? filters :group-by)
           (errors/require! (= :class (:group-by filters)) "Group-by must be :class"))
         (when (contains? filters :ontology-id) (ontology-id! (:ontology-id filters)))
         (when (contains? filters :ontology-ids)
           (errors/require! (coll? (:ontology-ids filters)) "Ontology IDs must be a collection")
           (doseq [id (:ontology-ids filters)] (ontology-id! id)))
         (errors/require! (not (and (contains? filters :ontology-id) (contains? filters :ontology-ids)))
                          "Supply ontology-id or ontology-ids, not both")
         (when (some? (:scope filters))
           (errors/require! (or (keyword? (:scope filters)) (string? (:scope filters)))
                            "Scope must be a keyword or string"))
         (when (contains? filters :uris)
           (errors/require! (or (contains? filters :ontology-id) (contains? filters :ontology-ids))
                            "URIs are read from named ontologies: supply ontology-id or ontology-ids")
           (errors/require! (coll? (:uris filters)) "URIs must be a collection")
           (doseq [uri (:uris filters)] (errors/require! (nonblank? uri) "URI must be a nonblank string")))
         (when (some? (:order filters))
           (errors/require! (#{:uri :oldest :newest :degree} (:order filters)) "Order must be :uri, :oldest, :newest or :degree"))
         (when (some? (:limit filters))
           (errors/require! (pos-int? (:limit filters)) "Limit must be a positive integer"))
         (when (contains? filters :after)
           (errors/require! (nonblank? (:after filters)) "After must be a cursor a read gave")
           (errors/require! (or (contains? filters :ontology-id) (= 1 (count (:ontology-ids filters))))
                            "A cursor pages the read of one ontology"))
         (when (some? (:class filters))
           (errors/require! (nonblank? (:class filters)) "Class must be a nonblank string"))
         (when (contains? filters :classes)
           (errors/require! (let [c (:classes filters)]
                              (and (coll? c) (not (map? c)) (seq c) (every? nonblank? c)))
                            ":classes must be a nonempty collection of nonblank class names")
           (errors/require! (nil? (:class filters)) "Supply :class or :classes, not both"))
         (when (some? (:broader-uri filters))
           (errors/require! (nonblank? (:broader-uri filters)) "Broader URI must be a nonblank string"))
         (f)))))
(defn get-concepts
  ([ctx] (get-concepts ctx {}))
  ([ctx filters]
   (with-concept-filters ctx filters #(operations/get-concepts ctx filters))))
(defn count-concepts
  ([ctx] (count-concepts ctx {}))
  ([ctx selection]
   (with-concept-filters ctx selection #(operations/count-concepts ctx selection) concept-count-keys)))
(defn get-concept [ctx ontology-id concept-id]
  (scoped ctx ontology-id
    #(do (errors/require! (uuid? concept-id) "Concept ID must be a UUID")
         (operations/get-concept ctx ontology-id concept-id))))
(defn get-concept-by-uri [ctx ontology-id uri]
  (scoped ctx ontology-id
    #(do (errors/require! (nonblank? uri) "Concept URI must be a nonblank string")
         (operations/get-concept-by-uri ctx ontology-id uri))))
(defn get-concept-map
  ([ctx] (get-concept-map ctx {}))
  ([ctx filters]
   (with-concept-filters ctx filters #(operations/get-concept-map ctx filters))))
(def ^:private relationship-selection-keys #{:property :concept :concepts :direction :transitive? :limit :after})
(def ^:private relationship-count-keys (conj (disj relationship-selection-keys :limit :after) :group-by))
(defn- selection! [selection allowed]
  (request! selection)
  (errors/reject-unsupported! selection allowed "relationship selection")
  (when (contains? selection :group-by)
    (errors/require! (= :property (:group-by selection)) "Group-by must be :property"))
  (doseq [k [:property :concept] :when (contains? selection k)]
    (errors/require! (nonblank? (get selection k)) (str (name k) " must be a nonblank string")))
  (when (contains? selection :limit)
    (errors/require! (pos-int? (:limit selection)) "Limit must be a positive integer"))
  (when (contains? selection :after)
    (errors/require! (nonblank? (:after selection)) "After must be a cursor a read gave"))
  (when (contains? selection :concepts)
    (errors/require! (not (contains? selection :concept)) "Supply concept or concepts, not both")
    (errors/require! (and (coll? (:concepts selection)) (not (map? (:concepts selection)))
                          (every? nonblank? (:concepts selection)))
                     "Concepts must be a collection of nonblank strings"))
  (when (contains? selection :direction)
    (errors/require! (#{:outgoing :incoming :both} (:direction selection)) "Direction must be :outgoing, :incoming or :both")
    (errors/require! (or (contains? selection :concept) (contains? selection :concepts)) "A direction needs a concept or concepts"))
  (when (contains? selection :transitive?)
    (errors/require! (boolean? (:transitive? selection)) "Transitive? must be a boolean")
    (errors/require! (not (and (:transitive? selection) (contains? selection :concepts)))
                     "A transitive read needs a single concept, not concepts")
    (errors/require! (or (not (:transitive? selection)) (and (:property selection) (:concept selection)))
                     "A transitive read needs a property and a concept")))
(defn get-relationships
  ([ctx ontology-id] (scoped ctx ontology-id #(operations/get-relationships ctx ontology-id)))
  ([ctx ontology-id selection]
   (scoped ctx ontology-id #(do (selection! selection relationship-selection-keys)
                                (operations/get-relationships ctx ontology-id selection)))))
(defn count-relationships
  ([ctx ontology-id] (scoped ctx ontology-id #(operations/count-relationships ctx ontology-id)))
  ([ctx ontology-id selection]
   (scoped ctx ontology-id #(do (selection! selection relationship-count-keys)
                                (operations/count-relationships ctx ontology-id selection)))))
(defn summarize-graph
  ([ctx ontology-id] (scoped ctx ontology-id #(operations/summarize-graph ctx ontology-id)))
  ([ctx ontology-id request]
   (scoped ctx ontology-id #(do (request! request)
                                (errors/reject-unsupported! request #{:top} "summary request")
                                (when (contains? request :top)
                                  (errors/require! (pos-int? (:top request)) "Top must be a positive integer"))
                                (operations/summarize-graph ctx ontology-id request)))))
(defn- finite-number? [x] (and (number? x) (Double/isFinite (double x))))
(defn- finite-nonnegative? [x] (and (finite-number? x) (not (neg? x))))
(defn- score-path? [x] (and (vector? x) (seq x) (every? #(or (keyword? %) (nonblank? %)) x)))
(defn- traversal!
  "Validate a traversal request: a closed map of the allowed keys, with a concept (or seeds)."
  [request allowed]
  (request! request)
  (errors/reject-unsupported! request allowed "traversal")
  (when (contains? request :concept)
    (errors/require! (nonblank? (:concept request)) "Concept must be a nonblank string"))
  (when (contains? request :seeds)
    (errors/require! (and (coll? (:seeds request)) (not (map? (:seeds request))) (seq (:seeds request))
                          (every? nonblank? (:seeds request)))
                     "Seeds must be a nonempty collection of nonblank strings"))
  (when (some? (:properties request))
    (errors/require! (and (coll? (:properties request)) (not (map? (:properties request)))
                          (every? nonblank? (:properties request)))
                     "Properties must be a collection of nonblank strings"))
  (when (contains? request :direction)
    (errors/require! (#{:outgoing :incoming :both} (:direction request)) "Direction must be :outgoing, :incoming or :both"))
  (doseq [k [:max-depth :max-results] :when (contains? request k)]
    (errors/require! (if (= k :max-depth) (nat-int? (k request)) (pos-int? (k request)))
                     (str (if (= k :max-depth) "Max depth must be a nonnegative integer" "Max results must be a positive integer"))))
  (doseq [k [:decay :min-activation] :when (contains? request k)]
    (errors/require! (let [x (k request)] (and (number? x) (Double/isFinite (double x)) (not (neg? x))))
                     (str (case k :decay "Decay" :min-activation "Minimum activation") " must be a finite nonnegative number")))
  (when (contains? request :default-weight)
    (errors/require! (finite-nonnegative? (:default-weight request)) "Default weight (:default-weight) must be a finite nonnegative number"))
  (when (contains? request :score-path)
    (errors/require! (score-path? (:score-path request)) "Score path (:score-path) must be a nonempty vector of keywords or nonblank strings"))
  (when (contains? request :default-score)
    (errors/require! (contains? request :score-path) "Default score (:default-score) needs a score path")
    (errors/require! (finite-number? (:default-score request)) "Default score (:default-score) must be a finite number"))
  (when (contains? request :weights)
    (errors/require! (let [w (:weights request)]
                       (and (map? w) (every? nonblank? (keys w))
                            (every? #(and (number? %) (Double/isFinite (double %)) (not (neg? %))) (vals w))))
                     "Weights must map nonblank properties to finite nonnegative numbers")))
(defn neighbours [ctx ontology-id request]
  (scoped ctx ontology-id
    #(do (traversal! request #{:concept :properties :direction})
         (errors/require! (contains? request :concept) "Neighbours need a concept")
         (operations/neighbours ctx ontology-id request))))
(defn expand [ctx ontology-id request]
  (scoped ctx ontology-id
    #(do (traversal! request #{:seeds :properties :direction :weights :decay :max-depth :min-activation :max-results :default-weight :score-path :default-score})
         (errors/require! (contains? request :seeds) "Expansion needs seeds")
         (operations/expand ctx ontology-id request))))
(defn- closure-request [ctx ontology-id request f]
  (scoped ctx ontology-id
    #(do (traversal! request #{:concept :properties :max-depth})
         (errors/require! (contains? request :concept) "A hierarchy walk needs a concept")
         (f ctx ontology-id request))))
(defn ancestors [ctx ontology-id request] (closure-request ctx ontology-id request operations/ancestors))
(defn descendants [ctx ontology-id request] (closure-request ctx ontology-id request operations/descendants))
(defn- bounds! [request ks]
  (doseq [k ks :when (contains? request k)]
    (errors/require! (pos-int? (get request k)) (str (name k) " must be a positive integer"))))
(defn paths [ctx ontology-id request]
  (scoped ctx ontology-id
    #(do (request! request)
         (errors/reject-unsupported! request #{:from :to :properties :direction :max-depth :max-paths} "traversal")
         (errors/require! (nonblank? (:from request)) "Paths need a :from concept")
         (let [to (:to request)]
           (errors/require! (or (nonblank? to)
                                (and (map? to) (nonblank? (:uri to)) (some? (:ontology-id to))
                                     (every? #{:ontology-id :uri} (keys to))))
                            "Paths need a :to concept, a URI or {:ontology-id :uri}"))
         (when (contains? request :properties)
           (errors/require! (and (coll? (:properties request)) (not (map? (:properties request)))
                                 (every? nonblank? (:properties request)))
                            "Properties must be a collection of nonblank strings"))
         (when (contains? request :direction)
           (errors/require! (#{:outgoing :incoming :both} (:direction request))
                            "Direction must be :outgoing, :incoming or :both"))
         (bounds! request [:max-depth :max-paths])
         (operations/paths ctx ontology-id request))))
(defn subgraph [ctx ontology-id request]
  (scoped ctx ontology-id
    #(do (traversal! request #{:seeds :properties :direction :max-depth :max-concepts :rank :decay :weights :default-weight :score-path :default-score})
         (errors/require! (contains? request :seeds) "A subgraph needs seeds")
         (when (contains? request :rank)
           (errors/require! (= :activation (:rank request)) "Rank must be :activation"))
         (errors/require! (or (= :activation (:rank request))
                              (not-any? (partial contains? request) [:decay :weights :default-weight :score-path :default-score]))
                          "Decay, weights and scoring are valid only with :rank :activation")
         (bounds! request [:max-concepts])
         (operations/subgraph ctx ontology-id request))))
(defn get-contributions [ctx ontology-id]
  (scoped ctx ontology-id #(operations/get-contributions ctx ontology-id)))
(defn get-sources [ctx ontology-id]
  (scoped ctx ontology-id #(operations/get-sources ctx ontology-id)))
(defn get-canonical-mappings [ctx ontology-id]
  (scoped ctx ontology-id #(operations/get-canonical-mappings ctx ontology-id)))
(defn export-snapshot
  ([ctx ontology-id] (export-snapshot ctx ontology-id nil))
  ([ctx ontology-id revision]
   (scoped ctx ontology-id
     #(do (when (some? revision)
            (errors/require! (pos-int? revision) "Revision must be a positive integer"))
          (operations/export-snapshot ctx ontology-id revision)))))
(defn export-turtle
  ([ctx ontology-id] (export-turtle ctx ontology-id nil))
  ([ctx ontology-id revision]
   (scoped ctx ontology-id
     #(do (when (some? revision)
            (errors/require! (pos-int? revision) "Revision must be a positive integer"))
          (operations/export-turtle ctx ontology-id revision)))))
;; =============================================================================
;; Search options
;; =============================================================================
(def ^:private graph-option-checks
  (let [weight? #(and (number? %) (Double/isFinite (double %)) (not (neg? %)))]
    {:properties [#(and (coll? %) (not (map? %)) (every? nonblank? %)) "a collection of nonblank strings"]
     :direction [#{:outgoing :incoming :both} ":outgoing, :incoming or :both"]
     :weights [#(and (map? %) (every? nonblank? (keys %)) (every? weight? (vals %)))
               "a map of nonblank property to finite nonnegative number"]
     :decay [weight? "a finite nonnegative number"]
     :max-depth [nat-int? "a nonnegative integer"]
     :min-activation [weight? "a finite nonnegative number"]
     :default-weight [weight? "a finite nonnegative number"]
     :score-path [#(and (vector? %) (seq %) (every? (fn [step] (or (keyword? step) (nonblank? step))) %))
                  "a nonempty vector of keywords or nonblank strings"]
     :default-score [#(and (number? %) (Double/isFinite (double %))) "a finite number"]}))

(defn- graph-options! [options]
  (errors/require! (map? options) "Search :graph-options must be a map")
  (errors/reject-unsupported! options (set (keys graph-option-checks)) "search :graph-options")
  (doseq [[k v] options :let [[ok? expected] (graph-option-checks k)]]
    (errors/require! (and (some? v) (ok? v)) (str "Search :graph-options " k " must be " expected)))
  (errors/require! (or (not (contains? options :default-score)) (contains? options :score-path))
                   "Search :graph-options :default-score needs :score-path"))

(defn- related-requirements! [requirements]
  (errors/require! (and (vector? requirements) (seq requirements) (every? map? requirements))
                   "Search :related must be a nonempty vector of {:property :direction} requirements")
  (doseq [r requirements]
    (errors/reject-unsupported! r #{:property :properties :direction :concepts} "search :related requirement")
    (errors/require! (not (and (contains? r :property) (contains? r :properties)))
                     "Search :related requirement names its properties with :property or :properties, not both")
    (errors/require! (or (contains? r :property) (contains? r :properties))
                     "Search :related requirement needs :property (one property name) or :properties (a nonempty collection)")
    (when (contains? r :property)
      (errors/require! (nonblank? (:property r)) "Search :related requirement :property must be a nonblank property name"))
    (when (contains? r :properties)
      (let [c (:properties r)]
        (errors/require! (and (coll? c) (not (map? c)) (seq c) (every? nonblank? c))
                         "Search :related requirement :properties must be a nonempty collection of nonblank property names")))
    (errors/require! (#{:outgoing :incoming} (:direction r))
                     (str "Search :related requirement :direction must be :outgoing or :incoming, not " (pr-str (:direction r))))
    (when (contains? r :concepts)
      (let [c (:concepts r)]
        (errors/require! (and (coll? c) (not (map? c)) (seq c) (every? nonblank? c))
                         "Search :related requirement :concepts must be a nonempty collection of nonblank concept URIs")))))

(defn- attribute-requirements! [requirements]
  (errors/require! (and (vector? requirements) (seq requirements) (every? map? requirements))
                   "Search :attributes must be a nonempty vector of {:path :values} requirements")
  (doseq [r requirements]
    (errors/reject-unsupported! r #{:path :values} "search :attributes requirement")
    (errors/require! (let [p (:path r)] (and (vector? p) (seq p) (every? #(or (keyword? %) (nonblank? %)) p)))
                     "Search :attributes requirement :path must be a nonempty vector of keys (keywords or nonblank strings)")
    (errors/require! (let [v (:values r)] (and (coll? v) (not (map? v)) (seq v)))
                     "Search :attributes requirement :values must be a nonempty collection of the values allowed")))

(def ^:private search-signals #{:graph :lexical :embedding :late-interaction})
(def ^:private search-fields (delay (schema-keys ::api/search-request)))
(defn search [ctx ontology-id request]
  (scoped-request ctx ontology-id request
    #(do (errors/reject-unsupported! request @search-fields "search")
         (when (contains? request :signals)
           (let [signals (:signals request)]
             (errors/require! (and (set? signals) (seq signals) (every? search-signals signals))
                              (str "Signals must be a nonempty set of " (str/join ", " (map pr-str (sort search-signals)))))))
         (when (map? (:weights request))
           (let [unknown (remove search-signals (keys (:weights request)))]
             (errors/require! (empty? unknown)
                              (str "Weights name signals; unknown: " (str/join ", " (map pr-str (sort-by pr-str unknown)))
                                   ". Signals: " (str/join ", " (map pr-str (sort search-signals)))))))
         (doseq [[option ok? expected] [[:min-scores (fn [v] (and (number? v) (Double/isFinite (double v)))) "a finite number"]
                                        [:windows pos-int? "a positive integer"]]
                 :when (contains? request option)]
           (let [m (get request option)]
             (errors/require! (map? m) (str "Search " option " must be a map of signal name to " expected))
             (let [unknown (remove search-signals (keys m))]
               (errors/require! (empty? unknown)
                                (str "Search " option " names signals; unknown: " (str/join ", " (map pr-str (sort-by pr-str unknown)))
                                     ". Signals: " (str/join ", " (map pr-str (sort search-signals))))))
             (errors/require! (every? ok? (vals m))
                              (str "Search " option " must map each signal to " expected))))
         (when (contains? request :classes)
           (errors/require! (let [c (:classes request)]
                              (and (coll? c) (not (map? c)) (seq c) (every? nonblank? c)))
                            "Search :classes must be a nonempty collection of nonblank class names"))
         (when (contains? request :exclude-classes)
           (errors/require! (let [c (:exclude-classes request)]
                              (and (coll? c) (not (map? c)) (seq c) (every? nonblank? c)))
                            "Search :exclude-classes must be a nonempty collection of nonblank class names"))
         (when (contains? request :related)
           (related-requirements! (:related request)))
         (when (contains? request :attributes)
           (attribute-requirements! (:attributes request)))
         (when (contains? request :graph-options)
           (graph-options! (:graph-options request)))
         (when (contains? request :on-signal-failure)
           (errors/require! (#{:fail :partial} (:on-signal-failure request))
                            "On-signal-failure must be :fail or :partial"))
         (when (some? (:query-text request))
           (errors/require! (string? (:query-text request)) "Query text must be a string"))
         (when (some? (:analyzer request))
           (errors/require! (contains? analysis/names (:analyzer request))
                            (str "Unknown analyzer " (pr-str (:analyzer request)) ": the analyzers are "
                                 (str/join ", " (map pr-str (sort analysis/names))))))
         (when (some? (:lexical-method request))
           (errors/require! (#{:overlap :bm25} (:lexical-method request)) "Unknown lexical method"))
         (when (some? (:seed-uris request))
           (errors/require! (and (coll? (:seed-uris request)) (every? nonblank? (:seed-uris request)))
                            "Seed URIs must be a collection of nonblank strings"))
         (when (contains? request :freshness)
           (errors/require! (#{:latest :available} (:freshness request)) "Freshness must be :latest or :available"))
         (operations/search ctx ontology-id request))))

(defn- pure
  "Run f, a context-free read, returning an expected failure as an anomaly map."
  [f]
  (try (f)
       (catch clojure.lang.ExceptionInfo e
         (if (:cognitect.anomalies/category (ex-data e)) (ex-data e) (throw e)))))

(defn- options! [opts allowed label]
  (errors/require! (or (nil? opts) (map? opts)) (str label " options must be a map"))
  (errors/reject-unsupported! (or opts {}) allowed label))

(defn catch-up-index! [ctx ontology-id index-id]
  (scoped ctx ontology-id #(index-layer/catch-up! ctx ontology-id index-id)))

(defn index-processor
  "A Grain todo-processor handler that catches indexes up as graph changes arrive. See
   ai.obney.ontology.interface/index-processor."
  [{:keys [indexes]}]
  (fn [context]
    (let [ontology-id (:ontology-id (:event context))]
      (if (nil? ontology-id)
        {}
        {:result/effect
         (fn []
           (doseq [index-id (or (seq indexes) (keys (:ontology/indexes context)))
                   :let [result (catch-up-index! context ontology-id index-id)]]
             (when (:cognitect.anomalies/category result)
               (throw (ex-info (str "Index catch-up failed: " (:cognitect.anomalies/message result)) result)))))
         :result/checkpoint :after}))))

(defn index-status [ctx ontology-id index-id]
  (scoped ctx ontology-id #(index-layer/status ctx ontology-id index-id)))

(defn index-entries [ctx ontology-id index-id options]
  (scoped ctx ontology-id
          #(do (options! options #{:freshness} "index-entries")
               (errors/require! (contains? #{nil :latest :available} (:freshness options))
                                "index-entries :freshness is :latest or :available")
               (index-layer/entries ctx ontology-id index-id (:freshness options)))))

(defn fuse [ranked-lists opts]
  (pure
    (fn [] (errors/require! (and (map? ranked-lists)
                               (every? (fn [items] (and (sequential? items) (every? (fn [item] (and (map? item) (nonblank? (:uri item)))) items)))
                                       (vals ranked-lists)))
                          "Ranked lists must map names to sequences of items with a :uri")
         (options! opts #{:weights :k} "fusion")
         (when (contains? opts :k)
           (errors/require! (and (number? (:k opts)) (Double/isFinite (double (:k opts))) (pos? (:k opts)))
                            "Fusion k must be a finite positive number"))
         (when (contains? opts :weights)
           (errors/require! (let [w (:weights opts)]
                              (and (map? w) (every? #(and (number? %) (Double/isFinite (double %)) (not (neg? %))) (vals w))))
                            "Fusion weights must be finite and nonnegative"))
         (operations/fuse ranked-lists opts))))

(defn bm25-scores [documents query opts]
  (pure
    (fn [] (errors/require! (and (sequential? documents) (every? (fn [d] (and (map? d) (contains? d :id) (string? (:text d)))) documents))
                          "Documents must be a sequence of maps with an :id and a :text string")
         (errors/require! (string? query) "Query must be a string")
         (options! opts #{:k1 :b} "BM25")
         (errors/require! (every? #(and (number? %) (Double/isFinite (double %)) (not (neg? %))) (vals opts))
                          "BM25 parameters must be finite and nonnegative")
         (errors/require! (<= (:b opts 0.75) 1) "BM25 b must be between 0 and 1")
         (or (operations/bm25-scores documents query opts) []))))

(defn cosine-similarity [a b] (operations/cosine-similarity a b))
