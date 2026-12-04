(ns ai.obney.ontology.core.schemas
  "Registered storage, request and public function schemas for the ontology library."
  (:require [ai.obney.grain.schema-util.interface :refer [defschemas]]
            [ai.obney.grain.event-store-v3.interface.protocol :as event-store]
            [ai.obney.ontology.core.api-schemas :as-alias api]
            [ai.obney.ontology.core.rdf :as rdf]
            [clojure.string :as str]
            [malli.util :as mu]))

(def scope [:or :keyword :string])
(def restriction
  "An exactly-once restriction: the property and the side of it each instance holds once."
  [:map {:closed true} [:property :string] [:direction [:enum :outgoing :incoming]]])

(def ^:private mutable-fields
  #{:label :description :broader :indicators :attributes
    :scope :alt-labels :provenance :entity-type :labels :comments :see-also :is-defined-by})

(def write-once-path
  "A write-once field of a class's instances: a mutable concept field other than :attributes,
   or one key of the attributes."
  [:or
   (into [:tuple (into [:enum] (sort (disj mutable-fields :attributes)))])
   [:tuple [:= :attributes] [:or :keyword :string]]])

(def policy [:map {:closed true}
                              [:symmetric? {:optional true} :boolean]
                              [:cross-ontology? {:optional true} :boolean]
                              [:hierarchical? {:optional true} :boolean]
                              [:transitive? {:optional true} :boolean]
                              [:inverse {:optional true} :string]
                              [:refines {:optional true} [:vector :string]]
                              [:equivalent-to {:optional true} [:vector :string]]
                              [:domain {:optional true} :string]
                              [:range {:optional true} :string]
                              [:functional? {:optional true} :boolean]
                              [:inverse-functional? {:optional true} :boolean]])
(def policies [:map-of :string policy])
(def rule-changes
  "The rules of a property's policy that may change after registration: a nil value removes a rule."
  [:map {:closed true}
   [:symmetric? {:optional true} [:maybe :boolean]]
   [:cross-ontology? {:optional true} [:maybe :boolean]]
   [:hierarchical? {:optional true} [:maybe :boolean]]
   [:inverse {:optional true} [:maybe :string]]
   [:refines {:optional true} [:maybe [:vector :string]]]
   [:equivalent-to {:optional true} [:maybe [:vector :string]]]
   [:transitive? {:optional true} [:maybe :boolean]]
   [:domain {:optional true} [:maybe :string]]
   [:range {:optional true} [:maybe :string]]
   [:functional? {:optional true} [:maybe :boolean]]
   [:inverse-functional? {:optional true} [:maybe :boolean]]])
(def concept [:map [:uri :string] [:label :string] [:description :string]
              [:scope {:optional true} scope]
              [:broader {:optional true} [:vector :string]]
              [:indicators {:optional true} [:vector :string]]
              [:attributes {:optional true} :map]
              [:entity-type {:optional true} :string]
              [:alt-labels {:optional true} [:vector :string]]
              [:labels {:optional true} [:map-of :string :string]]
              [:comments {:optional true} [:map-of :string :string]]
              [:see-also {:optional true} [:vector :string]]
              [:is-defined-by {:optional true} :string]
              [:provenance {:optional true} :map]])

(def changes [:map
              [:scope {:optional true} scope]
              [:alt-labels {:optional true} [:vector :string]]
              [:labels {:optional true} [:map-of :string :string]]
              [:comments {:optional true} [:map-of :string :string]]
              [:see-also {:optional true} [:vector :string]]
              [:is-defined-by {:optional true} :string]
              [:provenance {:optional true} :map]
              [:entity-type {:optional true} :string]
              [:label {:optional true} :string]
              [:description {:optional true} :string]
              [:broader {:optional true} [:vector :string]]
              [:indicators {:optional true} [:vector :string]]
              [:attributes {:optional true} :map]])

(defn- closed
  "Close only the top-level map of schema; nested records keep their own openness."
  [schema]
  (mu/update-properties schema assoc :closed true))

(defschemas commands
  {:ontology/create-ontology [:map [:name :string] [:scope {:optional true} scope]
                              [:version {:optional true} :string] [:license {:optional true} :string]
                              [:creator {:optional true} :string] [:prefixes {:optional true} [:map-of :string :string]]
                              [:predicate-policies {:optional true} policies]]
   :ontology/create-concept [:and concept [:map [:ontology-id :uuid]]]
   :ontology/delete-concept [:map [:ontology-id :uuid] [:concept-id :uuid]]
   :ontology/rename-concept [:map [:ontology-id :uuid] [:concept-id :uuid] [:new-uri :string]]
   :ontology/merge-concepts [:map [:ontology-id :uuid] [:concept-id :uuid] [:target-concept-id :uuid]]
   :ontology/update-concept [:map [:ontology-id :uuid] [:concept-id :uuid] [:changes changes]]
   :ontology/create-relationship [:map [:source-ontology-id :uuid] [:target-ontology-id :uuid]
                                 [:source-uri :string] [:target-uri :string] [:predicate :string]]
   :ontology/update-relationship [:map [:ontology-id :uuid] [:relationship-id :uuid] [:metadata [:maybe :map]]]
   :ontology/retract-relationship [:map [:ontology-id :uuid] [:relationship-id :uuid]]
   :ontology/register-predicate [:map [:ontology-id :uuid] [:predicate :string] [:policy policy]]
   :ontology/declare-class [:map [:ontology-id :uuid] [:class :string]
                            [:super-classes {:optional true} [:vector :string]]
                            [:disjoint-with {:optional true} [:vector :string]]
                            [:equivalent-to {:optional true} [:vector :string]]
                            [:exactly-once {:optional true} [:vector restriction]]
                            [:write-once {:optional true} [:vector write-once-path]]
                            [:identity-stable? {:optional true} :boolean]
                            [:uri-stable? {:optional true} :boolean]]
   :ontology/update-class [:map [:ontology-id :uuid] [:class :string]
                           [:super-classes {:optional true} [:vector :string]]
                           [:disjoint-with {:optional true} [:vector :string]]
                           [:equivalent-to {:optional true} [:vector :string]]
                           [:exactly-once {:optional true} [:vector restriction]]
                           [:write-once {:optional true} [:vector write-once-path]]
                           [:identity-stable? {:optional true} :boolean]
                            [:uri-stable? {:optional true} :boolean]]
   :ontology/update-predicate [:map [:ontology-id :uuid] [:predicate :string] [:policy rule-changes]]
   :ontology/update-ontology [:map [:ontology-id :uuid]
                              [:name {:optional true} [:maybe :string]]
                              [:description {:optional true} [:maybe :string]]
                              [:scope {:optional true} [:maybe scope]]
                              [:version {:optional true} [:maybe :string]] [:license {:optional true} [:maybe :string]]
                              [:creator {:optional true} [:maybe :string]]
                              [:prefixes {:optional true} [:maybe [:map-of :string :string]]]
                              [:base-uri {:optional true} [:maybe :string]]]
   :ontology/import-contribution [:map [:ontology-id :uuid] [:contribution-id :uuid]
                                 [:expected-revision {:optional true} :int]
                                 [:source [:map [:source-id :uuid] [:content-hash :string]
                                           [:producer {:optional true} :map]]]
                                 [:concepts [:vector concept]]
                                 [:relationships {:optional true} [:vector :map]]
                                 [:tbox {:optional true} :map]
                                 [:abox {:optional true} [:vector :map]]]
   :ontology/import-export [:map [:ontology-id :uuid] [:contribution-id :uuid]
                            [:expected-revision {:optional true} :int]
                            [:source [:map [:source-id :uuid] [:content-hash :string]
                                      [:producer {:optional true} :map]]]
                            [:concepts [:vector concept]]
                            [:classes [:vector :map]]
                            [:policies [:vector :map]]
                            [:relationships {:optional true} [:vector :map]]
                            [:rdf-triples {:optional true} [:vector :map]]]})

