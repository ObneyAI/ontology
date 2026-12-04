(ns ai.obney.ontology.interface
  "Public ontology graph API.

  Context
    Every function takes {:event-store store :tenant-id tenant-id}.
    The host owns store lifecycle and authentication.

  Identities
    Ontology IDs accept UUIDs or nonblank strings. UUID strings are parsed;
    other strings normalize deterministically to UUIDs.
    Concept and relationship IDs are UUIDs. URIs are domain identifiers.
    A caller may choose the ID of an ontology (:ontology-id), concept
    (:concept-id) or relationship (:relationship-id) it creates; otherwise the
    library generates one. Relationship IDs are unique within every ontology the relationship connects.

  Command options
    :request-id         Optional UUID for manual mutation retries.
    :expected-revision  Optional integer precondition on the graph revision.
    :contribution-id    Required import retry key, instead of :request-id.

    A chosen :ontology-id or :concept-id is entity identity, never a retry
    key; retries are matched by :request-id alone. Repeating a creation whose
    chosen ID names a live entity created from the same definition (the
    request without :request-id and :expected-revision) returns the original
    result and records nothing. Any other reuse is a conflict, including the
    ID of a deleted or merged-away concept or a retracted relationship.

    A request field its operation does not support is rejected as incorrect
    input naming the field, and nothing is recorded. Keys in the :command
    namespace are reserved and overwritten.

    The same retry key and payload recover the original result. Changed
    payloads conflict. Ontology creation keys are tenant-scoped; other manual
    keys are graph-scoped. Entity UUIDs are independent of retry keys.
    Every commit checks concurrency.

  Errors
    Expected failures return maps with :cognitect.anomalies/category and
    :cognitect.anomalies/message. Categories use that same namespace:

      incorrect  Invalid input.
      forbidden  Missing tenant context.
      not-found  Missing required resources.
      conflict   Stale revisions, changed retry payloads or competing writes.

    Storage anomalies retain their categories. Unexpected exceptions propagate.
    Missing point lookups return nil. Explicit collection scopes must exist.
    Check for an anomaly before consuming any result, including booleans."
  (:refer-clojure :exclude [ancestors descendants])
  (:require [malli.core :as m]
            [ai.obney.ontology.core :as core]
            [ai.obney.ontology.core.api-schemas :as schemas]))

(defn create-ontology!
  "Create a tenant-owned ontology.

  Request
    Required: :name (nonblank string).
    Optional: :ontology-id (UUID or nonblank string, chosen by the caller),
              :scope (keyword/string), :description, :base-uri,
              :version, :license, :creator (nonblank strings),
              :prefixes (prefix name mapped to the namespace IRI it abbreviates) and
              :predicate-policies (predicate strings mapped to policies).
    Commands: :request-id, :expected-revision.

    A prefix name is a well-formed Turtle prefix: a letter, then letters, digits,
    underscores, dots or hyphens, not ending in a dot. A namespace is an absolute IRI.
    The standard prefixes rdf, rdfs, owl, skos, xsd and dcterms may be declared only
    with their own namespaces. A request that breaks a rule is refused as incorrect,
    naming the value. A compact name `p:local` whose prefix the ontology declares is
    written in that namespace by export-snapshot and export-turtle.

    See register-predicate! for policy fields. A new graph starts at revision 1;
    its pre-creation revision is 0.

  Returns
    {:ontology-id UUID :revision integer}, or an anomaly.
    A retry returns the original ontology ID, generated or chosen.
    A chosen :ontology-id in use by a different definition returns conflict."
  {:malli/schema (m/deref ::schemas/create-ontology!)}
  [ctx params]
  (core/create-ontology! ctx params))

(defn create-concept!
  "Create a concept in ontology-id.

  Request
    Required: :uri, :label and :description (nonblank strings).
    Optional:
      :concept-id       UUID chosen by the caller; otherwise generated.
      :scope
      :broader          Vector of parent URIs.
      :indicators       Vector of strings.
      :attributes, :provenance, :entity-type, :alt-labels
      :labels           Map from a language tag to the label in that language.
                        :label stays the label without a language tag.
      :comments         Map from a language tag to a comment in that language.
                        :description stays the definition without a language tag.
      :see-also         Vector of names (IRIs or compact names) of related resources.
      :is-defined-by    One name of the resource that defines the concept.
    A language tag is a well-formed BCP 47 tag, [A-Za-z]{1,8}(-[A-Za-z0-9]{1,8})*;
    label and comment texts are nonblank strings; a name holds no whitespace or
    angle brackets. A request that breaks a rule is refused as incorrect, naming the
    value. Every concept read returns these fields as stored; search does not read them.
    A concept carries no vector: a request that names :embedding or :embedding-model is
    rejected by name. A host's vector index (see catch-up-index!) computes vectors from
    the concept's text.
    Commands: :request-id, :expected-revision.

    Parents must exist in this graph. The hierarchy must be valid.

  Returns
    {:ontology-id UUID :concept-id UUID :uri string :revision integer}
    or an anomaly.

  Errors
    Duplicate URI, or chosen :concept-id in use (live or retired) by a
    different definition: conflict.
    Missing ontology: not-found. Unsupported field: incorrect."
  {:malli/schema (m/deref ::schemas/create-concept!)}
  [ctx ontology-id concept]
  (core/create-concept! ctx ontology-id concept))

(defn update-concept!
  "Update a concept UUID within ontology-id.

  Request
    {:changes {...}}, with at least one mutable field:
      :label, :description
      :broader, :indicators, :attributes
      :scope, :alt-labels, :provenance, :entity-type
      :labels, :comments, :see-also, :is-defined-by (see create-concept!)
    A change that names another field, a vector among them, is rejected by name.

    Optional command fields: :request-id, :expected-revision.
    Positional identities take precedence over request-map identity fields.

  Update behavior
    Supplied values replace their fields; maps are not deep-merged.
    Omitted fields remain unchanged. This command preserves the concept ID, ontology ID and URI.
    :broader [] removes all parents and maintains inverse views.

  Returns
    {:ontology-id UUID :concept-id UUID :uri string :revision integer}
    or an anomaly. A missing ontology or concept returns not-found."
  {:malli/schema (m/deref ::schemas/update-concept!)}
  [ctx ontology-id concept-id request]
  (core/update-concept! ctx ontology-id concept-id request))

(defn delete-concept!
  "Remove a concept and its incident relationships. Returns its former UUID and URI.
  Accepts :request-id and :expected-revision; any other request field is rejected
  by name. Returns a concept result or an anomaly."
  {:malli/schema (m/deref ::schemas/delete-concept!)}
  [ctx ontology-id concept-id request]
  (core/delete-concept! ctx ontology-id concept-id request))

(defn rename-concept!
  "Move a concept to :new-uri, preserving its UUID and redirecting incident relationships.
  Request: :new-uri, plus :request-id and :expected-revision. Any other field is
  rejected by name. Returns a concept result or an anomaly."
  {:malli/schema (m/deref ::schemas/rename-concept!)}
  [ctx ontology-id concept-id request]
  (core/rename-concept! ctx ontology-id concept-id request))

(defn merge-concepts!
  "Merge the source UUID into :target-concept-id in the same ontology. Returns the target.
  Request: :target-concept-id, plus :request-id and :expected-revision. Any other
  field is rejected by name. Returns a concept result or an anomaly."
  {:malli/schema (m/deref ::schemas/merge-concepts!)}
  [ctx ontology-id concept-id request]
  (core/merge-concepts! ctx ontology-id concept-id request))

(defn create-relationship!
  "Create a link between qualified endpoints.

  Edge request
    Required:
      :source-ontology-id, :source-uri
      :target-ontology-id, :target-uri
      :predicate
    Optional: :metadata, and :relationship-id (UUID chosen by the caller;
              otherwise generated; it must be free in both connected ontologies). A chosen identifier follows the concept
              identifier rules: the same identifier and definition replay the
              original result, any other reuse is a conflict, and a retired
              identifier is never reused.
    Commands: :request-id, :expected-revision (source-ontology scoped).

    Both endpoints must exist within the tenant. Predicate policy must permit
    the link, including any cross-ontology access. Self-links are invalid.

  Returns
    Endpoint/predicate fields and optional metadata, plus:
      :relationship-id
      :ontology-id      Source graph.
      :revision         Source graph's new revision.
    Expected failures return an anomaly.

  Errors
    Duplicate link, or chosen :relationship-id in use (live or retired) by a
    different definition: conflict. Missing graph or endpoint: not-found."
  {:malli/schema (m/deref ::schemas/create-relationship!)}
  [ctx edge]
  (core/create-relationship! ctx edge))

(defn update-relationship!
  "Replace the metadata of a relationship, named by its identifier within an ontology it connects.

  Request
    {:metadata map-or-nil}, plus :request-id and :expected-revision. Any other
    request field is rejected by name.
    ontology-id is any ontology the relationship connects, its source or its
    target. An inverse or symmetric
    view carries the identifier of the stored relationship, so it names the same one.

  Returns
    The relationship result: :relationship-id, the endpoints, :predicate, the new
    :metadata, :ontology-id (the ontology addressed) and :revision. Each affected ontology's
    revision advances once. A retry with the same :request-id returns the original result.

  Errors
    Missing ontology or relationship: not-found. Unsupported field: incorrect."
  {:malli/schema (m/deref ::schemas/update-relationship!)}
  [ctx ontology-id relationship-id request]
  (core/update-relationship! ctx ontology-id relationship-id request))

