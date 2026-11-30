# 0002. Writes are prepared batches committed under combinable footprint guards, and a revision advances once per append

## Status

Accepted.

## Context

Applications built on Grain often need to commit graph changes together with their own events, in one atomic append. `prepare-vocabulary` proved this pattern, but it can only create. Grain allows a single compare-and-set check per append. Its tag filters match only events that carry every given tag.

The library's guard rejected any write if anything in the ontology had changed since the read. When an operation crossed ontologies, the guard covered the whole tenant. With one busy ontology, concurrent writers to unrelated concepts therefore conflicted. Revisions were also stamped by the writer, one per event, so a multi-event decision advanced several revisions, and a snapshot could show half of it.

## Decision

`prepare` validates any batch of library operations against current state:
- create and update
- relationship add, update and retract
- delete, rename and merge
- import
- schema changes

It returns the events, the results and a guard. It accepts an earlier prepared batch, so later steps can see earlier ones.

**The guard is a footprint.** It covers the concepts read or changed, the relationships touched, the URI claimed and the hierarchy path validated. It is expressed as a predicate over the ontology's events since the read head.

**These writes keep the whole-ontology guard:**
- schema and policy writes
- imports that resolve by label or by meaning
- writes pinned with an expected revision

**The merge helper** combines guards into Grain's single check:
- types are the union
- tags are the intersection
- `:after` is required on every guard, and the minimum is used
- limit and reverse apply only after each guard re-filters its own view

Merged guards can be merged again.

**A revision advances once per append** and is read from the log, never stamped by the writer.

## Considered options

- **The library performs the host's append itself.** Rejected: Grain's command processor performs the append.
- **Keep the whole-ontology guard, and have hosts serialise their writers or retry.** Rejected: that is a workaround in every consumer.

## Consequences

- Revision numbers change meaning for existing users.
- Footprints need careful tests for uniqueness, hierarchy, functional and disjointness invariants under concurrency.
- Mutation testing covers the guard and the merge helper.