(defn record-delta [key-schema value-schema]
  [:map [:upserts [:map-of key-schema value-schema]] [:removals [:vector key-schema]]])
(def concept-key [:tuple :uuid :string])
(def relationship-key [:tuple :uuid :string :string :uuid :string])
(def contribution-changes
  [:map
   [:concepts (record-delta concept-key :map)]
   [:relationships (record-delta relationship-key :map)]
   [:tbox [:map-of :keyword (record-delta :string :map)]]
   [:tbox-removals [:vector :keyword]]
   [:abox (record-delta :string :map)]
   [:rdf-triples [:map [:additions [:vector :map]] [:removals [:vector :map]]]]])

(def lifecycle-event
  [:map [:ontology-id :uuid] [:old-uri :string] [:new-uri [:maybe :string]]
   [:changes contribution-changes] [:affected-ontology-ids [:vector :uuid]]])

(defschemas events
  {:ontology/ontology-created [:map [:ontology-id :uuid] [:name :string] [:scope {:optional true} scope]
                               [:predicate-policies {:optional true} policies] [:created-at :string]]
   :ontology/concept-created [:map [:ontology-id :uuid] [:concept-id :uuid]
                              [:uri :string] [:label :string] [:description :string]
                              [:scope {:optional true} scope] [:created-at :string]]
   :ontology/concept-deleted lifecycle-event
   :ontology/concept-renamed lifecycle-event
   :ontology/concepts-merged lifecycle-event
   :ontology/concept-updated [:map [:ontology-id :uuid] [:concept-id :uuid]
                              [:changes :map] [:updated-at :string]]
   :ontology/relationship-created [:map [:source-ontology-id :uuid] [:target-ontology-id :uuid]
                                   [:source-uri :string] [:target-uri :string] [:predicate :string]]
   :ontology/relationship-metadata-updated [:map [:ontology-id :uuid] [:relationship-id :uuid]
                                            [:source-ontology-id :uuid] [:target-ontology-id :uuid]
                                            [:source-uri :string] [:target-uri :string] [:predicate :string]
                                            [:metadata [:maybe :map]]]
   :ontology/relationship-retracted [:map [:ontology-id :uuid] [:relationship-id :uuid]
                                     [:source-ontology-id :uuid] [:target-ontology-id :uuid]
                                     [:source-uri :string] [:target-uri :string] [:predicate :string]]
   :ontology/predicate-registered [:map [:ontology-id :uuid] [:predicate :string] [:policy :map]]
   :ontology/class-declared [:map [:ontology-id :uuid] [:class :string] [:super-classes [:vector :string]]
                             [:disjoint-with [:vector :string]] [:exactly-once [:vector :map]]
                             [:equivalent-to {:optional true} [:vector :string]]
                             [:write-once {:optional true} [:vector write-once-path]]
                             [:identity-stable? {:optional true} :boolean]
                            [:uri-stable? {:optional true} :boolean]]
   :ontology/class-updated [:map [:ontology-id :uuid] [:class :string] [:changes :map]]
   :ontology/predicate-updated [:map [:ontology-id :uuid] [:predicate :string] [:changes :map]]
   :ontology/ontology-updated [:map [:ontology-id :uuid] [:changes :map]]
   :ontology/contribution-imported [:map [:ontology-id :uuid] [:contribution-id :uuid]
                                    [:source :map] [:changes contribution-changes]
                                    [:canonical-map :map] [:result :map] [:request-hash :string]]})