(defn retract-relationship!
  "Remove a relationship, named by its identifier within an ontology it connects (source or
  target), and retire the identifier in every ontology it connected so it is never reused.

  Request
    Command options only: :request-id and :expected-revision. Any other request
    field is rejected by name.

  Retracting a skos:broader or skos:narrower relationship removes that parent from the
  child concept, as updating :broader would.

  Returns
    The relationship result for the removed relationship: :relationship-id, the endpoints,
    :predicate, its :metadata, :ontology-id (the ontology addressed) and :revision. Each affected
    ontology's revision advances once. A retry with the same :request-id returns the
    original result.

  Errors
    Missing ontology or relationship: not-found. Unsupported field: incorrect."
  {:malli/schema (m/deref ::schemas/retract-relationship!)}
  [ctx ontology-id relationship-id request]
  (core/retract-relationship! ctx ontology-id relationship-id request))

(defn register-predicate!
  "Register a predicate policy within ontology-id.

  Request
    {:predicate string :policy map}
    Optional command fields: :request-id, :expected-revision.
    Any other request field is rejected by name.

  Policy fields
    :symmetric?       Boolean.
    :cross-ontology?  Boolean.
    :hierarchical?    Boolean.
    :transitive?      Boolean. A read may ask for the transitive closure of the property
                      (see get-relationships). It shapes reads only and stores nothing.
    :inverse          Predicate string.
    :equivalent-to    Vector of registered predicates this property is equivalent to. Equivalent
                      properties have the same relationships for every read and every rule:
                      a read of either includes the other's relationships (and their
                      refinements), and the domain, range, functional and inverse-functional
                      rules of each bind both. An equivalence holds both ways, whichever
                      property declares it. Registering one that the existing graph breaks
                      is rejected, naming the violations, and records nothing.
    :refines          Vector of registered predicates (the initial :predicate-policies of
                      create-ontology! follow the same rules: a refinement names a policy
                      of the same set or a default predicate, and :domain and :range are
                      rejected there because a new ontology declares no classes) this property refines. A
                      property's rules cover its refinements.
    :domain           Declared class (see declare-class!) every relationship's subject
                      must be an instance of. Rules cover every relationship a read
                      shows for the property, including the reverse view of a symmetric
                      property and of a property declared as another's :inverse.
    :range            Declared class every relationship's object must be an instance of.
    :functional?      Boolean. A subject holds at most one distinct object over the
                      property and every property refining it.
    :inverse-functional?
                      Boolean. An object has at most one distinct subject over the
                      property and every property refining it.

    A property inherits the domain and range of every property it refines, followed
    transitively. Every relationship is checked as each write leaves the graph, for
    every writer, in one batch or across commands. A concept's class is its entity
    type; its declared superclasses make it an instance of those classes too.
    Unsupported policy keys are rejected. This operation cannot replace
    existing policies; update-predicate! changes the refinements, equivalents, transitivity, domain, range,
    functional rules, symmetry, inverse, hierarchy and cross-ontology permission of a registered one, and the rest stay as registered. A policy
    reads back exactly as registered.

  Returns
    {:ontology-id UUID :predicate string :policy map :revision integer}
    or an anomaly.

  Errors
    Duplicate predicate: conflict. Missing ontology: not-found. A refined or equivalent predicate that is
    not registered, an equivalence the graph breaks, or a domain or range that is not a declared class: incorrect."
  {:malli/schema (m/deref ::schemas/register-predicate!)}
  [ctx ontology-id request]
  (core/register-predicate! ctx ontology-id request))

(defn declare-class!
  "Declare a class within ontology-id.

  Request
    {:class string}
    Optional: :super-classes, :disjoint-with, :equivalent-to (vectors of declared class names),
    :exactly-once (a vector of {:property p :direction :outgoing|:incoming}),
    :write-once (a vector of paths: [field] for a mutable concept field other than
    :attributes, or [:attributes k] for one attribute key, k a keyword or string),
    :identity-stable? (boolean), :uri-stable? (boolean, default false).
    Optional command fields: :request-id, :expected-revision.
    Any other request field is rejected by name.

  A concept's class is its entity type: when a concept has none, its scope, and
  when it has no scope either, \"Concept\". A keyword entity type such as :domain is
  compared by its string form, so :domain and \"domain\" are one class. A class's
  superclasses, followed transitively, make its instances instances of those classes
  too. An entity type nobody declared is a class with no rules and no superclasses.
  Superclasses, disjoint classes and equivalent classes must already be declared, so
  hierarchies cannot cycle. Equivalent classes have the same instances for every read and
  every rule: a read of either includes the other's instances and its subclasses', and the
  restrictions, write-once fields, identity-stability and domain and range of each bind both.
  An equivalence holds both ways, whichever class declares it. One that makes a class
  equivalent to a class it is disjoint with, or that existing data breaks, is rejected,
  recording nothing. A class is declared once, at any time, also in one batch with the data and
  properties that need it. No concept may be an instance of two disjoint classes:
  a class whose instances would be is rejected, recording nothing.
  An :exactly-once restriction names a registered property and a direction. Every
  instance of the class, and of its subclasses, then has exactly one distinct object
  (:outgoing) or one distinct subject (:incoming) over the property and every property
  refining it, counting symmetric and inverse views. The restriction is checked on
  every write against the graph the write leaves, for the concepts the write affects:
  those it creates or changes, and both ends of each relationship it creates, moves or
  removes. A write that breaks it is rejected, recording nothing, and one write may
  create an instance together with its relationship. Declaring a restriction that an
  existing instance already breaks, or a class whose superclass carries one, is
  rejected. A write that checked a restriction conflicts with a concurrent change to
  the relationships it counted.
  A :write-once field, once an instance holds a value for it, can never change or be
  removed, whoever writes; an instance without a value may gain one. The class the
  concept had before a change decides which fields bind it, and a rename or a merge
  into the concept keeps its values. An :identity-stable? class's instances cannot be
  renamed, merged into another concept or deleted, and cannot change to a class whose
  instances are not identity-stable; merging another concept into one is allowed.
  A :uri-stable? class's instances (for hosts whose URIs encode identity) are never renamed,
  whoever writes, and cannot change to a class whose instances are not URI-stable; they may
  still be merged into another concept or deleted.
  These rules bind instances of subclasses and instances that existed before the
  declaration. update-class! changes a declaration afterwards.

  Returns
    {:ontology-id UUID :class string :super-classes [...] :disjoint-with [...]
     :equivalent-to [...]
     :exactly-once [{:property string :direction keyword}] :write-once [...]
     :identity-stable? boolean :uri-stable? boolean :revision integer}
    or an anomaly. get-ontology returns the declarations under :classes, keyed by
    class name.

  Errors
    Blank class: incorrect. Class already declared: conflict. Undeclared superclass,
    disjoint class or equivalent class, a class whose instances would belong to two disjoint classes, an
    unregistered restricted property, an unknown direction, a restriction an existing
    instance breaks, or an invalid write-once path: incorrect. Missing ontology:
    not-found. A later write that changes a write-once value, or renames, merges away,
    deletes or reclassifies an identity-stable instance, or renames or reclassifies a URI-stable one: incorrect, recording nothing."
  {:malli/schema (m/deref ::schemas/declare-class!)}
  [ctx ontology-id request]
  (core/declare-class! ctx ontology-id request))

(defn update-class!
  "Change a class declaration of ontology-id after it was declared.

  Request
    {:class string}
    plus any of :super-classes, :disjoint-with, :equivalent-to, :exactly-once, :write-once and
    :identity-stable? and :uri-stable?, with the values declare-class! takes. A key the request names
    replaces that part of the declaration; a key it leaves out stays as it was.
    Optional command fields: :request-id, :expected-revision.
    Any other request field is rejected by name, and so is a request that names nothing
    to change.

  A change of :transitive? needs no check of the data: it only shapes what a read may ask for.

  The change is checked against every rule it implies, over the whole graph the write
  leaves: a class hierarchy that would cycle, a class whose instances would belong to
  two disjoint classes (also through its subclasses or its equivalents), and every instance of a restricted
  class that breaks an exactly-once restriction. Declarations are checked for what they
  name, as declare-class! does. A change the graph breaks is rejected, listing every
  violation, and records nothing. In one batch with the data that needs the change (see
  ai.obney.ontology.grain/prepare) the graph is checked once, as the batch leaves it, so
  a batch may change the class first and fix the data after.
  Changing :identity-stable?, :uri-stable? or :write-once binds later writes only: no data check is
  needed. The change conflicts with every concurrent change to its ontology.

  Returns
    The declaration after the change:
    {:ontology-id UUID :class string :super-classes [...] :disjoint-with [...]
     :equivalent-to [...] :exactly-once [...] :write-once [...] :identity-stable? boolean :uri-stable? boolean :revision integer}
    or an anomaly.

  Errors
    Class not declared, or missing ontology: not-found. An undeclared superclass,
    disjoint class or equivalent class, an unregistered restricted property, an unknown direction, an invalid
    write-once path, or a change the graph breaks: incorrect. In the last case the anomaly
    carries :violations, a vector of maps with :rule (:cycle, :disjoint, :exactly-once,
    :domain, :range, :functional, :inverse-functional, :cross-ontology or :hierarchy-cycle), the :uri or :class concerned,
    the :property where one applies, and a human :message."
  {:malli/schema (m/deref ::schemas/update-class!)}
  [ctx ontology-id request]
  (core/update-class! ctx ontology-id request))

