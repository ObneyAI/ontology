# 0001. Retrieval signals are independently selectable, and model-backed signals are optional companion packages

## Status

Accepted.

## Context

The library searches with lexical matching, graph traversal and caller-supplied embeddings. Its first consumer, ORC, also ran its own embedding model and its own late-interaction (ColBERT) index beside the library. As a result, every application that wanted those signals had to build them itself, or take a dependency on ORC. The ColBERT implementation had no ORC-specific dependency apart from one registration call. Every use of it was ontology retrieval.

## Decision

A search uses any subset of four signals: graph, lexical, embedding and late-interaction (`:late-interaction`, served by the ColBERT companion). Two or more signals are fused by weighted reciprocal rank fusion.

- **Companion packages.** Embedding and ColBERT come from optional companion packages in this repository. Each has its own dependency root, so an application that uses neither carries no native machine-learning dependency.
- **ColBERT's dual role.** ColBERT implements both the index and the reranker plug-in points.
- **Missing signals.** A search that explicitly asks for a signal with no configured companion returns an anomaly naming that signal.
- **Failed signals.** A signal that fails during a search fails the search, unless the caller asks for a partial search. A partial search returns each signal's status with its results.

## Considered options

- **ColBERT stays in ORC behind the plug-in points.** Rejected: ontology users would depend on the ORC repository for an ontology retrieval feature.
- **ColBERT in its own repository.** Deferred: a third repository is not justified while all users are ontology users.
- **Silently narrowing to the remaining signals.** Rejected: degradation must be visible.

## Consequences

- This repository's continuous integration builds a native ONNX companion. Its tests run in their own JVM, and the model download is needed only for its opt-in parity test.
- ORC removes its ColBERT service and its own embedding code.
