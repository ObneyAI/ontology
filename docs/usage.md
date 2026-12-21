# Using Ontology

## Create and search a graph

Add the [dependency](../README.md#getting-started), then start a REPL with `clojure`. This example uses an in-memory Grain event store. In an application, take the tenant ID from the authenticated request.

```clojure
(require '[ai.obney.grain.event-store-v3.interface :as es]
         '[ai.obney.ontology.interface :as ontology]
         '[clojure.string :as str])

(def store (es/start {:conn {:type :in-memory}}))
(def ctx {:event-store store :tenant-id (random-uuid)})
(def graph-id (:ontology-id (ontology/create-ontology! ctx {:name "Biology"})))

(ontology/create-concept! ctx graph-id
  {:uri "urn:biology:organism" :label "Organism" :description "An individual living system."})

(def plant
  (ontology/create-concept! ctx graph-id
    {:uri "urn:biology:plant" :label "Plant" :description "A photosynthetic organism."
     :broader ["urn:biology:organism"]}))

(mapv :label (ontology/search ctx graph-id {:query-text "photosynthetic"}))
;; => ["Plant"]
```

Create parents before referring to them by URI. Use `get-concept-by-uri` for an exact lookup. `get-concepts` and `get-concept-map` with `:uris` and `:ontology-id` or `:ontology-ids` read the named concepts of those ontologies, each as `get-concept-by-uri` returns it, checking each ontology's read model once however many URIs are named; a URI held by two ontologies gives two records, a URI with no concept is absent, and `:scope`, `:broader-uri`, `:class` and `:classes` (a nonempty collection of class names: the instances of any of them or of their sub-classes; not with `:class`) narrow the named concepts further. `:order` (`:uri`, the default, or `:oldest` or `:newest` by the position of the event that created each concept, ties by `[ontology-id uri]`) and a positive integer `:limit`, applied after every filter, choose which concepts a read returns. `get-relationships` takes `:concepts`, a collection of concept URIs, for the relationships a read shows for any of them, each once, in one read; `:direction` and `:property` mean what they mean for `:concept`, and `:transitive?` still needs a single `:concept`. Traversal reads the graph by `neighbours`, `expand`, `ancestors` and `descendants`; `paths` lists the simple routes between two concepts, shortest first, within a maximum length and count; `subgraph` returns the concepts within a depth of seed concepts, nearest first within a maximum count (saying when that count cut it), with the stored relationships among them; with `:rank :activation` (and optional `:decay` and `:weights`) it keeps the most strongly activated concepts as `expand` scores them, each with its `:score`. Search can combine text, graph traversal, and embeddings. A concept holds no vector: a host defines a vector index with an embedder, and the index computes vectors from the concepts' text. An import's `:similarity-threshold` compares meaning through that index. The public API documents the options and Malli schemas for search, imports, entity resolution, and snapshots. [API reference](../src/ai/obney/ontology/interface.clj)

## Writes, errors, and retries

A new graph starts at revision 1. Successful writes return the committed revision and identifiers. Expected failures return a map with `:cognitect.anomalies/category` and `:cognitect.anomalies/message`. Check for an anomaly before using a result, including the result of `ontology-exists?`. A missing concept lookup returns `nil`.

To update the plant only if the graph is still at the revision you read, capture the revision and keep the request for retries.

```clojure
(def update-request
  {:changes {:description "A member of the kingdom Plantae."}
   :expected-revision (ontology/get-revision ctx graph-id)
   :request-id (random-uuid)})

(ontology/update-concept! ctx graph-id (:concept-id plant) update-request)
```

Repeating a committed request with the same key and payload returns its original result. A changed payload or stale revision returns a conflict. Every commit checks for concurrent writes, even when the caller omits `:expected-revision`.

Manual writes accept an optional UUID `:request-id`. Creation keys are tenant-scoped. Other keys are graph-scoped. Imports require a UUID `:contribution-id` as their retry key and reject `:request-id`. A new contribution ID can record a different interpretation of the same source bytes.

A caller may choose the identifier of an ontology (`:ontology-id`, a UUID or nonblank string, unique in the tenant) or a concept (`:concept-id`, a UUID, unique in its ontology), including a concept an import creates. Without one the library generates it. A chosen identifier is entity identity, never a retry key: retries match on `:request-id` alone. Repeating a creation whose identifier names a live entity created from the same definition (the request without `:request-id` and `:expected-revision`) returns the original result and records nothing. Any other reuse conflicts, including the identifier of a deleted or merged-away concept. An import entry that resolves to an existing concept under a different identifier also conflicts.

A request field its operation does not support returns an `incorrect` anomaly naming the field and records nothing. This covers import concept and relationship entries and `import-rdf!`. Opaque caller data belongs in `:attributes`. Fields in the `:command` namespace are reserved; the library replaces them.

## Relationship identifiers, metadata and retraction

Every relationship has a UUID `:relationship-id`, unique within every ontology it connects, so either connected ontology can address it, and carried by every record from `get-relationships`. This includes relationships an import creates and the hierarchy relationships that mirror a concept's `:broader` parents. Inverse and symmetric views carry the identifier of the stored relationship they show. A caller may choose the identifier of a relationship it creates, with `create-relationship!` or an import relationship entry. The rules match concept identifiers: the same identifier and definition replay the original result, any other reuse conflicts, and a retired identifier is never reused. An import entry for an existing relationship under a different identifier conflicts, as does an entry whose identifier is taken, retired or repeated within the import. An import entry that matches an existing relationship, directly or through its symmetric or inverse view, is that relationship: it keeps the stored edge and its identifier. A chosen identifier must be free in both ontologies a cross-ontology relationship connects. A relationship recorded before identifiers existed receives a stable identifier derived from what recorded it.

```clojure
(ontology/update-relationship! ctx graph-id relationship-id {:metadata {:weight 2}})
(ontology/retract-relationship! ctx graph-id relationship-id {})
```

The ontology ID is any ontology the relationship connects, its source or its target. Updating replaces the metadata. Retracting removes the relationship and retires its identifier in every ontology it connected; retracting a `skos:broader` or `skos:narrower` relationship removes that parent from the child concept. Both return the relationship result, advance each affected ontology once, and replay their original result on a retry with the same `:request-id`. A missing relationship returns not-found. Delete retires the identifiers of the relationships it removes. Rename keeps every relationship identifier. Merge keeps the identifiers of redirected relationships and retires those it drops as self-links or collisions.

## Delete, merge, and rename concepts

Each operation takes the ontology ID, a concept UUID and a request map. These examples show independent calls.

```clojure
(ontology/rename-concept! ctx graph-id concept-id {:new-uri "urn:biology:plantae"})
(ontology/merge-concepts! ctx graph-id duplicate-id {:target-concept-id plant-id})
(ontology/delete-concept! ctx graph-id concept-id {})
```

A rename accepts an unused URI reference and keeps the UUID, label and relationships. A concept appearing in an RDF triple requires an absolute destination URI. A merge keeps the target UUID, URI and descriptive fields. The target receives the source label and alternate labels, with duplicates and the target's primary label omitted. Redirected links retain their IDs and metadata. An existing target link wins a collision, including one visible through an inverse or symmetric predicate. A merge drops newly formed self-links and rejects a hierarchy cycle.

Delete removes the concept and its incident links. Each ontology whose relationships change advances one revision in the same commit. Current lookups of a retired UUID or URI return `nil`. A later creation or import can reuse the URI with a fresh UUID. Earlier snapshots and original contribution records remain available.

RDF subject and object URIs follow the edit. A rename or merge also updates schema domain, range, datatype and individual type references that rely on the concept. Deleting the only definition of a referenced type returns a conflict. Separately declared TBox classes and built-in types retain their own meanings. Existing import mappings follow the surviving concept and are removed when it is deleted.

All three operations accept `:request-id` and `:expected-revision` with the retry behavior described above.

## Classes, properties and equivalence

`declare-class!` and `register-predicate!` give an ontology a schema. A class's instances are the concepts whose entity type it is, and those of its subclasses. A property's relationships are its own and those of the properties that refine it. Reads and rules both apply these implications.

A class may be declared equivalent to other declared classes with `:equivalent-to`, and a property to other registered properties. Equivalent classes have the same instances, and equivalent properties the same relationships, for every read and every rule: a read of either includes the other's, with its subclasses or refinements, and the restrictions, write-once fields, domain, range, functional and inverse-functional rules of each bind both. An equivalence holds both ways, whichever side declares it. Declaring one that makes a class equivalent to a class it is disjoint with, or that the existing graph breaks, is rejected and records nothing.

A class may declare its instances URI-stable with `:uri-stable? true`, for hosts whose URIs encode identity. A URI-stable instance is never renamed, whoever writes, and its class cannot change to one whose instances are not URI-stable; it may still be merged into another concept or deleted. (`:identity-stable? true` also forbids merge and delete.) The rule binds instances of subclasses and instances that existed before the declaration. `update-class!` sets or clears the flag.

A registered property's characteristics may change with `update-predicate!`: `:symmetric?`, `:inverse` (a registered property), `:hierarchical?` and `:cross-ontology?`, with its refinements, equivalents, domain, range and functional rules. Like every schema change, it is checked against the whole graph it leaves: making a functional property symmetric when the reverse views would give a concept two values, closing a hierarchy cycle, or turning off `:cross-ontology?` while a cross-graph relationship of the property exists is rejected with every violation, and records nothing. Reads show the new views and hierarchy for relationships that landed before the change; stored data does not change.

`owl:sameAs` is symmetric and transitive by default, so a read may ask for its closure with `:transitive? true`. Same-as links never merge, rename or change the concepts they link.

## Ontology metadata

`update-ontology!` changes an ontology's header after it is created: `:name`, `:description`, `:scope`, `:base-uri`, `:version`, `:license`, `:creator` and `:prefixes`. A field left out keeps its value. `:prefixes` replaces the whole map. In a prepared batch the same change is the `:update-ontology` operation, so a header change can commit with the data that needs it.

```clojure
(ontology/update-ontology! ctx graph-id {:version "2.2" :license "https://creativecommons.org/licenses/by/4.0/"
                                         :prefixes {"shop" "http://example.org/shop#"}})
```

## Close the store

The application owns the store. Close it when finished with the example.

```clojure
(es/stop store)
```

## Persistent read cache

For a persistent event store, an optional Grain KV cache lets projections resume from their saved event positions across restarts. To use LMDB, start the JVM with the module access it requires.

```sh
clojure -J--add-opens=java.base/java.nio=ALL-UNNAMED \
        -J--add-exports=java.base/sun.nio.ch=ALL-UNNAMED
```

```clojure
(require '[ai.obney.grain.kv-store.interface :as kv]
         '[ai.obney.grain.kv-store-lmdb.interface :as lmdb])

(def cache
  (kv/start (lmdb/->KV-Store-LMDB {:storage-dir "target/ontology-cache"
                                    :db-name "read-models"
                                    :map-size (* 64 1024 1024)})))
```

Pass the started cache as `:cache` and a stable `:ontology/store-id` alongside the event store and tenant ID. Keep the store ID across restarts of the same event store and change it when replacing that store. Omitting the ID isolates the cache to the current event store instance. Stop the cache with `(kv/stop cache)` at shutdown.

### Upgrading Grain

Use the same Grain revision as the library’s `deps.edn` for both the core and the event store. Hosts that omit `:cache` can still use the in-process read cache. A custom Grain KV store must implement `read-snapshot` so a read sees a consistent set of values.

Grain now uses different keys for scoped projections. Existing events stay in place. Each projection rebuilds from its matching events on first access, which can take longer. Allow room for both sets of keys if you reuse an existing cache directory. Keep the same started store and cache objects across calls to reuse in-process progress.

A successful retry returns its original result without appending a transaction marker. Code calling Grain’s command processor directly can receive a result without the optional `:command-result/events` key on replay. Prepared host batches still carry their event vectors and guards.

## Commit graph and application events together

Use `ai.obney.ontology.grain/prepare-vocabulary` when a host command must commit a graph change and its own events atomically. Supply an `:ontology` definition with a stable `:request-id`, a vector of `:concepts`, and a vector of `:relationships` with endpoints identified by URI.

On success, append `:command-result/events` and the host events in one Grain append using the returned `:command-result/cas` as the append’s `:cas`. After a conflict, prepare again against the current state. The ontology ID is in `:command-result/data`. [Grain integration](../src/ai/obney/ontology/grain.clj) · [Tested example](../test/ai/obney/ontology/grain_test.clj)

## Prepared batches and merged guards

`grain/prepare` validates several operations as one change and records nothing. It takes a vector of `[operation args]` pairs and returns a Grain command result: the events, the results in operation order, and one guard. Append the events and honour the guard in the same append.

```clojure
(require '[ai.obney.ontology.grain :as grain])

(def first-batch
  (grain/prepare ctx [[:create-concept {:ontology-id graph-id :uri "urn:biology:fungus" :label "Fungus"
                                        :description "A spore-bearing organism."}]]))

(def second-batch
  (grain/prepare ctx [[:create-concept {:ontology-id graph-id :uri "urn:biology:mould" :label "Mould"
                                        :description "A fungus that grows as a mat."}]
                      [:create-relationship {:source-ontology-id graph-id :source-uri "urn:biology:mould"
                                             :target-ontology-id graph-id :target-uri "urn:biology:fungus"
                                             :predicate "skos:broader"}]]
                 first-batch))
```

Pass an earlier prepared result as the third argument to chain. The new operations see the earlier events, and the result carries the events and results of both under one guard. Any invalid operation rejects the whole batch.

`grain/merge-guards` combines guards, such as a prepared guard and one of your own, into the single check an append allows. The merged guard rejects exactly when at least one input would.

```clojure
(grain/merge-guards (:command-result/cas second-batch) host-guard)
```

The guard conflicts only with concurrent changes that overlap what the batch read or changed. Predicate registration, schema changes, ontology metadata updates, imports that resolve by label or by meaning or carry schema records or raw statements, and any write pinned to an expected revision conflict with every concurrent change to their ontologies. Every footprint also conflicts with a concurrent predicate registration, schema change or ontology metadata update. [Operations and guards](../src/ai/obney/ontology/grain.clj)

## Import options and the conflict report

`import-contribution!` takes two options that decide what an import does with what the graph already holds.

- `:on-existing` is `:replace` (the default), `:keep` or `:fail`. It applies when an entry's value for a field differs from the stored one. `:keep` fills only the fields that have no value. `:fail` rejects the whole import and records nothing.
- `:on-deleted` is `:recreate` (the default) or `:skip`. It applies when an entry names a deleted URI. `:skip` drops the entry with the links that name it.

```clojure
(def report
  (ontology/import-contribution! ctx graph-id
    {:contribution-id (random-uuid)
     :source {:source-id (random-uuid) :content-hash "sha256:demo"}
     :on-existing :keep
     :on-deleted :skip
     :concepts [{:uri "urn:biology:plant" :label "Plant (revised)" :description "A new description."}]}))

(:conflicts report)   ;; every field whose incoming value differs from the stored one
(:deleted report)     ;; every deleted URI the import named
(:redirected report)  ;; every renamed or merged URI, with its survivor
```

The three vectors are always present and are returned again by a retry. Options are part of the request, so a retry with different options is a different payload.

## Export and import

`export-snapshot` writes everything the graph holds as N-Triples: one statement per line, full IRIs, sorted. Importing the text into a fresh ontology with the same header reproduces the graph, and a second export is identical. The import does not change the target's header.

```clojure
(def text (:ttl-output (ontology/export-snapshot ctx graph-id)))
(ontology/import-rdf! fresh-ctx fresh-graph-id
  {:content text :contribution-id (random-uuid)
   :source {:source-id (random-uuid) :content-hash "sha256:export"}})
```

What is written:

- **Header.** The ontology's name, description and scope on its base IRI, with the export's format statement. The version is `owl:versionInfo`. The license and creator are `dcterms:license` and `dcterms:creator`: an absolute IRI is written as an IRI and other text as a plain literal, and either reads back as the same string. Each declared prefix is a statement on the base IRI whose predicate is `urn:ai.obney.ontology:prefix:` followed by the prefix name and whose object is the namespace. No identifier, revision or timestamp is written.
- **Concepts.** `skos:prefLabel` and `skos:altLabel` as plain literals without a language tag, `skos:definition` from the description, and the scope, entity type, indicators and concept identifier under `urn:ai.obney.ontology:`. The labels and comments given in a language (`:labels`, `:comments`) are `skos:prefLabel` and `rdfs:comment` literals with that language tag. `:see-also` is `rdfs:seeAlso` and `:is-defined-by` is `rdfs:isDefinedBy`, each naming an IRI. Names that would not read back exactly from their IRI also carry `urn:ai.obney.ontology:name`. A list whose order differs from its sorted order, such as the see-also names, carries an order literal.
- **Names and prefixes.** A compact name `p:local` whose prefix the ontology declares (`:prefixes`, a map from prefix name to namespace IRI) is written in that namespace, not as the IRI `<p:local>`. Reading compacts an IRI in a declared namespace back to the same name, the longest namespace winning when they overlap. When compaction would not give the stored name, the exact name is written with the statement. Names stay stored compact. `rdf`, `rdfs`, `owl`, `skos`, `xsd` and `dcterms` are standard prefixes and may be declared only with their own namespaces. Two names of one kind that are written at one IRI are rejected by name.
- **Attributes.** One statement per key, on a predicate under the base IRI. A keyword is its percent-encoded name, a namespaced keyword is the encoded namespace, a slash and the encoded name, and a string is a tilde and its encoded text. A string, integer, double or boolean is an XSD-typed literal. A keyword is a literal of `urn:ai.obney.ontology:keyword`, and a nil one of `urn:ai.obney.ontology:nil`, so the key survives. A map with string keys, or a list, holding only JSON values is one `rdf:JSON` literal. Any other value is one literal of `urn:ai.obney.ontology:edn`, printed in a canonical order. A value neither form reads back to an equal value is rejected by name.
- **Relationships.** The plain edge, and an `rdf:Statement` on `urn:ai.obney.ontology:relationship:<identifier>` with its subject, predicate, object and, when present, its metadata as one value literal (JSON when exact, else EDN). Links to other ontologies are the plain edge only.
- **Classes and policies.** A declared class is `owl:Class` with `rdfs:subClassOf`, `owl:disjointWith` and `owl:equivalentClass`. A predicate policy is typed `urn:ai.obney.ontology:Predicate`, with `owl:SymmetricProperty`, `owl:TransitiveProperty`, `owl:FunctionalProperty`, `owl:InverseFunctionalProperty`, `owl:inverseOf`, `rdfs:subPropertyOf`, `owl:equivalentProperty`, `rdfs:domain` and `rdfs:range`. Exactly-once restrictions, write-once fields, identity-stable, URI-stable, hierarchical and cross-ontology rules are statements under `urn:ai.obney.ontology:`. A rule set to false is written as a library boolean so that it returns as false.

`export-turtle` writes the same statements as Turtle: the `@prefix` lines for the ontology's prefixes and every standard prefix the statements use, then one statement per line in the N-Triples order, with no `;` or `,` grouping. A name in a declared namespace is written as `p:local` when Turtle can abbreviate its local part, and as a full IRI when it cannot. `rdf:type` is written as `a`. Literals are written as in the N-Triples export. `import-rdf!` reads N-Triples, not Turtle.

`import-rdf!` recognises an export by its format statement and reads it back: the schema first (classes declared, predicates registered, then the rules that name other classes and predicates), then the concepts and relationships, in that one append. The schema and the data are one command: one append, one guard and one revision, so a refused import changes nothing, and `:expected-revision` guards that append. Statements the reader does not understand stay as raw triples. Any other RDF imports as before.

## Search signals

`search` runs the signals you name in `:signals`: `:lexical`, `:graph`, `:embedding` and `:late-interaction`. One signal ranks by itself. Several are fused. Each result carries `:signal-scores`, the score each signal gave it.

`:classes` limits a search to the instances of the named classes and their sub-classes. Every signal honours it before fusion and before `:limit`, so a limit of 5 returns up to five matching concepts, never fewer because others were filtered out afterwards. `:graph-options` gives the graph signal the options `expand` takes (`:properties`, `:direction`, `:decay`, `:max-depth`, `:min-activation` and `:weights`, a map of property to weight). It is a nested map so that its `:weights` is not taken for the signal `:weights`. With it the graph signal ranks exactly as `expand` with the same options; without it the signal follows every property both ways with decay 0.5 to the search's `:max-depth`. An empty or invalid `:classes`, or a bad `:graph-options`, is rejected naming the option.

```clojure
(ontology/search ctx graph-id {:query-text "timber" :seed-uris ["urn:oak"]
                               :classes ["Tool"]
                               :graph-options {:properties ["urn:near"] :direction :outgoing :decay 0.8}})
```

`:min-scores` gives a signal a floor and `:windows` gives it a window, each a map of signal name (`:lexical`, `:graph`, `:embedding` or `:late-interaction`) to a number. A floor drops the signal's candidates that score below it, by the score the signal ranks by (its `:signal-scores` entry); a score equal to the floor stays. A window keeps only the signal's top n candidates by its own rank. Both act before fusion, so a dropped candidate gets no contribution from that signal. A signal without an entry has no floor or window. Within a signal the order is the class filter, then the floor, then the window, then fusion. The graph signal's `:min-activation` still prunes during the walk; a graph floor filters the walk's results. A floor must be a finite number and a window a positive integer; an unknown signal name or a bad value is rejected naming the option.

```clojure
(ontology/search ctx graph-id {:query-text "timber" :seed-uris ["urn:oak"]
                               :signals #{:graph :late-interaction}
                               :min-scores {:late-interaction 0.0}
                               :windows {:graph 20 :late-interaction 20}})
```

By default a signal that fails fails the search. With `:on-signal-failure :partial` the search returns a map instead: the `:results` fused from the signals that worked, and the `:signals` status of each.

```clojure
(ontology/search ctx graph-id {:query-text "photosynthetic" :signals #{:lexical :graph}
                               :seed-uris ["urn:biology:organism"]
                               :on-signal-failure :partial})
;; => {:results [...] :signals {:lexical {:status :ok} :graph {:status :ok}}}
```

A reranker reorders the top fused candidates. Define it in the context under `:ontology/rerankers`, implement `ai.obney.ontology.reranker/Reranker`, and name it with `:rerank`. `:rerank-depth` sets how many candidates it sees. Ranked records lead and gain `:rerank-score`. A ranked entry may carry an `:annotations` map, returned on its result as `:rerank-annotations`, and the answer may carry `:excluded` URIs, which leave the results; a malformed answer is a failed rerank. A failed rerank returns a fault anomaly, or with `:partial` the fused order and a `:rerank` status. [Search options](../src/ai/obney/ontology/interface.clj)

Search's ranking pieces are public pure functions, so a host can blend its own ranking the way search does: `fuse` (weighted reciprocal rank fusion over named ranked lists), `bm25-scores` (BM25 over the documents you pass) and `cosine-similarity` (nil when two vectors cannot be compared). See the Recipes.

## Indexes

An index holds the text of chosen concept fields and what a provider makes of that text. A vector index uses an `Embedder` and holds vectors. A late-interaction index uses a model and holds token rows. A host index (`:kind :host`) uses an `Indexer` and holds any value you compute, such as a duplicate-detection fingerprint, a feature vector from your own model or a sync marker. Define indexes in the context, with a store for them and a stable store ID.

```clojure
(require '[ai.obney.ontology.embedder :as embedder]
         '[ai.obney.ontology.index-store :as index-store])

(def toy-embedder
  (reify embedder/Embedder
    (model-id [_] "toy-v1")
    (embed-texts [_ texts]
      (mapv (fn [t] [(double (count t)) (double (count (str/split t #"\s+")))]) texts))))

(def index-ctx
  (assoc ctx
         :ontology/store-id "demo-store"
         :ontology/index-store (index-store/directory-index-store "target/ontology-indexes")
         :ontology/indexes {:meaning {:kind :vector :fields [:label :description] :embedder toy-embedder}}))

(ontology/catch-up-index! index-ctx graph-id :meaning)
;; => {:checkpoint #uuid "..." :applied 4}

(ontology/index-status index-ctx graph-id :meaning)
;; => {:checkpoint #uuid "..." :indexed 2 :model "toy-v1"}

(ontology/search index-ctx graph-id {:query-text "photosynthetic organism" :signals #{:embedding}})
```

`catch-up-index!` applies the graph changes since the index's checkpoint and embeds only the texts it does not hold. It is idempotent, and the checkpoint never moves backwards. `index-status` reads the checkpoint and the entry count without catching up. A search catches its indexes up first unless you pass `:freshness :available`.

`index-processor` returns a Grain todo-processor handler that keeps indexes caught up as the graph changes. Register it with the topics in `graph-event-types`.

```clojure
(def handler (ontology/index-processor {:indexes [:meaning]}))
```

### Host indexes

A host index keeps your own per-concept data current as the graph changes, without rebuilding it from full reads. Implement `ai.obney.ontology.indexer/Indexer`: `indexer-id` names it and is part of the index's key (a changed id builds a new index), and `index-texts` returns one value per text, aligned with them, any data Fressian can store. It is called once per catch-up with only the texts the index does not hold.

```clojure
(require '[ai.obney.ontology.indexer :as indexer])

(def fingerprinter
  (reify indexer/Indexer
    (indexer-id [_] "fingerprint-v1")
    (index-texts [_ texts] (mapv (fn [t] {:length (count t)}) texts))))

(def host-ctx
  (assoc-in index-ctx [:ontology/indexes :fingerprints]
            {:kind :host :fields [:label] :classes ["Tool"] :indexer fingerprinter}))

(ontology/index-entries host-ctx graph-id :fingerprints)
;; => [{:uri "urn:saw" :text "Saw" :value {:length 3}} ...]

(ontology/index-entries host-ctx graph-id :fingerprints {:freshness :available})
```

`index-entries` works for every kind: per concept, in URI order, its covered `:text` and its `:value` (the vector, the passages, or your value). It catches the index up first, so a concept written before the read is in it. `:freshness :available` reads the index as it stands, as search does. Catch-up, generations, isolation by store and tenant, and `index-processor` apply to a host index as to the other kinds; a change recomputes only the concepts it touches.

[Index and processor details](../src/ai/obney/ontology/interface.clj)

## Score texts in memory

`ai.obney.ontology.late-interaction/score-texts` scores texts against a query with any `LateInteractionModel`, with no index. It encodes the query once and the texts in one `encode-documents` call, and scores each text as `score` does. It returns `{:scores [double ...] :query-rows n}`: `:scores` is aligned with the texts, and `:query-rows` is the number of rows in the query's encoding, which is the ceiling of every score when the model's vectors are normalised. When the model's query encoding carries a `:truncation` report (`{:query-token-count :maximum-query-tokens :truncated? :discarded-token-count}`), the result carries it as `:truncation`.

```clojure
(require '[ai.obney.ontology.late-interaction :as li])

(li/score-texts model "a green living thing" ["A photosynthetic organism." "Bake the loaf."])
;; => {:scores [<MaxSim of the first text> <MaxSim of the second text>] :query-rows <rows in the query's encoding>}
```

## Companions

Two optional companions implement the model protocols. Each has its own dependency root, so a host that uses only the core never resolves DJL or OnnxRuntime. Add the ones you need in `deps.edn`.

- `embed-djl` is a sentence-transformer `Embedder` (MiniLM by default) for vector indexes.
- `colbert` is a late-interaction model and a reranker built on it.

```clojure
(require '[ai.obney.ontology.embed-djl :as embed-djl]
         '[ai.obney.ontology.colbert :as colbert])

(with-open [e (embed-djl/embedder)]
  (ontology/search (assoc-in index-ctx [:ontology/indexes :meaning :embedder] e)
                   graph-id {:query-text "a green living thing" :signals #{:embedding}}))

(with-open [enc (colbert/encoder)]
  (let [model (colbert/model enc)]
    (colbert/score-texts model "a green living thing" ["A photosynthetic organism." "Bake the loaf."])))
;; => {:scores [<MaxSim of the first text> <MaxSim of the second text>]
;;     :truncation {:query-token-count ... :maximum-query-tokens ... :truncated? ... :discarded-token-count ...}}
```

`colbert/score-texts` is this function over the ColBERT model, and its `:truncation` is always present. Each companion loads its model on first use and releases it when you close it. [embed-djl](../companions/embed-djl/README.md) · [colbert](../companions/colbert/README.md)

## Recipes

These recipes combine the public functions for common needs. They share this setup: a tool graph, and a parts graph whose parts belong to tools through a permitted cross-graph link.

```clojure
(require '[ai.obney.grain.event-store-v3.interface :as es]
         '[ai.obney.ontology.interface :as ontology]
         '[clojure.string :as str])

(def ctx {:event-store (es/start {:conn {:type :in-memory}}) :tenant-id (random-uuid)})
(def tools (:ontology-id (ontology/create-ontology! ctx {:name "Tools"})))
(def parts (:ontology-id (ontology/create-ontology! ctx {:name "Parts"})))

(doseq [[graph uri label description] [[tools "urn:saw" "Saw" "Cuts timber along or across the grain."]
                                       [tools "urn:plane" "Plane" "Smooths and flattens timber."]
                                       [parts "urn:blade" "Blade" "The cutting edge of a saw."]
                                       [parts "urn:handle" "Handle" "Where the hand holds a saw."]]]
  (ontology/create-concept! ctx graph {:uri uri :label label :description description}))

(ontology/register-predicate! ctx parts {:predicate "shop:partOf" :policy {:cross-ontology? true}})
(doseq [part ["urn:blade" "urn:handle"]]
  (ontology/create-relationship! ctx {:source-ontology-id parts :source-uri part
                                      :target-ontology-id tools :target-uri "urn:saw"
                                      :predicate "shop:partOf"}))
```

**Search several graphs at once.** Search each graph, then fuse the results. `fuse` identifies an item by its graph and URI, so concepts with one URI in two graphs stay apart, and each hit's `:ranks` says where each graph's search ranked it.

```clojure
(def hits
  (ontology/fuse (into {} (for [graph [tools parts]]
                            [graph (ontology/search ctx graph {:query-text "cutting timber"
                                                               :signals #{:lexical}})]))))

(mapv :label hits)
;; => the saw, the plane and the blade, best first
```

**Give a model graph context.** Find the best concept for a question, take the subgraph around it, and render it as text for a prompt. A code node can write this text to its own blackboard key.

```clojure
(defn graph-context [ctx graph-id question]
  (let [best (first (ontology/search ctx graph-id {:query-text question :signals #{:lexical} :limit 1}))
        {:keys [concepts relationships]} (ontology/subgraph ctx graph-id {:seeds [(:uri best)]})]
    (str/join "\n" (concat (map #(str "concept " (:uri %)) concepts)
                           (map #(str (:source-uri %) " " (:predicate %) " " (:target-uri %)) relationships)))))

(def context (graph-context ctx parts "cutting edge"))
;; => "concept urn:blade\nconcept urn:saw\nurn:blade shop:partOf urn:saw"
```

**Blend your own ranking into a search.** Rank concepts your own way, for example by recent use, best first, and fuse that list with a search. Weights set how much each list counts. Here the search ranks the saw first, and the plane, which both lists hold, rises above it.

```clojure
(def recently-used [{:ontology-id tools :uri "urn:plane"}])

(def blended
  (ontology/fuse {:search (ontology/search ctx tools {:query-text "timber grain" :signals #{:lexical}})
                  :recent recently-used}
                 {:weights {:recent 0.5}}))

(:uri (first blended))
;; => "urn:plane"
```

**Explain a hit.** Each result carries `:signal-scores`, each signal's own score for it. `paths` shows how another concept reaches it.

```clojure
(def hit (first (ontology/search ctx parts {:query-text "cutting edge" :signals #{:lexical}})))
(:signal-scores hit)
;; => {:lexical ...}

(def route (ontology/paths ctx parts {:from "urn:handle" :to {:ontology-id tools :uri "urn:saw"}}))
;; => [{:length 1 :steps [{:ontology-id tools :uri "urn:saw" :predicate "shop:partOf" ...}]}]
```