(defn update-predicate!
  "Change the schema rules of a registered predicate of ontology-id.

  Request
    {:predicate string :policy changes}
    Optional command fields: :request-id, :expected-revision.
    Any other request field is rejected by name.

  Changes
    :refines, :equivalent-to, :symmetric?, :inverse, :hierarchical?, :cross-ontology?,
    :transitive?, :domain, :range, :functional? and :inverse-functional? may change, with
    the values register-predicate! takes. A key the changes name replaces that rule; a nil
    value removes the rule; a rule the changes leave out stays as it was. An :inverse must
    name a registered property. Naming no rule at all is rejected as incorrect. A change of
    :symmetric?, :inverse or :hierarchical? changes what reads show of relationships that
    already landed, not stored data.

  The change is checked against every rule it implies, over the whole graph the write
  leaves: a refinement hierarchy that would cycle, and every relationship, as every read
  shows it, that breaks a domain, range, functional or inverse-functional rule of the
  property or of a property it refines or is equivalent to, and every instance that breaks an exactly-once
  restriction over it. A change the graph breaks is rejected, listing every violation,
  and records nothing. In one batch with the data that needs the change (see
  ai.obney.ontology.grain/prepare) the graph is checked once, as the batch leaves it.
  The change conflicts with every concurrent change to its ontology.

  Returns
    {:ontology-id UUID :predicate string :policy map :revision integer}, the policy as it
    reads back after the change, or an anomaly.

  Errors
    Predicate not registered, or missing ontology: not-found. A refined or equivalent predicate that is
    not registered, a domain or range that is not a declared class, an unsupported rule, or
    a change the graph breaks: incorrect. In the last case the anomaly carries :violations
    as update-class! describes."
  {:malli/schema (m/deref ::schemas/update-predicate!)}
  [ctx ontology-id request]
  (core/update-predicate! ctx ontology-id request))

(defn update-ontology!
  "Change the metadata of ontology-id after it was created.

  Request
    Any of :name (nonblank), :description, :scope, :base-uri, :version, :license,
    :creator (nonblank strings) and :prefixes (see create-ontology! for its rules).
    A field the request names replaces the old one, :prefixes as a whole; a field it leaves out, or names as nil, stays as it was.
    Optional command fields: :request-id, :expected-revision.
    Any other request field is rejected by name, and so is a request that names nothing
    to change.

  get-ontology and list-ontologies show the change, and the ontology's revision advances
  by one. The change conflicts with every concurrent change to its ontology, and may share
  a batch with other operations (see ai.obney.ontology.grain/prepare).

  Returns
    {:ontology-id UUID :name string :scope keyword-or-string :description string
     :base-uri string :version string :license string :creator string :prefixes map
     :revision integer}, the metadata after the change (a field the ontology does not
    hold is absent), or an anomaly.

  Errors
    A blank name, or a field of the wrong type: incorrect. Missing ontology: not-found."
  {:malli/schema (m/deref ::schemas/update-ontology!)}
  [ctx ontology-id request]
  (core/update-ontology! ctx ontology-id request))

(defn import-contribution!
  "Atomically import structured knowledge into ontology-id.

  Required request fields
    :contribution-id  UUID; graph-scoped retry key.
    :source           {:source-id UUID :content-hash nonblank-string}
                      May include an opaque :producer map.
    :concepts         Vector of create-concept! definitions.

  Optional request fields
    :relationships, :tbox, :abox, :rdf-triples
    :resolution-policy, :expected-revision
    :on-existing      What happens when an entry's incoming value for a field
                      differs from a stored one. A field's incoming value is the
                      value :replace would store.
                        :replace  (default) replace it.
                        :keep     keep every stored value and fill only fields that
                                  have none (absent, nil or an empty collection). A
                                  concept that gains nothing is left unchanged.
                        :fail     fail the whole import with a conflict anomaly,
                                  recording nothing.
                      Identity and bookkeeping fields (:concept-id, :uri,
                      :source-id, :provenance, :created-at, :updated-at) are not
                      compared. A relationship's :metadata is one field.
    :on-deleted       What happens when an entry names a deleted URI.
                        :recreate (default) create it again with a fresh identity.
                        :skip     skip the entry, together with the parent links and
                                  relationships that name it.
    An unknown value is rejected as incorrect. The options are part of the request:
    a retry with different options is a different payload.

  Redirects
    A URI that was renamed or merged away leads to the surviving concept wherever the
    import names it (entries, parent links, relationship endpoints, schema, individuals
    and triples), unless a live concept holds that URI again. The way follows the
    survivor's own later renames and merges, never a later concept at a URI it passed
    through. A URI whose survivor was later deleted counts as deleted.

  Relationships and merging
    Relationships use :subject/:object or :source-uri/:target-uri, plus
    :predicate, and may carry :relationship-id. Endpoints must belong to this graph.
    An entry that matches an existing relationship, directly or through its
    symmetric or inverse view, is that relationship: it keeps the stored edge
    and its identifier.
    Omitted records are not deleted. Supplied parent lists replace prior parents.
    Existing concept identities are preserved.

  Identifiers and fields
    A concept entry accepts the create-concept! fields and may carry :concept-id,
    honoured when the entry creates a concept. It conflicts when the entry
    resolves to an existing concept with a different ID, or when the ID names
    a different live or retired concept. Nothing is recorded on conflict.
    A relationship entry may carry :relationship-id, honoured when the entry creates a
    relationship. It conflicts when the relationship exists under a different ID, when the ID
    names a different live or retired relationship, or when two entries share an ID.
    Unsupported fields in the request, a concept entry or a relationship
    entry are rejected by name; opaque data belongs in :attributes.

  Resolution
    :resolution-policy {:match-labels? true}
    resolves an entry to an existing concept of the same entity type whose normalized label
    or alternative label equals one of its own.
    :resolution-policy {:match-labels? true :similarity-threshold 0.85 :index :meaning}
    also resolves by meaning: each entry's covered text (the index definition's :fields
    applied to the entry) is embedded with the vector index's embedder and compared by
    cosine similarity with the index's entries for concepts of the same ontology and entity
    type, the index first caught up to the graph's current head. The index is the policy's
    :index (an index id), or the only vector index the context defines. A threshold with no
    vector index, or with several and none named by :index, is incorrect, naming :index.
    The vectors are held in memory for the comparison; nothing stores them. In a prepared
    batch, the index reads the recorded graph: a concept an earlier operation of the same
    unappended batch creates is not yet in it.
    The threshold must be a finite number between 0 and 1.

  Revisions and retries
    Omit :expected-revision to validate against current state.
    An identical retry returns its original result even after later writes.
    Changed payloads conflict. :request-id is rejected; use :contribution-id.

  Returns
    :ontology-id, :revision, :contribution-id
    :concept-count, :relationship-count  Counts in the resulting graph.
    :canonical-map                       Incoming URI -> canonical URI.
    :conflicts   Every field whose incoming value differs from the stored one:
                 {:uri :field :stored :incoming} for a concept (the surviving
                 concept's URI for a redirected entry), and {:relationship-id
                 :subject :predicate :object :field :metadata :stored :incoming}
                 for a relationship, in its stored orientation.
    :deleted     Every deleted URI the import named: {:uri :deleted-by}, where
                 :deleted-by is the deleting event's identifier. A deletion prepared
                 in the same unappended batch has no recorded event: no :deleted-by.
    :redirected  Every redirected URI with its survivor: {:uri :survivor}.
    The three vectors are always present, sorted, and returned again by a retry.
    Expected failures return an anomaly. An :on-existing :fail import with any
    conflict returns a conflict anomaly naming every conflicting URI, carrying
    the same :conflicts, :deleted and :redirected."
  {:malli/schema (m/deref ::schemas/import-contribution!)}
  [ctx ontology-id request]
  (core/import-contribution! ctx ontology-id request))