(defschemas common
  {::api/relationship-metadata [:maybe :map]

   ::api/nonblank-string
   [:and :string [:fn {:error/message "must not be blank"} #(not (str/blank? %))]]

   ::api/ontology-id
   [:or :uuid ::api/nonblank-string]

   ::api/context
   [:map
    [:event-store [:fn {:error/message "must implement Grain EventStore"}
                   #(satisfies? event-store/EventStore %)]]
    [:tenant-id :uuid]]

   ::api/anomaly
   [:map
    [:cognitect.anomalies/category :qualified-keyword]
    [:cognitect.anomalies/message {:optional true} :string]]

   ::api/revision
   [:int {:min 1}]

   ::api/scope
   scope

   ::api/policy
   policy

   ::api/policies
   policies

   ::api/rule-changes
   rule-changes

   ::api/class-declaration
   [:map [:class ::api/nonblank-string] [:super-classes [:vector ::api/nonblank-string]]
    [:disjoint-with [:vector ::api/nonblank-string]] [:equivalent-to [:vector ::api/nonblank-string]]
    [:exactly-once [:vector restriction]]
    [:write-once [:vector write-once-path]] [:identity-stable? :boolean] [:uri-stable? :boolean]]

   ::api/command-options
   [:map [:request-id {:optional true} :uuid] [:expected-revision {:optional true} :int]]})

(defschemas fields
  {::api/concept-definition
   (mu/merge concept
             [:map [:uri ::api/nonblank-string] [:label ::api/nonblank-string] [:description ::api/nonblank-string]])

   ::api/import-fields
   [:map [:contribution-id :uuid] [:source ::api/source]
    [:ontology-id {:optional true} ::api/ontology-id]
    [:expected-revision {:optional true} :int]
    [:resolution-policy {:optional true} ::api/resolution-policy]
    [:on-existing {:optional true} [:enum :replace :keep :fail]]
    [:on-deleted {:optional true} [:enum :recreate :skip]]]

   ::api/field-value
   [:maybe [:or :boolean number? :string :keyword :map sequential? set?]]

   ::api/import-conflict
   [:map [:field :keyword] [:stored ::api/field-value] [:incoming ::api/field-value]
    [:uri {:optional true} ::api/nonblank-string]
    [:relationship-id {:optional true} :uuid] [:subject {:optional true} ::api/nonblank-string]
    [:predicate {:optional true} ::api/nonblank-string] [:object {:optional true} ::api/nonblank-string]]

   ::api/import-deleted
   [:map [:uri ::api/nonblank-string] [:deleted-by {:optional true} :uuid]]

   ::api/import-redirected
   [:map [:uri ::api/nonblank-string] [:survivor ::api/nonblank-string]]

   ::api/changes
   [:and
    (closed
      (mu/merge changes
                [:map [:label {:optional true} ::api/nonblank-string]
                 [:description {:optional true} ::api/nonblank-string]]))
    [:fn {:error/message "must supply at least one mutable field"}
     #(some (partial contains? %) mutable-fields)]]

   ::api/edge
   [:map [:source-ontology-id :uuid] [:source-uri ::api/nonblank-string]
    [:target-ontology-id :uuid] [:target-uri ::api/nonblank-string] [:predicate ::api/nonblank-string]
    [:metadata {:optional true} ::api/relationship-metadata]]

   ::api/source
   [:map [:source-id :uuid] [:content-hash ::api/nonblank-string] [:producer {:optional true} :map]]

   ::api/resolution-policy
   [:map [:match-labels? {:optional true} :boolean]
    [:index {:optional true} :keyword]
    [:similarity-threshold {:optional true}
     [:and number? [:fn {:error/message "must be finite and between 0 and 1"}
                    #(and (Double/isFinite (double %)) (<= 0 % 1))]]]]

   ::api/local-edge
   [:and
    [:map [:predicate ::api/nonblank-string]
     [:subject {:optional true} ::api/nonblank-string] [:object {:optional true} ::api/nonblank-string]
     [:source-uri {:optional true} ::api/nonblank-string] [:target-uri {:optional true} ::api/nonblank-string]
     [:source-ontology-id {:optional true} :uuid] [:target-ontology-id {:optional true} :uuid]
     [:metadata {:optional true} ::api/relationship-metadata]
     [:relationship-id {:optional true} :uuid]]
    [:fn {:error/message "must supply source and target URIs"}
     #(and (or (:subject %) (:source-uri %)) (or (:object %) (:target-uri %)))]]

   ::api/schema-record
   [:map [:uri ::api/nonblank-string] [:label {:optional true} :string]
    [:domain {:optional true} ::api/nonblank-string] [:range {:optional true} ::api/nonblank-string]
    [:datatype {:optional true} ::api/nonblank-string]]

   ::api/individual
   [:map [:uri ::api/nonblank-string] [:type {:optional true} ::api/nonblank-string]
    [:properties {:optional true} :map]]

   ::api/rdf-triple
   [:and
    [:map [:subject ::api/nonblank-string] [:predicate ::api/nonblank-string]
     [:object-uri {:optional true} [:maybe ::api/nonblank-string]]
     [:literal {:optional true} [:maybe :string]]
     [:language {:optional true} [:maybe :string]]
     [:datatype {:optional true} [:maybe ::api/nonblank-string]]]
    [:fn {:error/message "must have a URI object or literal with optional language or datatype"}
     #(if (some? (:object-uri %))
        (every? nil? ((juxt :literal :language :datatype) %))
        (and (string? (:literal %)) (not (and (:language %) (:datatype %)))))]]

   ::api/filters
   [:and
    [:map {:closed true} [:ontology-id {:optional true} ::api/ontology-id]
     [:ontology-ids {:optional true} [:and coll? [:seqable ::api/ontology-id]]]
     [:scope {:optional true} [:maybe ::api/scope]]
     [:broader-uri {:optional true} [:maybe ::api/nonblank-string]]
     [:class {:optional true} [:maybe ::api/nonblank-string]]
     [:classes {:optional true} [:and coll? [:seqable ::api/nonblank-string] [:fn {:error/message "must not be empty"} seq]]]
     [:exclude-classes {:optional true} [:and coll? [:seqable ::api/nonblank-string]]]
     [:uris {:optional true} [:and coll? [:seqable ::api/nonblank-string]]]
     [:order {:optional true} [:maybe [:enum :uri :oldest :newest :degree]]]
     [:limit {:optional true} [:maybe pos-int?]]
     [:after {:optional true} ::api/nonblank-string]]
    [:fn {:error/message "supply at most one ontology selector"}
     #(not (and (contains? % :ontology-id) (contains? % :ontology-ids)))]
    [:fn {:error/message "supply class or classes, not both"}
     #(not (and (some? (:class %)) (contains? % :classes)))]]

   ::api/concept-count-selection
   [:and
    [:map {:closed true} [:ontology-id {:optional true} ::api/ontology-id]
     [:ontology-ids {:optional true} [:and coll? [:seqable ::api/ontology-id]]]
     [:scope {:optional true} [:maybe ::api/scope]]
     [:broader-uri {:optional true} [:maybe ::api/nonblank-string]]
     [:class {:optional true} [:maybe ::api/nonblank-string]]
     [:classes {:optional true} [:and coll? [:seqable ::api/nonblank-string] [:fn {:error/message "must not be empty"} seq]]]
     [:exclude-classes {:optional true} [:and coll? [:seqable ::api/nonblank-string]]]
     [:uris {:optional true} [:and coll? [:seqable ::api/nonblank-string]]]
     [:group-by {:optional true} [:= :class]]]
    [:fn {:error/message "supply at most one ontology selector"}
     #(not (and (contains? % :ontology-id) (contains? % :ontology-ids)))]
    [:fn {:error/message "supply class or classes, not both"}
     #(not (and (some? (:class %)) (contains? % :classes)))]]

   ::api/relationship-count-selection
   [:map {:closed true}
    [:property {:optional true} ::api/nonblank-string]
    [:concept {:optional true} ::api/nonblank-string]
    [:concepts {:optional true} [:and coll? [:seqable ::api/nonblank-string]]]
    [:direction {:optional true} [:enum :outgoing :incoming :both]]
    [:transitive? {:optional true} :boolean]
    [:group-by {:optional true} [:= :property]]]

   ::api/summary-request
   [:map {:closed true} [:top {:optional true} pos-int?]]

   ::api/graph-summary
   [:map {:closed true}
    [:ontology-id :uuid] [:revision nat-int?] [:concept-count nat-int?]
    [:instance-counts [:map-of :string nat-int?]]
    [:relationship-counts [:map-of :string nat-int?]]
    [:attribute-keys [:map-of :string [:vector [:or :keyword :string]]]]
    [:most-connected [:vector [:map {:closed true} [:uri :string] [:label :string] [:class :string] [:degree nat-int?]]]]]

   ::api/relationship-selection
   [:map {:closed true}
    [:property {:optional true} ::api/nonblank-string]
    [:concept {:optional true} ::api/nonblank-string]
    [:concepts {:optional true} [:and coll? [:seqable ::api/nonblank-string]]]
    [:direction {:optional true} [:enum :outgoing :incoming :both]]
    [:transitive? {:optional true} :boolean]
    [:limit {:optional true} pos-int?]
    [:after {:optional true} ::api/nonblank-string]]

   ::api/neighbours-request
   [:map {:closed true}
    [:concept ::api/nonblank-string]
    [:properties {:optional true} [:maybe [:vector ::api/nonblank-string]]]
    [:direction {:optional true} [:enum :outgoing :incoming :both]]]

   ::api/expand-request
   [:map {:closed true}
    [:seeds [:and coll? [:seqable ::api/nonblank-string] [:fn {:error/message "must not be empty"} seq]]]
    [:properties {:optional true} [:maybe [:vector ::api/nonblank-string]]]
    [:direction {:optional true} [:enum :outgoing :incoming :both]]
    [:weights {:optional true} [:map-of ::api/nonblank-string ::api/nonnegative-weight]]
    [:decay {:optional true} ::api/nonnegative-weight]
    [:max-depth {:optional true} nat-int?]
    [:min-activation {:optional true} ::api/nonnegative-weight]
    [:max-results {:optional true} pos-int?]
    [:default-weight {:optional true} ::api/nonnegative-weight]
    [:score-path {:optional true} [:vector {:min 1} [:or :keyword ::api/nonblank-string]]]
    [:default-score {:optional true} [:and number? [:fn {:error/message "must be finite"} #(Double/isFinite (double %))]]]]

   ::api/hierarchy-request
   [:map {:closed true}
    [:concept ::api/nonblank-string]
    [:properties {:optional true} [:maybe [:vector ::api/nonblank-string]]]
    [:max-depth {:optional true} nat-int?]]

   ::api/paths-request
   [:map {:closed true}
    [:from ::api/nonblank-string]
    [:to [:or ::api/nonblank-string
          [:map {:closed true} [:ontology-id ::api/ontology-id] [:uri ::api/nonblank-string]]]]
    [:properties {:optional true} [:maybe [:vector ::api/nonblank-string]]]
    [:direction {:optional true} [:enum :outgoing :incoming :both]]
    [:max-depth {:optional true} pos-int?]
    [:max-paths {:optional true} pos-int?]]

   ::api/subgraph-request
   [:map {:closed true}
    [:seeds [:and coll? [:seqable ::api/nonblank-string] [:fn {:error/message "must not be empty"} seq]]]
    [:properties {:optional true} [:maybe [:vector ::api/nonblank-string]]]
    [:direction {:optional true} [:enum :outgoing :incoming :both]]
    [:max-depth {:optional true} nat-int?]
    [:max-concepts {:optional true} pos-int?]
    [:rank {:optional true} [:enum :activation]]
    [:decay {:optional true} ::api/nonnegative-weight]
    [:weights {:optional true} [:map-of ::api/nonblank-string ::api/nonnegative-weight]]
    [:default-weight {:optional true} ::api/nonnegative-weight]
    [:score-path {:optional true} [:vector {:min 1} [:or :keyword ::api/nonblank-string]]]
    [:default-score {:optional true} [:and number? [:fn {:error/message "must be finite"} #(Double/isFinite (double %))]]]]

   ::api/nonnegative-weight
   [:and number? [:fn {:error/message "must be finite and nonnegative"}
                  #(and (Double/isFinite (double %)) (not (neg? %)))]]

   ::api/concept-key
   [:tuple :uuid :string]

   ::api/canonical-map
   [:map-of :string :string]

   ::api/command-result
   [:map [:ontology-id :uuid] [:revision ::api/revision]]})

(defschemas entries
  {::api/tbox
   [:map {:closed true}
    [:classes {:optional true} [:vector ::api/schema-record]]
    [:object-properties {:optional true} [:vector ::api/schema-record]]
    [:datatype-properties {:optional true} [:vector ::api/schema-record]]]

   ::api/concept-entry
   (closed
     (mu/merge ::api/concept-definition [:map [:concept-id {:optional true} :uuid]]))})

(defschemas requests
  {::api/ontology-request
   (closed
     (mu/merge ::api/command-options
               [:map [:name ::api/nonblank-string] [:scope {:optional true} ::api/scope]
                [:ontology-id {:optional true} ::api/ontology-id]
                [:description {:optional true} :string] [:base-uri {:optional true} :string]
                [:version {:optional true} :string] [:license {:optional true} :string]
                [:creator {:optional true} :string] [:prefixes {:optional true} [:map-of :string :string]]
                [:predicate-policies {:optional true} ::api/policies]]))

   ::api/concept-request
   (closed
     (mu/merge ::api/concept-entry ::api/command-options))

   ::api/delete-request
   (closed (mu/merge ::api/command-options [:map [:ontology-id {:optional true} ::api/ontology-id] [:concept-id {:optional true} :uuid]]))

   ::api/rename-request
   (closed (mu/merge ::api/command-options
                     [:map [:new-uri [:and :string [:fn rdf/uri-reference?]]] [:ontology-id {:optional true} ::api/ontology-id] [:concept-id {:optional true} :uuid]]))

   ::api/merge-request
   (closed (mu/merge ::api/command-options [:map [:target-concept-id :uuid] [:ontology-id {:optional true} ::api/ontology-id] [:concept-id {:optional true} :uuid]]))

   ::api/update-request
   (closed
     (mu/merge ::api/command-options
               [:map [:changes ::api/changes]
                [:ontology-id {:optional true} ::api/ontology-id] [:concept-id {:optional true} :uuid]]))

   ::api/relationship-request
   (closed
     (mu/merge (mu/merge ::api/edge ::api/command-options)
               [:map [:source-ontology-id ::api/ontology-id] [:target-ontology-id ::api/ontology-id]
                [:relationship-id {:optional true} :uuid]]))

   ::api/update-relationship-request
   (closed (mu/merge ::api/command-options [:map [:metadata ::api/relationship-metadata]]))

   ::api/retract-relationship-request
   (closed (mu/merge ::api/command-options [:map]))

   ::api/predicate-request
   (closed (mu/merge ::api/command-options
                     [:map [:predicate ::api/nonblank-string] [:policy ::api/policy]
                      [:ontology-id {:optional true} ::api/ontology-id]]))

   ::api/class-request
   (closed (mu/merge ::api/command-options
                     [:map [:class ::api/nonblank-string]
                      [:super-classes {:optional true} [:vector ::api/nonblank-string]]
                      [:disjoint-with {:optional true} [:vector ::api/nonblank-string]]
                      [:equivalent-to {:optional true} [:vector ::api/nonblank-string]]
                      [:exactly-once {:optional true} [:vector restriction]]
                      [:write-once {:optional true} [:vector write-once-path]]
                      [:identity-stable? {:optional true} :boolean]
                            [:uri-stable? {:optional true} :boolean]
                      [:ontology-id {:optional true} ::api/ontology-id]]))

   ::api/update-class-request
   (closed (mu/merge ::api/command-options
                     [:map [:class ::api/nonblank-string]
                      [:super-classes {:optional true} [:vector ::api/nonblank-string]]
                      [:disjoint-with {:optional true} [:vector ::api/nonblank-string]]
                      [:equivalent-to {:optional true} [:vector ::api/nonblank-string]]
                      [:exactly-once {:optional true} [:vector restriction]]
                      [:write-once {:optional true} [:vector write-once-path]]
                      [:identity-stable? {:optional true} :boolean]
                            [:uri-stable? {:optional true} :boolean]
                      [:ontology-id {:optional true} ::api/ontology-id]]))

   ::api/update-predicate-request
   (closed (mu/merge ::api/command-options
                     [:map [:predicate ::api/nonblank-string] [:policy ::api/rule-changes]
                      [:ontology-id {:optional true} ::api/ontology-id]]))

   ::api/update-ontology-request
   (closed (mu/merge ::api/command-options
                     [:map [:name {:optional true} [:maybe ::api/nonblank-string]]
                      [:description {:optional true} [:maybe :string]]
                      [:scope {:optional true} [:maybe ::api/scope]]
                      [:base-uri {:optional true} [:maybe :string]]
                      [:version {:optional true} [:maybe :string]] [:license {:optional true} [:maybe :string]]
                      [:creator {:optional true} [:maybe :string]]
                      [:prefixes {:optional true} [:maybe [:map-of :string :string]]]
                      [:ontology-id {:optional true} ::api/ontology-id]]))

   ::api/import-envelope
   [:and
    ::api/import-fields
    [:fn {:error/message "imports use contribution-id instead of request-id"}
     #(not (contains? % :request-id))]]

   ::api/recorded-input
   (mu/merge ::api/import-fields
             [:map [:ontology-id :uuid] [:concepts [:vector ::api/concept-definition]]
              [:relationships {:optional true} [:vector ::api/local-edge]]
              [:tbox {:optional true} ::api/tbox] [:abox {:optional true} [:vector ::api/individual]]
              [:rdf-triples {:optional true} [:vector ::api/rdf-triple]]])

   ::api/contribution-request
   [:and
    (closed
      (mu/merge ::api/import-fields
                [:map [:concepts [:vector ::api/concept-entry]]
                 [:relationships {:optional true} [:vector ::api/local-edge]]
                 [:tbox {:optional true} ::api/tbox] [:abox {:optional true} [:vector ::api/individual]]
                 [:rdf-triples {:optional true} [:vector ::api/rdf-triple]]]))
    [:fn {:error/message "imports use contribution-id instead of request-id"}
     #(not (contains? % :request-id))]]

   ::api/rdf-request
   [:and
    (closed
      (mu/merge ::api/import-fields
                [:map [:content :string]
                 [:relationships {:optional true} [:vector ::api/local-edge]]
                 [:tbox {:optional true} ::api/tbox] [:abox {:optional true} [:vector ::api/individual]]
                 [:rdf-triples {:optional true} [:vector ::api/rdf-triple]]]))
    [:fn {:error/message "imports use contribution-id instead of request-id"}
     #(not (contains? % :request-id))]]

   ::api/search-graph-options
   [:map {:closed true}
    [:properties {:optional true} [:maybe [:vector ::api/nonblank-string]]]
    [:direction {:optional true} [:enum :outgoing :incoming :both]]
    [:weights {:optional true} [:map-of ::api/nonblank-string ::api/nonnegative-weight]]
    [:decay {:optional true} ::api/nonnegative-weight]
    [:max-depth {:optional true} nat-int?]
    [:min-activation {:optional true} ::api/nonnegative-weight]
    [:default-weight {:optional true} ::api/nonnegative-weight]
    [:score-path {:optional true} [:vector {:min 1} [:or :keyword ::api/nonblank-string]]]
    [:default-score {:optional true} [:and number? [:fn {:error/message "must be finite"} #(Double/isFinite (double %))]]]]

   ::api/search-related-requirement
   [:and
    [:map {:closed true}
     [:property {:optional true} ::api/nonblank-string]
     [:properties {:optional true} [:and coll? [:seqable ::api/nonblank-string] [:fn {:error/message "must not be empty"} seq]]]
     [:direction [:enum :outgoing :incoming]]
     [:concepts {:optional true} [:and coll? [:seqable ::api/nonblank-string] [:fn {:error/message "must not be empty"} seq]]]]
    [:fn {:error/message "names its properties with exactly one of :property and :properties"}
     (fn [r] (not= (contains? r :property) (contains? r :properties)))]]

   ::api/search-attribute-requirement
   [:map {:closed true}
    [:path [:vector {:min 1} [:or :keyword ::api/nonblank-string]]]
    [:values [:and coll? [:fn {:error/message "must not be empty"} seq]]]]

   ::api/search-signal [:enum :graph :lexical :embedding :late-interaction]

   ::api/search-request
   [:map {:closed true} [:query-text {:optional true} [:maybe :string]]
    [:lexical-method {:optional true} [:maybe [:enum :overlap :bm25]]]
    [:analyzer {:optional true} [:maybe [:enum :stemming]]]
    [:seed-uris {:optional true} [:maybe [:and coll? [:seqable ::api/nonblank-string]]]]
    [:limit {:optional true} pos-int?] [:max-depth {:optional true} nat-int?]
    [:weights {:optional true} [:map-of ::api/search-signal ::api/nonnegative-weight]]
    [:ontology-id {:optional true} ::api/ontology-id]
    [:signals {:optional true} [:set {:min 1} ::api/search-signal]]
    [:on-signal-failure {:optional true} [:enum :fail :partial]]
    [:index {:optional true} :keyword]
    [:late-interaction-index {:optional true} :keyword]
    [:freshness {:optional true} [:enum :latest :available]]
    [:rerank {:optional true} :keyword]
    [:rerank-depth {:optional true} pos-int?]
    [:classes {:optional true} [:and coll? [:seqable ::api/nonblank-string] [:fn {:error/message "must not be empty"} seq]]]
    [:exclude-classes {:optional true} [:and coll? [:seqable ::api/nonblank-string] [:fn {:error/message "must not be empty"} seq]]]
    [:related {:optional true} [:vector {:min 1} ::api/search-related-requirement]]
    [:attributes {:optional true} [:vector {:min 1} ::api/search-attribute-requirement]]
    [:graph-options {:optional true} ::api/search-graph-options]
    [:min-scores {:optional true} [:map-of ::api/search-signal number?]]
    [:windows {:optional true} [:map-of ::api/search-signal pos-int?]]]})

(defschemas records
  {::api/index-status-result
   [:map [:checkpoint [:maybe :uuid]] [:indexed nat-int?] [:model :string]]

   ::api/index-entry
   [:map [:uri ::api/nonblank-string] [:text :string] [:value [:maybe some?]]]

   ::api/index-entries-options
   [:map {:closed true} [:freshness {:optional true} [:enum :latest :available]]]

   ::api/catch-up-result
   [:map [:checkpoint [:maybe :uuid]] [:applied nat-int?]]

   ::api/concept-result
   (mu/merge ::api/command-result [:map [:concept-id :uuid] [:uri ::api/nonblank-string]])

   ::api/relationship-result
   (mu/merge (mu/merge ::api/command-result ::api/edge) [:map [:relationship-id :uuid]])

   ::api/predicate-result
   (mu/merge ::api/command-result [:map [:predicate ::api/nonblank-string] [:policy ::api/policy]])

   ::api/class-result
   (mu/merge ::api/command-result ::api/class-declaration)

   ::api/ontology-update-result
   (mu/merge ::api/command-result
             [:map [:name ::api/nonblank-string] [:scope {:optional true} ::api/scope]
              [:description {:optional true} :string] [:base-uri {:optional true} :string]
              [:version {:optional true} :string] [:license {:optional true} :string]
              [:creator {:optional true} :string] [:prefixes {:optional true} [:map-of :string :string]]])

   ::api/contribution-result
   (mu/merge ::api/command-result
             [:map [:contribution-id :uuid] [:concept-count nat-int?]
              [:relationship-count nat-int?] [:canonical-map ::api/canonical-map]
              [:conflicts [:vector ::api/import-conflict]]
              [:deleted [:vector ::api/import-deleted]]
              [:redirected [:vector ::api/import-redirected]]])

   ::api/ontology
   [:map [:ontology-id :uuid] [:name ::api/nonblank-string] [:revision ::api/revision]
    [:predicate-policies ::api/policies] [:created-at :string]
    [:scope {:optional true} ::api/scope] [:description {:optional true} :string]
    [:base-uri {:optional true} :string]
    [:version {:optional true} :string] [:license {:optional true} :string]
    [:creator {:optional true} :string] [:prefixes {:optional true} [:map-of :string :string]]
    [:classes {:optional true} [:map-of ::api/nonblank-string ::api/class-declaration]]]

   ::api/concept
   (mu/merge ::api/concept-definition
             [:map [:concept-id :uuid] [:ontology-id :uuid] [:created-at :string]
              [:updated-at {:optional true} :string]
              [:entity-type {:optional true} [:or :string :keyword]]
              [:degree {:optional true} nat-int?]
              [:broader [:set :string]] [:narrower [:set :string]] [:related [:set :string]]
              [:relations [:map-of :string [:set ::api/concept-key]]]])

   ::api/concept-map
   [:map-of ::api/concept-key ::api/concept]

   ::api/relationship
   (mu/merge ::api/edge [:map [:created-at :string] [:relationship-id :uuid]])

   ::api/inferred-relationship
   [:map {:closed true} [:source-ontology-id :uuid] [:source-uri :string]
    [:target-ontology-id :uuid] [:target-uri :string] [:predicate :string] [:inferred? [:= true]]]

   ::api/source-record
   (mu/merge ::api/source [:map [:registered-at :string]])

   ::api/resolution-match
   [:map [:source1-uri :string] [:source2-uri :string]
    [:match-type :string] [:similarity-score number?]]

   ::api/resolution
   [:map [:exact-matches nat-int?] [:semantic-matches nat-int?]
    [:matches {:optional true} [:vector ::api/resolution-match]]]

   ::api/contribution
   [:map [:contribution-id :uuid] [:ontology-id :uuid] [:source ::api/source]
    [:input ::api/recorded-input]
    [:canonical-map ::api/canonical-map] [:resolution ::api/resolution] [:result ::api/contribution-result]
    [:recorded-at :string]]

   ::api/snapshot
   [:map [:ontology-id :uuid] [:revision ::api/revision] [:concepts [:vector ::api/concept]]
    [:relationships [:vector ::api/relationship]] [:tbox ::api/tbox] [:abox [:vector ::api/individual]]
    [:rdf-triples [:vector ::api/rdf-triple]] [:ttl-output :string] [:triple-count nat-int?]
    [:checksum [:re #"[0-9a-f]{64}"]]]

   ::api/turtle-snapshot
   [:map [:ontology-id :uuid] [:revision ::api/revision] [:turtle-output :string] [:triple-count nat-int?]]

   ::api/graph-event-types
   [:set :qualified-keyword]})

(defschemas traversal
  {::api/neighbour
   [:map {:closed true} [:ontology-id :uuid] [:uri :string] [:predicate :string]
    [:direction [:enum :outgoing :incoming]] [:relationship-id :uuid]]

   ::api/activation
   [:map {:closed true} [:ontology-id :uuid] [:uri :string] [:score ::api/nonnegative-weight]
    [:depth nat-int?] [:path [:vector :string]] [:source-seed :string] [:predicate [:maybe :string]]]

   ::api/hierarchy-concept
   [:map {:closed true} [:ontology-id :uuid] [:uri :string] [:depth pos-int?]]

   ::api/path-step
   [:map {:closed true} [:ontology-id :uuid] [:uri :string] [:predicate :string]
    [:direction [:enum :outgoing :incoming]] [:relationship-id :uuid]]

   ::api/path
   [:map {:closed true} [:length pos-int?] [:steps [:vector ::api/path-step]]]

   ::api/subgraph-concept
   [:map {:closed true} [:ontology-id :uuid] [:uri :string] [:depth nat-int?] [:score {:optional true} ::api/nonnegative-weight]]

   ::api/subgraph-result
   [:map {:closed true}
    [:concepts [:vector ::api/subgraph-concept]]
    [:relationships [:vector ::api/relationship]]
    [:truncated? :boolean]]})

(defschemas search
  {::api/search-results
   [:or [:vector (mu/merge ::api/concept [:map [:score ::api/nonnegative-weight] [:rerank-score {:optional true} number?] [:rerank-annotations {:optional true} map?] [:signal-scores {:optional true} [:map-of :keyword number?]]])]
    [:map {:closed true}
     [:results [:vector (mu/merge ::api/concept [:map [:score ::api/nonnegative-weight] [:rerank-score {:optional true} number?] [:rerank-annotations {:optional true} map?] [:signal-scores {:optional true} [:map-of :keyword number?]]])]]
     [:rerank {:optional true} [:map {:closed true} [:status [:enum :ok :failed]] [:message {:optional true} :string]]]
     [:signals [:map-of ::api/search-signal
                [:map {:closed true} [:status [:enum :ok :failed]] [:message {:optional true} :string]]]]]]

   ::api/list-name [:or :keyword :string]
   ::api/document-id [:or :string :keyword :uuid :int]
   ::api/fusion-item [:map [:uri ::api/nonblank-string] [:ontology-id {:optional true} ::api/ontology-id]]
   ::api/fusion-options
   [:map {:closed true}
    [:weights {:optional true} [:map-of ::api/list-name ::api/nonnegative-weight]]
    [:k {:optional true} [:and number? [:fn {:error/message "must be finite and positive"} #(and (Double/isFinite (double %)) (pos? %))]]]]
   ::api/fused-item [:map [:uri ::api/nonblank-string] [:score number?] [:ranks [:map-of ::api/list-name pos-int?]]]
   ::api/bm25-options
   [:map {:closed true} [:k1 {:optional true} ::api/nonnegative-weight]
    [:b {:optional true} [:and ::api/nonnegative-weight [:<= 1]]]]})

(defn- result [success] [:or success ::api/anomaly])
(defn- signature [arguments success] [:=> (into [:cat] arguments) (result success)])

(defschemas functions
  {::api/create-ontology! (signature [::api/context ::api/ontology-request] ::api/command-result)
   ::api/create-concept! (signature [::api/context ::api/ontology-id ::api/concept-request] ::api/concept-result)
   ::api/delete-concept! (signature [::api/context ::api/ontology-id :uuid ::api/delete-request] ::api/concept-result)
   ::api/rename-concept! (signature [::api/context ::api/ontology-id :uuid ::api/rename-request] ::api/concept-result)
   ::api/merge-concepts! (signature [::api/context ::api/ontology-id :uuid ::api/merge-request] ::api/concept-result)
   ::api/update-concept! (signature [::api/context ::api/ontology-id :uuid ::api/update-request] ::api/concept-result)
   ::api/create-relationship! (signature [::api/context ::api/relationship-request] ::api/relationship-result)
   ::api/update-relationship! (signature [::api/context ::api/ontology-id :uuid ::api/update-relationship-request] ::api/relationship-result)
   ::api/retract-relationship! (signature [::api/context ::api/ontology-id :uuid ::api/retract-relationship-request] ::api/relationship-result)
   ::api/register-predicate! (signature [::api/context ::api/ontology-id ::api/predicate-request] ::api/predicate-result)
   ::api/declare-class! (signature [::api/context ::api/ontology-id ::api/class-request] ::api/class-result)
   ::api/update-class! (signature [::api/context ::api/ontology-id ::api/update-class-request] ::api/class-result)
   ::api/update-predicate! (signature [::api/context ::api/ontology-id ::api/update-predicate-request] ::api/predicate-result)
   ::api/update-ontology! (signature [::api/context ::api/ontology-id ::api/update-ontology-request] ::api/ontology-update-result)
   ::api/import-contribution! (signature [::api/context ::api/ontology-id ::api/contribution-request] ::api/contribution-result)
   ::api/import-rdf! (signature [::api/context ::api/ontology-id ::api/rdf-request] ::api/contribution-result)
   ::api/get-ontology (signature [::api/context ::api/ontology-id] [:maybe ::api/ontology])
   ::api/list-ontologies (signature [::api/context] [:vector ::api/ontology])
   ::api/ontology-exists? (signature [::api/context ::api/ontology-id] :boolean)
   ::api/get-revision (signature [::api/context ::api/ontology-id] [:maybe ::api/revision])
   ::api/get-concepts [:function (signature [::api/context] [:vector ::api/concept])
                  (signature [::api/context ::api/filters] [:vector ::api/concept])]
   ::api/count-concepts [:function (signature [::api/context] nat-int?)
                         (signature [::api/context ::api/concept-count-selection] [:or nat-int? [:map-of :string nat-int?]])]
   ::api/count-relationships [:function (signature [::api/context ::api/ontology-id] nat-int?)
                              (signature [::api/context ::api/ontology-id ::api/relationship-count-selection]
                                         [:or nat-int? [:map-of :string nat-int?]])]
   ::api/summarize-graph [:function (signature [::api/context ::api/ontology-id] ::api/graph-summary)
                          (signature [::api/context ::api/ontology-id ::api/summary-request] ::api/graph-summary)]
   ::api/get-concept (signature [::api/context ::api/ontology-id :uuid] [:maybe ::api/concept])
   ::api/get-concept-by-uri (signature [::api/context ::api/ontology-id ::api/nonblank-string] [:maybe ::api/concept])
   ::api/get-concept-map [:function (signature [::api/context] ::api/concept-map)
                     (signature [::api/context ::api/filters] ::api/concept-map)]
   ::api/get-relationships [:function (signature [::api/context ::api/ontology-id] [:vector ::api/relationship])
                       (signature [::api/context ::api/ontology-id ::api/relationship-selection]
                                  [:vector [:or ::api/relationship ::api/inferred-relationship]])]
   ::api/neighbours (signature [::api/context ::api/ontology-id ::api/neighbours-request] [:vector ::api/neighbour])
   ::api/expand (signature [::api/context ::api/ontology-id ::api/expand-request] [:vector ::api/activation])
   ::api/ancestors (signature [::api/context ::api/ontology-id ::api/hierarchy-request] [:vector ::api/hierarchy-concept])
   ::api/descendants (signature [::api/context ::api/ontology-id ::api/hierarchy-request] [:vector ::api/hierarchy-concept])
   ::api/paths (signature [::api/context ::api/ontology-id ::api/paths-request] [:vector ::api/path])
   ::api/subgraph (signature [::api/context ::api/ontology-id ::api/subgraph-request] ::api/subgraph-result)
   ::api/get-contributions (signature [::api/context ::api/ontology-id] [:vector ::api/contribution])
   ::api/get-sources (signature [::api/context ::api/ontology-id] [:vector ::api/source-record])
   ::api/get-canonical-mappings (signature [::api/context ::api/ontology-id] ::api/canonical-map)
   ::api/export-snapshot [:function (signature [::api/context ::api/ontology-id] ::api/snapshot)
                     (signature [::api/context ::api/ontology-id [:maybe ::api/revision]] ::api/snapshot)]
   ::api/export-turtle [:function (signature [::api/context ::api/ontology-id] ::api/turtle-snapshot)
                       (signature [::api/context ::api/ontology-id [:maybe ::api/revision]] ::api/turtle-snapshot)]
   ::api/fuse [:function
               [:=> [:cat [:map-of ::api/list-name [:vector ::api/fusion-item]]] [:vector ::api/fused-item]]
               [:=> [:cat [:map-of ::api/list-name [:vector ::api/fusion-item]] ::api/fusion-options] [:vector ::api/fused-item]]]
   ::api/bm25-scores [:function
                      [:=> [:cat [:vector [:map [:id ::api/document-id] [:text :string]]] :string]
                       [:vector [:map [:id ::api/document-id] [:score number?]]]]
                      [:=> [:cat [:vector [:map [:id ::api/document-id] [:text :string]]] :string ::api/bm25-options]
                       [:vector [:map [:id ::api/document-id] [:score number?]]]]]
   ::api/cosine-similarity [:=> [:cat [:sequential number?] [:sequential number?]] [:maybe :double]]
   ::api/catch-up-index! (signature [::api/context ::api/ontology-id :keyword] ::api/catch-up-result)
   ::api/index-processor [:function
                          [:=> [:cat] fn?]
                          [:=> [:cat [:map {:closed true} [:indexes {:optional true} [:sequential :keyword]]]] fn?]]
   ::api/index-entries [:function
                        (signature [::api/context ::api/ontology-id :keyword] [:vector ::api/index-entry])
                        (signature [::api/context ::api/ontology-id :keyword ::api/index-entries-options] [:vector ::api/index-entry])]
   ::api/index-status (signature [::api/context ::api/ontology-id :keyword] ::api/index-status-result)
   ::api/search (signature [::api/context ::api/ontology-id ::api/search-request] ::api/search-results)})
