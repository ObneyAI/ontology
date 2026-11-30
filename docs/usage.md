# Using Ontology

## Create and search a graph

Add the [dependency](../README.md#getting-started), then start a REPL with `clojure`. This example uses an in-memory Grain event store. In an application, take the tenant ID from the authenticated request.

```clojure
(require '[ai.obney.grain.event-store-v3.interface :as es]
         '[ai.obney.ontology.interface :as ontology])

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

Create parents before referring to them by URI. Use `get-concept-by-uri` for an exact lookup. Traversal reads the graph by `neighbours`, `expand`, `ancestors` and `descendants`; `paths` lists the simple routes between two concepts, shortest first, within a maximum length and count; `subgraph` returns the concepts within a depth of seed concepts, nearest first within a maximum count (saying when that count cut it), with the stored relationships among them. Search can combine text, graph traversal, and embeddings. A concept holds no vector: a host defines a vector index with an embedder, and the index computes vectors from the concepts' text. An import's `:similarity-threshold` compares meaning through that index. The public API documents the options and Malli schemas for search, imports, entity resolution, and snapshots. [API reference](../src/ai/obney/ontology/interface.clj)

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

`owl:sameAs` is symmetric and transitive by default, so a read may ask for its closure with `:transitive? true`. Same-as links never merge, rename or change the concepts they link.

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

## Commit graph and application events together

Use `ai.obney.ontology.grain/prepare-vocabulary` when a host command must commit a graph change and its own events atomically. Supply an `:ontology` definition with a stable `:request-id`, a vector of `:concepts`, and a vector of `:relationships` with endpoints identified by URI.

On success, append `:command-result/events` and the host events in one Grain append using the returned `:command-result/cas` as the append’s `:cas`. After a conflict, prepare again against the current state. The ontology ID is in `:command-result/data`. [Grain integration](../src/ai/obney/ontology/grain.clj) · [Tested example](../test/ai/obney/ontology/grain_test.clj)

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