(defn import-rdf!
  "Import the supported N-Triples subset into ontology-id without a model.

  Request
    Required: :content (string), :contribution-id (UUID), and the same :source
              map as import-contribution!.
    Optional: :expected-revision, :resolution-policy, :on-existing, :on-deleted
              (as import-contribution!).
    :request-id is rejected; use :contribution-id.

  Supported content
    URI subjects and URI or literal objects, including language/datatype
    literals. Blank nodes and malformed statements are rejected.
    Custom object predicates require registered policies.

    Concepts, relationships, schema, instances and raw triples are derived
    from content.

  Exports of this library
    Content that carries the export's format statement (see export-snapshot) is
    read back as the graph it holds: concepts with their identifiers and
    attributes, labels and comments in a language, annotations, relationships
    with their identifiers and metadata, and the declared classes and predicate
    policies. The target keeps the header its caller created; the export's
    declared prefixes are used to read its names back as compact names. Importing an export into a fresh
    ontology with the same header reproduces the graph, and a second export is
    identical. The schema and the data are one command: one append, one guard
    and one revision, so a refused import changes nothing, and :expected-revision
    guards that append. A retry with the same :contribution-id and content
    returns the first result; other content under that id is a conflict.
    A class or policy that exists with other rules takes the export's rules.
    Statements the reader does not understand stay as raw triples.

  Returns
    The same result shape and retry behavior as import-contribution!.

  Errors
    Parser failures return incorrect. Storage anomalies retain their categories.
    Unexpected errors propagate."
  {:malli/schema (m/deref ::schemas/import-rdf!)}
  [ctx ontology-id request]
  (core/import-rdf! ctx ontology-id request))

(def graph-event-types
  "Set of ontology event-type keywords for event-store filtering and replay."
  core/graph-event-types)

(defn get-ontology
  "Return ontology metadata, predicate policies and current :revision.
  The metadata is the name, scope, description and base URI, and the version, license,
  creator and prefixes the ontology holds. Declared classes are under :classes, keyed by class name; the key is absent
  when the ontology declares none.

  Returns nil if the ontology is absent in this tenant.
  Invalid input or context returns an anomaly."
  {:malli/schema (m/deref ::schemas/get-ontology)}
  [ctx ontology-id]
  (core/get-ontology ctx ontology-id))

(defn list-ontologies
  "Return this tenant's ontology metadata, policies and revisions.

  Returns a vector sorted by ontology ID, or [] for an empty tenant.
  Invalid context returns an anomaly."
  {:malli/schema (m/deref ::schemas/list-ontologies)}
  [ctx]
  (core/list-ontologies ctx))

(defn ontology-exists?
  "Return true or false for ontology presence in this tenant.

  Invalid input or context returns an anomaly map, not a boolean.
  Check for an anomaly before using the result."
  {:malli/schema (m/deref ::schemas/ontology-exists?)}
  [ctx ontology-id]
  (core/ontology-exists? ctx ontology-id))

(defn get-revision
  "Return the ontology's current integer revision, starting at 1.

  Returns nil if the ontology is absent in this tenant.
  Invalid input or context returns an anomaly."
  {:malli/schema (m/deref ::schemas/get-revision)}
  [ctx ontology-id]
  (core/get-revision ctx ontology-id))

(defn get-concepts
  "Return concept records sorted by qualified [ontology-id uri], or by creation on request.

  Filters
    :ontology-id   Select one graph.
    :ontology-ids  Select a collection of graphs.
    :scope         Optional keyword/string filter.
    :broader-uri   Optional direct-parent URI filter.
    :class         Optional class name. Returns the instances of the class and of its
                   subclasses, each concept's class and the subclasses taken from the
                   declarations of its own ontology (see declare-class!). A class nobody
                   declared has its own instances only.
    :classes       Optional nonempty collection of nonblank class names: the instances
                   of any of them or of their subclasses, as :class takes each, so the
                   union of the single :class reads. An empty, non-collection or blank
                   value returns incorrect, naming :classes, and so does supplying
                   :class and :classes together.
    :uris          Optional collection of nonblank URI strings, read from the graph named
                   by :ontology-id or from each graph of :ontology-ids (and not without
                   either). Returns exactly the named concepts that exist, each as
                   get-concept-by-uri returns it, in the order below; a URI held by two
                   graphs gives two records, a URI with no concept is absent and an empty
                   collection selects nothing. The read checks each named graph's read
                   model once, however many URIs are named, and never makes one point read
                   per URI. With :scope, :broader-uri, :class or :classes, only the named concepts
                   that also pass them.
    :order         Optional :uri (the default: sorted by [ontology-id uri]), :oldest,
                   :newest or :degree. :degree orders the most connected first, ties by
                   [ontology-id uri], and adds :degree (the number of relationships reads show
                   for the concept, in either direction) to each record.
                   :oldest and :newest order by the position of the event that
                   created each concept, oldest first or newest first; concepts one event
                   created tie, and a tie breaks by [ontology-id uri] in either direction.
                   A renamed or merged concept keeps its position; a concept created again
                   after it was deleted has a new one. Any other value, or one that is
                   not a keyword, returns incorrect.
    :limit         Optional positive integer. Returns at most that many records, taken
                   after every filter and the order. Any other value returns incorrect.
    :after         Optional cursor, from the :next-after metadata of an earlier page of the
                   same read (the same filters and order). Returns the records after that
                   page, from the revision the first page read, so writes between pages
                   neither repeat nor skip records; the pages of a read are the full read,
                   every record once, in its order. A page with more records after it carries
                   its cursor as (:next-after (meta page)). Only a read of one ontology pages;
                   a cursor that is not one this read gave, or that another ontology or kind
                   of read gave, returns incorrect.

    Without filters, read the whole tenant. Use only one ontology selector.
    An empty :ontology-ids collection selects nothing.

  Returns
    A vector of records, or [] when nothing matches. Each record includes:
      :concept-id, :ontology-id, :uri  Identity fields.
      Stored concept fields.
      :broader, :narrower, :related   Derived sets.
      :relations                     Predicate -> set of [ontology-id uri].

  Errors
    Invalid input or context returns an anomaly.
    Any missing selected graph returns not-found instead of partial results."
  {:malli/schema (m/deref ::schemas/get-concepts)}
  ([ctx] (core/get-concepts ctx))
  ([ctx filters] (core/get-concepts ctx filters)))

(defn count-concepts
  "Count the concepts a selection picks, building no concept record.

  The selection takes the filters of get-concepts that choose concepts (:ontology-id,
  :ontology-ids, :scope, :broader-uri, :class, :classes, :exclude-classes and :uris) and means
  by each what get-concepts means, so the count is the size of the read of the same filters.
  A count has no :order, :limit or :after. An unknown key returns incorrect, naming it.
    :group-by   Optional :class. The result is then a map from each class (a concept's own
                class, as :entity-type names it) to the number of picked concepts of it.

  Returns an integer, or a map when grouped ({} when nothing matches).
  Invalid input, invalid context or any missing selected graph returns an anomaly."
  {:malli/schema (m/deref ::schemas/count-concepts)}
  ([ctx] (core/count-concepts ctx))
  ([ctx selection] (core/count-concepts ctx selection)))

(defn get-concept
  "Return one concept by ontology-id and concept UUID.

  The record has the same fields as get-concepts, including relationship views.

  Returns nil when the graph or concept is absent in this tenant.
  Invalid input or context returns an anomaly."
  {:malli/schema (m/deref ::schemas/get-concept)}
  [ctx ontology-id concept-id]
  (core/get-concept ctx ontology-id concept-id))

(defn get-concept-by-uri
  "Return one concept by ontology-id and nonblank URI.

  An ontology ID is required. The record has the same fields as get-concepts,
  including :concept-id and relationship views.

  Returns nil when the graph or concept is absent in this tenant.
  Invalid input or context returns an anomaly."
  {:malli/schema (m/deref ::schemas/get-concept-by-uri)}
  [ctx ontology-id uri]
  (core/get-concept-by-uri ctx ontology-id uri))

(defn get-concept-map
  "Return concepts keyed by [ontology-id uri].

  Qualified keys preserve equal URIs across graphs. Accepts exactly the same
  filters, validation and missing-graph behavior as get-concepts, including :uris
  (read from :ontology-id or :ontology-ids, one check per graph) and :order and :limit,
  which choose the concepts the map holds. Without filters, read the whole tenant.

  Returns {} when nothing matches or :ontology-ids is empty.
  Invalid input, invalid context or any missing selected graph returns an anomaly."
  {:malli/schema (m/deref ::schemas/get-concept-map)}
  ([ctx] (core/get-concept-map ctx))
  ([ctx filters] (core/get-concept-map ctx filters)))

