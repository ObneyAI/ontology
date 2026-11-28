# 0003. Indexes are derived data kept fresh by checkpointed catch-up, and embeddings are index data, not concept facts

## Status

Accepted.

## Context

Embeddings were stored on concepts as `:embedding` and `:embedding-model`, in concept events and graph state. Two problems followed:
- **Changing the model rewrote every concept.**
- **The vectors bloated the event log and state,** by several kilobytes per concept.

Index freshness was each application's problem. A library has no background runtime of its own, so it cannot run a process to keep indexes current.

## Decision

**Every index is derived data, and is never the source of truth.** This covers vector, ColBERT, lexical and graph-adjacency indexes.
- **Index definitions** name the classes and fields an index covers, derived fields included.
- **Embeddings** are produced by a configured embedder and held in a vector index.
- **Import resolution** embeds incoming text through the embedder and reads the index.
- **Supplied vectors.** An application that computes vectors elsewhere supplies its own embedder.

**Catch-up keeps each index fresh.** Each index records the last graph change it absorbed, and one catch-up mechanism applies the changes since then:
- It is idempotent per event.
- It is atomic, and never moves its checkpoint backwards.
- A lock is held per index key.
- The key is the store identifier, tenant, index definition, model and generation.

**When catch-up runs:**
- **By default, on read.** A search asks for the latest state (catch up first) or the available state (search what is ready).
- **Optionally, in a host processor.** A host with heavy write traffic may run a Grain processor adapter that calls the same catch-up continuously.

**New generations** are built and activated by an atomic swap. A stable store identifier is required.

## Considered options

- **Keep vectors on concepts.** Rejected: model churn, size, and a source of truth tied to a model.
- **Background-only maintenance.** Rejected: it needs a host runtime, and reads go stale.

## Consequences

- This is a breaking change to the concept shape for existing users. Legacy `:embedding` fields are stripped when old events are applied.
- Index lifecycle is not graph state, so it never touches revisions or guards.