(defn get-relationships
  "Return logical relationships incident to ontology-id.

  Includes inverse/symmetric views and permitted cross-ontology links.
  Each record contains qualified endpoints, a predicate and stored edge metadata.
  :relationship-id is the identifier of the stored relationship; an inverse or
  symmetric view carries the identifier of the relationship it shows:
    :relationship-id
    :source-ontology-id, :source-uri
    :target-ontology-id, :target-uri
    :predicate

  Selection (optional, a closed map; an empty one reads as no selection)
    :property     A predicate name. Returns the relationships a read shows of the property and
                  of every property that refines it, followed transitively, according to the
                  policies of ontology-id. Each record keeps its own property.
    :concept      A concept URI in ontology-id. Returns only the relationships the concept
                  holds, read through the concept's own entries, never by scanning the graph.
    :concepts     A collection of concept URIs in ontology-id (not with :concept). Returns the
                  relationships a read shows for any of them, each once, as the union of the
                  reads of :concept for each, with :direction and :property meaning what they
                  mean for :concept. The records are in the sorted order of the result. An
                  empty collection selects nothing.
    :direction    With :concept or :concepts only: :outgoing (the default, the concept is the subject),
                  :incoming (the concept is the object) or :both.
    :limit        Optional positive integer. Returns at most that many relationships of the sorted
                  result.
    :after        Optional cursor from the :next-after metadata of an earlier page of the same
                  read, as get-concepts takes it: the pages are the full read, every
                  relationship once, from the revision the first page read.
    :transitive?  Boolean, needs :property and a single :concept (not :concepts). true also returns the transitive
                  closure of the property and its refinements from the concept, in the
                  selection's direction, in both directions for :both. The property must be
                  declared :transitive? (see register-predicate!). Each relationship the walk
                  reaches that none states is returned once, marked :inferred? true, with
                  endpoints and :predicate (the selected property) and no :relationship-id;
                  one a relationship or view states is returned as that record only. A cycle
                  ends the walk, and an inferred relationship is never stored.
    Reads that name no property or concept return what they returned before.

  Returns a sorted vector, or [] for an existing graph with no links.
  A missing graph returns not-found. Invalid input or context, an unknown selection key, a
  direction without a concept or concepts, :concept with :concepts, a closure without a property and a concept, or a closure of a
  property that is not transitive returns incorrect."
  {:malli/schema (m/deref ::schemas/get-relationships)}
  ([ctx ontology-id] (core/get-relationships ctx ontology-id))
  ([ctx ontology-id selection] (core/get-relationships ctx ontology-id selection)))

(defn count-relationships
  "Count the relationships a selection of ontology-id picks.

  The selection takes the keys of get-relationships that choose relationships (:property,
  :concept, :concepts, :direction and :transitive?) and means by each what get-relationships
  means, so the count is the size of that read. A count has no :limit or :after. An unknown key
  returns incorrect, naming it.
    :group-by   Optional :property. The result is then a map from each property a read shows
                (an inverse view counts under its inverse property) to the number of
                relationships of it.

  Returns an integer, or a map when grouped. A missing graph returns not-found; invalid input
  or context returns an anomaly."
  {:malli/schema (m/deref ::schemas/count-relationships)}
  ([ctx ontology-id] (core/count-relationships ctx ontology-id))
  ([ctx ontology-id selection] (core/count-relationships ctx ontology-id selection)))

(defn summarize-graph
  "Summarise ontology-id for a reader who has not seen it, from the graph's indexes and relationships,
  building no concept record. An optional request {:top n} sets how many most-connected concepts
  to report (10 by default).

  Returns
    :ontology-id, :revision, :concept-count
    :instance-counts       Class -> the number of its concepts (a concept's own class).
    :relationship-counts   Property -> the number of relationships a read shows of it.
    :attribute-keys        Class -> the sorted attribute keys its concepts carry.
    :most-connected        The top concepts by degree, most connected first, ties by URI, as
                           {:uri :label :class :degree}. A concept's degree is the number of
                           relationships reads show for it, in either direction; get-concepts
                           with :order :degree returns it as :degree on each record.

  A missing graph returns not-found; invalid input or context returns an anomaly."
  {:malli/schema (m/deref ::schemas/summarize-graph)}
  ([ctx ontology-id] (core/summarize-graph ctx ontology-id))
  ([ctx ontology-id request] (core/summarize-graph ctx ontology-id request)))

(defn neighbours
  "Return the concepts one relationship away from a concept, over every property.

  Request (a closed map)
    :concept      Required concept URI in ontology-id.
    :properties   Optional vector of properties. Each includes the properties that refine it,
                  followed transitively. No :properties follows every property.
    :direction    :outgoing (the default), :incoming or :both.
                  :outgoing follows each relationship view whose subject is the concept,
                  including the inverse view of a property declared as another's :inverse and
                  both views of a symmetric property. :incoming follows each view whose object
                  is the concept. :both follows each relationship the concept holds once: by
                  its view whose subject is the concept if it has one, otherwise in reverse
                  as stored, with its stored property and :direction :incoming.

  Returns a sorted vector of
    {:ontology-id UUID :uri string :predicate string :direction :outgoing|:incoming
     :relationship-id UUID}
  naming the other end of each followed relationship, qualified by its graph: a concept in
  another graph, reached through a permitted link, carries that graph's identifier. The read
  stores nothing and changes no revision. A missing graph returns not-found. Invalid input,
  an unknown key, a missing concept or an unknown direction returns incorrect."
  {:malli/schema (m/deref ::schemas/neighbours)}
  [ctx ontology-id request]
  (core/neighbours ctx ontology-id request))

(defn expand
  "Spread activation from seed concepts over every property and rank what it reaches.

  Request (a closed map)
    :seeds           Required nonempty collection of concept URIs in ontology-id.
    :properties      Optional properties to follow, with their refinements (see neighbours).
    :direction       :both (the default), :outgoing or :incoming, as for neighbours.
    :decay           Nonnegative number, default 0.5.
    :max-depth       Nonnegative integer, default 3.
    :min-activation  Nonnegative number, default 0.01. An activation must exceed it.
    :max-results     Positive integer, default 100.
    :weights         Map of property to nonnegative weight, over the defaults skos:broader
                     0.9, skos:narrower 0.85 and skos:related 0.7. Any other property weighs
                     1.0. A followed relationship weighs by the property of its view.
    :default-weight  Optional nonnegative number: the weight of every property that has no
                     weight at all, in place of 1.0. The defaults above stay in force unless
                     :weights names those properties.
    :score-path      Optional nonempty vector of keywords or nonblank strings (either form
                     names the same key): a path into each relationship's :metadata. The
                     number there scales the relationship's contribution to activation, after
                     its property's weight. A relationship with no finite number at the path
                     uses :default-score (finite number, default 1.0, valid only with
                     :score-path). Without :score-path, activation is weighed by property alone.

  Each seed starts at activation 1.0 at depth 0. A concept one step further is given
  activation x weight x decay^depth of the step's origin, and is kept, and expanded again,
  only when that exceeds the minimum and the activation it already has: each concept keeps its
  strongest activation. Expansion stops at :max-depth. With the default weights a hierarchy
  ranks exactly as the earlier concept-field expansion ranked it.

  Returns a vector sorted by score, highest first, then by graph and URI, of
    {:ontology-id UUID :uri string :score number :depth integer :path [uri ...]
     :source-seed uri :predicate string-or-nil}
  :path lists the URIs of the strongest route, :predicate is that of its last step (nil for a
  seed). The read stores nothing. A missing graph returns not-found. Invalid input returns
  incorrect."
  {:malli/schema (m/deref ::schemas/expand)}
  [ctx ontology-id request]
  (core/expand ctx ontology-id request))

(defn ancestors
  "Return the concepts a concept reaches by following hierarchical properties outgoing,
  transitively.

  Request (a closed map)
    :concept      Required concept URI in ontology-id.
    :properties   Optional properties to walk instead, with their refinements. By default the
                  hierarchical properties (see register-predicate!, :hierarchical?), with
                  their refinements.
    :max-depth    Optional nonnegative integer. No bound walks the whole closure.

  Returns a vector of {:ontology-id UUID :uri string :depth integer}, each concept once at its
  smallest depth, sorted by depth then identity. The start is never included, even through a
  cycle. The read stores nothing. A missing graph returns not-found. Invalid input returns
  incorrect."
  {:malli/schema (m/deref ::schemas/ancestors)}
  [ctx ontology-id request]
  (core/ancestors ctx ontology-id request))

(defn descendants
  "Return the concepts that reach a concept by hierarchical properties: the walk of ancestors
  over the same relationships in the other direction (the concept is the object). The request
  and result are those of ancestors."
  {:malli/schema (m/deref ::schemas/descendants)}
  [ctx ontology-id request]
  (core/descendants ctx ontology-id request))

(defn paths
  "Return the simple routes between two concepts over every property, shortest first.

  Request (a closed map)
    :from        Required concept URI in ontology-id.
    :to          Required. A concept URI in ontology-id, or {:ontology-id UUID :uri string}
                 for a concept in another graph reached through a permitted link.
    :properties  Optional properties to follow, with their refinements (see neighbours).
    :direction   :outgoing (the default), :incoming or :both, as for neighbours.
    :max-depth   Positive integer, default 3. The most relationships a path holds.
    :max-paths   Positive integer, default 10. The most paths returned.

  Returns a vector of {:length n :steps [{:ontology-id :uri :predicate :direction
  :relationship-id} ...]}. Each step names the concept it reaches, as neighbours does; the
  last step reaches :to and the start is not a step. A path never visits a concept twice.
  Paths are ordered by length, then by the sequence of each step's [ontology-id uri predicate
  direction relationship-id]; the first :max-paths are returned. Lengths are enumerated in
  increasing order, so the cut keeps the shortest. [] when no path is within the bound. The
  read stores nothing. A missing graph returns not-found. Invalid input, an unknown key, a
  missing concept, :from equal to :to, a non-positive bound or an unknown direction returns
  incorrect."
  {:malli/schema (m/deref ::schemas/paths)}
  [ctx ontology-id request]
  (core/paths ctx ontology-id request))

(defn subgraph
  "Return the concepts near seed concepts and the relationships among them.

  Request (a closed map)
    :seeds         Required nonempty collection of concept URIs in ontology-id.
    :properties    Optional properties to follow, with their refinements (see neighbours).
    :direction     :both (the default), :outgoing or :incoming, as for neighbours.
    :max-depth     Nonnegative integer, default 1.
    :max-concepts  Positive integer, default 100.
    :rank          Optional :activation: rank by spreading activation instead of depth.
    :decay         With :rank :activation only: as for expand (default 0.5).
    :weights       With :rank :activation only: as for expand.
    :default-weight, :score-path, :default-score
                   With :rank :activation only: as for expand.

  With :rank :activation the concepts within :max-depth are scored by spreading activation from
  the seeds exactly as expand scores them (no minimum activation, no result cap), ordered by
  activation (highest first) then identity, and the first :max-concepts are kept. Each concept
  carries :score (its activation) and :depth (that of its strongest route). A :rank other than
  :activation, or :decay, :weights, :default-weight, :score-path or :default-score without it, returns incorrect.

  Otherwise concepts are reached breadth-first from all seeds, each at its smallest depth (seeds are at
  depth 0), and ordered by depth then identity. When more than :max-concepts are within the
  bound, the first :max-concepts in that order are kept and :truncated? is true. Relationships
  are every stored relationship whose two endpoints are kept and which, or a view of which
  (an inverse or symmetric view), has a followed property, each once as stored, with its
  :relationship-id, sorted. Concepts in other graphs, reached through permitted links, carry
  their graph's identifier.

  Returns {:concepts [{:ontology-id :uri :depth}] :relationships [...] :truncated? boolean}.
  The read stores nothing. A missing graph returns not-found. Invalid input, an unknown key,
  empty seeds, a missing seed, a bound out of range or an unknown direction returns
  incorrect."
  {:malli/schema (m/deref ::schemas/subgraph)}
  [ctx ontology-id request]
  (core/subgraph ctx ontology-id request))

(defn get-contributions
  "Return recorded contributions for ontology-id.

  Returns a vector sorted by :recorded-at, then contribution ID.
  Records contain:
    :contribution-id, :ontology-id, :source
    :input, :canonical-map, :resolution
    :result, :recorded-at

  :input retains the graph-qualified contribution before canonicalization.
  For structured imports, this is the submitted envelope. For RDF imports,
  it contains the parsed contribution, not the original RDF text.

  No contributions returns []. A missing graph returns not-found.
  Invalid input or context returns an anomaly."
  {:malli/schema (m/deref ::schemas/get-contributions)}
  [ctx ontology-id]
  (core/get-contributions ctx ontology-id))

(defn get-sources
  "Return source-version records for ontology-id.

  Returns a vector sorted by source ID, then content hash.
  Records contain :source-id, :content-hash, optional :producer and :registered-at.
  Source identity is qualified by graph, source ID and content hash.

  No sources returns []. A missing graph returns not-found.
  Invalid input or context returns an anomaly."
  {:malli/schema (m/deref ::schemas/get-sources)}
  [ctx ontology-id]
  (core/get-sources ctx ontology-id))

(defn get-canonical-mappings
  "Return the graph's accumulated map of source URI to current canonical URI.
  Rename and merge redirect mapped targets. Deletion removes mappings to the deleted concept.

  No mappings returns {}. A missing graph returns not-found.
  Invalid input or context returns an anomaly."
  {:malli/schema (m/deref ::schemas/get-canonical-mappings)}
  [ctx ontology-id]
  (core/get-canonical-mappings ctx ontology-id))

(defn export-snapshot
  "Export the current graph or a specified historical revision.

  Revision
    Omitted/nil means current. Otherwise, supply a positive integer.

  Returns
    :ontology-id, :revision
    :concepts, :relationships
    :tbox, :abox, :rdf-triples
    :ttl-output  The N-Triples text (not Turtle; export-turtle's :turtle-output is Turtle).
    :triple-count
    :checksum  SHA-256 of the :ttl-output text.

    Concept records use :concept-id. Relationships include logical inverse
    and symmetric views, plus incident cross-graph links.

  The export is lossless: one RDF statement per line, full IRIs, sorted.
    The header is on the base IRI: its name, description, scope, version
    (owl:versionInfo), license and creator (dcterms; an absolute IRI is written
    as an IRI, other text as a plain literal) and each declared prefix, as a
    statement under urn:ai.obney.ontology:prefix: named for the prefix, whose
    object is its namespace. A compact name whose prefix the ontology declares
    is written in that prefix's namespace and read back as the same compact name;
    a name that would not read back exactly, such as one in overlapping namespaces
    (the longest matching namespace is used), also carries its exact name. Two
    names of one kind written at the same IRI are rejected by name. Each concept
    writes its label (no language tag), definition (its :description), its
    labels and comments in a language as skos:prefLabel and rdfs:comment with the
    language tag, see-also and is-defined-by as rdfs:seeAlso and rdfs:isDefinedBy,
    alternative labels, scope, entity type, indicators, identifier and every
    attribute, one typed literal per key. A keyword or nil attribute is a
    literal of a library datatype, a nested value one JSON literal when JSON
    represents it exactly and otherwise one EDN literal. Each stored
    relationship is a statement on an IRI derived from its identifier, with
    its metadata, beside the plain edge. Declared classes and predicate
    policies are OWL; the rest of the library's fields are under
    urn:ai.obney.ontology:. A value that cannot be written exactly is
    rejected by name. See docs/usage.md, Export and import.

  Errors
    Missing graph or revision: not-found. Invalid revision value: incorrect.
    Other expected failures return anomalies. Unexpected errors propagate."
  {:malli/schema (m/deref ::schemas/export-snapshot)}
  ([ctx ontology-id] (core/export-snapshot ctx ontology-id))
  ([ctx ontology-id revision] (core/export-snapshot ctx ontology-id revision)))

(defn export-turtle
  "Export the current graph or a specified historical revision as Turtle.

  Revision
    Omitted/nil means current. Otherwise, supply a positive integer.

  Returns
    :ontology-id, :revision
    :turtle-output  The text: the @prefix lines, then the statements.
    :triple-count   The number of statements.

  The statements are exactly those of export-snapshot's :ttl-output, in the same order, one
    per line (three terms and a final dot, no ; or , grouping); rdf:type is written as `a`.
    The @prefix lines come first: the prefixes the ontology declares and every standard prefix
    (rdf, rdfs, owl, skos, xsd, dcterms) the statements use. An IRI is written as p:local when
    it starts with the namespace of a declared prefix (the longest one that fits) and the rest
    is letters, digits, underscores, dots and hyphens that does not end in a dot; otherwise it
    is a full IRI, as are datatype IRIs by the same rule. Literals are written as in the
    N-Triples export. import-rdf! reads N-Triples, not Turtle.

  Errors
    As export-snapshot."
  {:malli/schema (m/deref ::schemas/export-turtle)}
  ([ctx ontology-id] (core/export-turtle ctx ontology-id))
  ([ctx ontology-id revision] (core/export-turtle ctx ontology-id revision)))

(defn search
  "Return ranked concept records within ontology-id, with :score.

  Request options (a closed map; an unknown key is rejected by name)
    :query-text         String; lexical matching uses label/description tokens.
    :lexical-method     :overlap (default) or :bm25. BM25 weights terms using the
                        concepts in this ontology (k1 1.2, b 0.75; see bm25-scores).
    :analyzer           Optional text analyzer for the keyword (:overlap) and :bm25 signals,
                        nil (the default) or :stemming. Without one, a token is a
                        lower-cased run of letters and digits. :stemming reduces every
                        document and query token to its English stem (Snowball, the Porter2
                        algorithm), so nurse, nurses and nursing match one another. Any
                        other name is incorrect, naming it. It does not change the embedding,
                        late-interaction or graph signals.
    :seed-uris          Collection of URIs for graph traversal. Unknown seeds are ignored.
    :limit              Positive integer; default 10.
    :max-depth          Nonnegative integer; default 2.
    :weights            Map of signal name (:lexical, :graph, :embedding or
                        :late-interaction) to a finite nonnegative number. Omitted
                        weights default to 1.0. Any other key is incorrect, naming it.
    :signals            Nonempty set of :graph, :lexical, :embedding and :late-interaction:
                        the only signals the search runs.
    :on-signal-failure  :fail (the default) or :partial.
    :index              The id of the vector index (see catch-up-index!) the embedding
                        signal reads. Optional when the context defines exactly one.
    :late-interaction-index
                        The id of the late-interaction index the :late-interaction signal
                        reads. Optional when the context defines exactly one.
    :freshness          :latest (the default) catches the index up before reading it, so a
                        concept written before the search is found; :available reads the
                        index as it stands. It applies to both kinds of index.
    :rerank             The id of a reranker the context defines (see Reranking). Optional.
    :rerank-depth       Positive integer, default 20: how many of the top fused candidates
                        the reranker sees. Valid only with :rerank.
    :classes            Nonempty collection of nonblank class names. Only concepts that are
                        instances of one of them, or of a sub-class of one (as get-concepts
                        :class means it), are candidates, for every signal, before fusion,
                        reranking and :limit. A seed of another class still seeds the graph
                        signal's walk; it is not itself a result. An empty or invalid value
                        is incorrect, naming :classes. Absent, nothing is filtered.
    :exclude-classes    Nonempty collection of nonblank class names the ontology declares.
                        An instance of one of them, or of a sub-class of one, is not a
                        candidate in any signal. It composes with :classes (include, then
                        exclude), so a request can name a class and leave out one of its
                        sub-classes. An undeclared class, or an empty or invalid value, is
                        incorrect, naming :exclude-classes.
    :related            Nonempty vector of relationship requirements, each a closed map
                        {:property p :direction d :concepts [uri ...]}. :property names a
                        property the ontology declares (or a built-in one); instead of it,
                        :properties names a nonempty collection of them, any of which counts
                        (exactly one of the two is given); :direction is
                        :outgoing (the candidate is the subject) or :incoming (the candidate
                        is the object); :concepts, optional and nonempty, names the concepts
                        at the other end. A candidate stays only when it has a relationship
                        through a named property or one of its sub-properties, in that direction,
                        to one of the concepts when they are named, as get-relationships
                        reports it (an inverse or symmetric property counts in the direction
                        reads report). Every requirement must hold. The candidates'
                        relationships are read in one batch, however many properties a requirement
                        names, so the number of store checks does not grow with the number of
                        candidates or properties. An unknown
                        property, an invalid direction, an empty collection or a malformed
                        requirement is incorrect, naming :related.
    :attributes         Nonempty vector of attribute requirements, each a closed map
                        {:path [k ...] :values [v ...]}. :path is a nonempty vector of keys
                        (keywords or nonblank strings; either form names the same key) into
                        the concept's :attributes; :values is the nonempty collection of
                        values allowed there, compared by =. A candidate stays only when its
                        value at every requirement's path is one of the values; an absent
                        value (including one under a missing step) is nil, so it matches only
                        when nil is among the values. An invalid requirement is incorrect,
                        naming :attributes.
    :graph-options      A closed map of options for the graph signal, with the meaning the
                        same keys have for expand: :properties (vector of properties to
                        follow, with their refinements), :direction (:both, :outgoing or
                        :incoming), :decay (nonnegative), :max-depth (nonnegative integer),
                        :min-activation (nonnegative: an activation must exceed it) and
                        :weights (map of property to nonnegative weight, over expand's
                        defaults), :default-weight, :score-path and :default-score (as for
                        expand: a weight for every property :weights does not name, and a
                        path into relationship metadata whose number scales each
                        relationship's activation). It is nested so that its :weights, a map of property to
                        weight, cannot be taken for the signal :weights above. An omitted
                        option keeps the graph signal's default: every property, :both, decay
                        0.5, the search's :max-depth, no minimum activation. Its :max-depth
                        overrides the search's. With these options the signal ranks exactly
                        as expand with the same options and no result cap does. An unknown
                        key or an invalid value is incorrect, naming :graph-options and the
                        key.
    :min-scores         Map of signal name (:lexical, :graph, :embedding or
                        :late-interaction) to a finite number: a floor. A signal's
                        candidates scoring below its floor are dropped before fusion, using
                        the score that signal ranks by (its :signal-scores entry). A score
                        equal to the floor stays. A signal without an entry has no floor.
                        An unknown signal name, or a value that is not a finite number, is
                        incorrect, naming :min-scores.
    :windows            Map of signal name to a positive integer: a window. Only the
                        signal's top n candidates, by its own rank, enter fusion; a candidate
                        ranked below n gets no contribution from that signal. A signal
                        without an entry has no window. Validation is as for :min-scores,
                        naming :windows.
                        Within a signal the order is: :classes, :exclude-classes, :related
                        and :attributes, then the floor, then the window, then fusion, so
                        ranks are 1..k among the filtered candidates. :graph-options
                        :min-activation keeps its meaning: it prunes during the walk; a
                        graph floor filters the walk's
                        results. A candidate a floor or window drops from a signal carries no
                        :signal-scores entry for it.
    :ontology-id        Accepted and ignored, as for the commands: the positional
                        ontology-id controls.

  Signals
    :lexical needs :query-text. :graph needs nonempty :seed-uris and follows every property
    (both directions, the default property weights, no minimum activation and no result cap)
    to :max-depth, so concepts reached only through custom properties are candidates.
    :embedding needs :query-text and a vector index (see catch-up-index!): the named :index,
    or the only vector index the context defines. The signal embeds the query with the
    index's embedder and ranks the index's entries by cosine similarity, ties by URI. With
    several vector indexes and none named by :index, or with none, the signal cannot be
    served. A failure of the index's embedder is a failure of the signal. The embedder is
    called only with supplied query text, and only when the embedding signal runs. A concept
    carries no vector, so no request names one: :embed-query and :embedding-model are
    rejected by name.
    :late-interaction needs :query-text and a late-interaction index (see catch-up-index!):
    the named :late-interaction-index, or the only one the context defines. The signal encodes
    the query with the index's model and ranks the index's concepts by exact MaxSim: for each
    query row, the best dot product over a passage's rows, a position the model marks skipped
    offering 0.0, summed over the query rows; a concept scores its best passage (0.0 with no
    passage), ties by URI. late-interaction/score offers the same MaxSim alone, over a query's
    rows and a text's passages. Each result this signal ranked also carries
    :best-passage {:index i :text t}: the position of its best passage, the first of equal
    ones, and :text when the model gives its passages their text (a passage may carry :text).
    A result the signal did not rank has no :best-passage; a reranked record keeps it.
    A failure of the model, or rows of another width than the index's,
    is a failure of the signal. Without an index the signal cannot be served.
    With :signals, each named signal must be servable, else the search returns incorrect
    naming the signal; only the named signals run. Without :signals, every servable signal
    runs. One signal ranks by that signal; two or more are fused with fuse, k = 60.

  Ranking
    Combines signal ranks; :score is not a similarity probability.
    URI breaks ties. Returns up to :limit records, or [] with no candidates.

  Reranking
    A host defines rerankers in the context:
      :ontology/rerankers  {reranker-id reranker}
    A reranker implements ai.obney.ontology.reranker/Reranker: (reranker-id r) is a string, and
    (rerank r query candidates) takes the request's :query-text and the top :rerank-depth fused
    records, in fused order, and returns {:status :ok :ranked [{:uri u :score s} ...]} in its
    order, or {:status :failed :message string}. It may throw. No reranker runs unless the
    request names one with :rerank.
    Each result also carries :signal-scores {signal score}: for every signal that ranked it,
    that signal's own score (lexical term score, graph activation, embedding cosine similarity
    with negatives kept, late-interaction MaxSim). A signal that did not rank it is absent. A
    reranked record keeps :signal-scores.
    A ranked entry may carry :annotations, a map; its record gains :rerank-annotations, unchanged.
    The answer may carry :excluded, a collection of URIs; those candidates leave the results (an
    excluded URI that was not a candidate is ignored). Annotations that are not a map, an
    :excluded that is not a collection of strings, or a URI both ranked and excluded is a
    failed rerank.
    The ranked records lead, in the reranker's order, each gaining :rerank-score and keeping
    its fused :score. Candidates it left out, including those beyond the depth, follow in
    fused order; nothing is dropped unless the reranker excludes it, and a ranked URI that was not a candidate is ignored.
    :limit applies after reranking.
    An undefined reranker, a nonpositive depth, or a depth without :rerank returns incorrect.
    A reported failure, a throw, or an answer that is not {:status :ok :ranked [...]} with a
    URI and a number in each entry is a failed rerank: the search returns a fault anomaly whose
    message names the rerank and the reranker id and gives the cause. With
    :on-signal-failure :partial it returns the fused order instead, with
      :rerank {:status :failed :message string}
    alongside :results and :signals. A partial search whose rerank succeeded carries
    :rerank {:status :ok}; one that named no reranker has no :rerank key.

  Failure
    A signal that throws fails the search with a fault anomaly whose message names the signal
    and the cause and whose :signal is the signal. With :on-signal-failure :partial the
    search returns instead
      {:results [concept ...]
       :signals {signal {:status :ok|:failed :message string (when failed)}}}
    with a status for every signal that ran; :results are fused from the signals that
    succeeded. Without :partial a successful search returns the vector of records.

  Errors
    Missing graph: not-found. Invalid input or context returns an anomaly."
  {:malli/schema (m/deref ::schemas/search)}
  [ctx ontology-id request]
  (core/search ctx ontology-id request))

(defn catch-up-index!
  "Bring a derived index up to date with the graph, and return {:checkpoint event-id :applied n}.

  A host defines indexes in the context:
    :ontology/indexes      {index-id {:kind :vector
                                      :fields [:label :description]
                                      :classes [\"Tool\"]            optional
                                      :embedder embedder}
                            index-id {:kind :late-interaction
                                      :fields [:label :description]
                                      :classes [\"Tool\"]            optional
                                      :model model}
                            index-id {:kind :host                        see index-entries
                                      :fields [:label]
                                      :indexer indexer}}
    :ontology/index-store  An ai.obney.ontology.index-store/IndexStore, for example
                           (directory-index-store root).
    :ontology/store-id     A stable identifier of the event store, the same in every process
                           that shares it.
  An embedder implements ai.obney.ontology.embedder/Embedder; a late-interaction model
  implements ai.obney.ontology.late-interaction/LateInteractionModel.

  An index holds, for each concept it covers, the text of its fields joined in order and that
  text's vector. A field is a keyword, one of the concept's fields such as :label, or a path:
  a vector of a concept field followed by keys, each a keyword or a string, into that field's
  value, for example [:attributes :notes :summary]. A value absent at a field gives no text; a
  concept with no text at any field is not covered. An ill-formed field is incorrect. It covers
  the concepts whose class, or a superclass, is named in :classes, or every concept when
  :classes is absent. A late-interaction index holds instead the passages of
  token rows, each with a skip mask, that the model's encode-documents gives the text. An index
  is isolated by store, tenant, ontology, definition and the model id (the embedder's or the
  late-interaction model's), so a change of model builds a new index from the concepts' text.
  Entries are stored in a binary form (Fressian) that returns every float as written; its
  version is part of the index's key, so an index written by an earlier format is never read
  and the new format builds a fresh one.

  The index records the last graph change it absorbed, stored with the entries. Catching up
  applies the changes since that point, including deletions, renames and class changes,
  embeds or encodes only texts it does not already hold (one embed-texts or encode-documents
  call per catch-up), and writes
  a new generation, visible all at once. When the changes touch only some concepts, it
  records the entries that differ and moves the checkpoint even when no entry differs; when
  it rebuilds the whole index, it writes only if an entry or the checkpoint differs. It is idempotent: a
  repeat applies nothing, the checkpoint never moves backwards, and concurrent catch-ups of
  one index, across threads and processes, apply each change once. :applied counts the
  graph changes absorbed. It writes no graph event and changes no revision.

  Errors
    A missing :ontology/store-id or :ontology/index-store, or an undefined or malformed
    index (a vector index without an :embedder, a late-interaction index without a :model, a host index
    without an :indexer):
  incorrect. A missing graph: not-found. An embedder or model that throws propagates, and so
  does a model whose passages are malformed (a mask not aligned with the rows, or rows of
  unequal width)."
  {:malli/schema (m/deref ::schemas/catch-up-index!)}
  [ctx ontology-id index-id]
  (core/catch-up-index! ctx ontology-id index-id))

(defn index-processor
  "Return a Grain todo-processor handler that keeps derived indexes caught up as graph changes
  arrive. It runs the same checkpointed catch-up a search uses (see catch-up-index!), so a
  change delivered twice, or one that another process absorbed first, is applied once.

  Options (optional map)
    :indexes  The index ids to catch up. Default: every index defined in the context's
              :ontology/indexes at delivery time.

  The handler takes Grain's context (:event, :event-store, :tenant-id, merged over the host's
  poller context). For an event that belongs to no ontology it returns {}. For a graph event
  it returns {:result/effect f :result/checkpoint :after}, where f catches up each named
  index of the event's ontology. If a catch-up returns an anomaly, f throws an ex-info
  carrying the anomaly's data, so Grain logs the failure; the index stays where it was and a
  later catch-up absorbs what it missed. It writes no graph event.

  Wiring (the library does not require Grain's todo-processor namespaces)
    (tp/register-processor! :my-app/ontology-indexes (o/index-processor)
                            {:topics o/graph-event-types})
    (tp/start-tenant-poller
      {:event-store event-store
       :tenant-ids #{tenant-id}
       :context {:ontology/store-id    store-id
                 :ontology/index-store (index-store/directory-index-store root)
                 :ontology/indexes     {:vectors {:kind :vector :fields [:label]
                                                  :embedder embedder}}}})

  A search still catches its indexes up by default, so the processor is an optimisation: it
  keeps the index fresh for readers that ask for :freshness :available and spreads the
  embedding cost across changes instead of paying it at search time."
  {:malli/schema (m/deref ::schemas/index-processor)}
  ([] (core/index-processor {}))
  ([options] (core/index-processor options)))

(defn index-status
  "Return {:checkpoint event-id-or-nil :indexed n :model model-id} for an index's current
  snapshot, without catching it up: how far the index has absorbed the graph, how many
  concepts it holds, and the model id (the embedder's, or the late-interaction model's). :checkpoint is nil and :indexed 0 before
  the first catch-up.

  The context and errors are those of catch-up-index!: a missing :ontology/store-id or
  :ontology/index-store, or an undefined index, returns incorrect. Writes nothing."
  {:malli/schema (m/deref ::schemas/index-status)}
  [ctx ontology-id index-id]
  (core/index-status ctx ontology-id index-id))

(defn index-entries
  "Return every entry of a derived index, for any kind: a vector of {:uri :text :value} in URI
  order. :text is the text the index covers for the concept (its fields joined in order) and
  :value what the index made of that text: the embedder's vector for a vector index, the
  passages for a late-interaction index, and for a host index (:kind :host) the value its
  Indexer returned.

  A host index is how a host keeps its own per-concept data current as the graph changes, for
  example a duplicate-detection fingerprint, a feature vector from its own model or a sync
  marker, without rebuilding it from full reads. Define it in :ontology/indexes beside the other
  kinds:
    {index-id {:kind :host
               :fields [:label :description]
               :classes [\"Tool\"]            optional
               :indexer indexer}}
  where indexer implements ai.obney.ontology.indexer/Indexer: indexer-id names it (the id is part
  of the index's key, so a changed id builds a new index, as a changed model id does) and
  index-texts returns one value per text, aligned with them, any data Fressian can store.
  catch-up-index!, index-status, index-processor, generations and the isolation by store, tenant
  and definition all apply to it unchanged; only the concepts a change touches are recomputed, a
  text the index already holds keeps its value, and a deleted concept's entry is removed.

  Options (optional map)
    :freshness  :latest (the default) catches the index up first, so a concept written before
                the read is in it; :available reads the index as it stands, as search does.

  Errors are those of catch-up-index!: a missing :ontology/store-id or :ontology/index-store, or
  an undefined or malformed index, is incorrect; a missing graph is not-found; an indexer that
  throws, or returns other than one value per text, fails the catch-up (:available never calls
  it). An unknown option is rejected by name."
  {:malli/schema (m/deref ::schemas/index-entries)}
  ([ctx ontology-id index-id] (core/index-entries ctx ontology-id index-id {}))
  ([ctx ontology-id index-id options] (core/index-entries ctx ontology-id index-id options)))

(defn fuse
  "Fuse ranked lists by weighted reciprocal rank fusion, as search does.

  ranked-lists  Map of list name to items in rank order. An item is a map with a :uri and
                optionally an :ontology-id; it is identified by [ontology-id uri].
  opts          Optional closed map {:weights {name weight} :k 60}. Weights are finite and
                nonnegative and default to 1.0; k is a finite positive number.

  An item scores the sum, over the lists it appears in, of weight / (k + rank), rank
  counting from 1. Returns a vector of each item (its first occurrence, merged with later
  ones) with :score and :ranks {name rank}, highest score first, then by ontology-id and
  URI. A pure function: it reads and stores nothing. Invalid input returns incorrect."
  {:malli/schema (m/deref ::schemas/fuse)}
  ([ranked-lists] (core/fuse ranked-lists {}))
  ([ranked-lists opts] (core/fuse ranked-lists opts)))

(defn bm25-scores
  "Score documents against a query with BM25, as search does.

  documents  Sequence of {:id any :text string}.
  query      String, tokenised case-insensitively into letter and digit runs.
  opts       Optional closed map {:k1 1.2 :b 0.75}; k1 is nonnegative and b is between 0 and 1.

  Document frequencies and the average document length come from the given documents.
  Returns a vector of {:id :score} for the documents containing at least one query term,
  highest score first, then by id; [] when none does. A pure function: it reads and stores
  nothing. Invalid input returns incorrect."
  {:malli/schema (m/deref ::schemas/bm25-scores)}
  ([documents query] (core/bm25-scores documents query {}))
  ([documents query opts] (core/bm25-scores documents query opts)))

(defn cosine-similarity
  "Cosine similarity of two embedding vectors, a double between -1.0 and 1.0.

  Returns nil when the vectors cannot be compared: either is not a sequence of numbers, they
  differ in length or are empty, a component is not finite, or either has a zero norm. Large
  finite components do not overflow. A pure function."
  {:malli/schema (m/deref ::schemas/cosine-similarity)}
  [a b]
  (core/cosine-similarity a b))
