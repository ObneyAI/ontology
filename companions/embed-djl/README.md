# embed-djl

An optional companion to the ontology library: a sentence-transformer text embedder for the core's
`Embedder` protocol, through DJL with PyTorch. MiniLM (`sentence-transformers/all-MiniLM-L6-v2`,
384 dimensions) is the default. It has its own dependencies root, so a host that uses only the core
never resolves DJL or PyTorch.

## Dependency

```clojure
{:deps {ai.obney/ontology  {:local/root "../ontology"}
        ai.obney/embed-djl {:local/root "../ontology/companions/embed-djl"}}}
;; or, from git:
;; ai.obney/embed-djl {:git/url "<repository url>" :git/sha "<sha>" :deps/root "companions/embed-djl"}
```

## Usage

```clojure
(require '[ai.obney.ontology.embed-djl :as embed-djl])

(with-open [e (embed-djl/embedder)]
  (let [ctx {:event-store ...
             :tenant-id ...
             :ontology/store-id ...
             :ontology/index-store ...
             :ontology/indexes {:vectors {:kind :vector
                                          :fields [:label :description]
                                          :embedder e}}}]
    (o/search ctx graph {:query-text "a sticky substance" :signals #{:embedding}})))
```

## Options

`(embed-djl/embedder opts)`:

- `:model-id` - default `embed-djl/default-model-id`.
- `:batch-size` - texts per prediction, default 64.
- `:max-chars` - each text is capped at this length before prediction, default 8000. MiniLM reads
  only its first 256 tokens, so the cap loses nothing and avoids a padded-sequence overflow.
- `:predict-batch` - `(fn [texts])` returning one float array or number sequence per text. When
  supplied, no model is ever loaded (for tests or a different runtime).

The model loads lazily on first use and is held by the embedder. Each prediction opens its own
`Predictor`, so an embedder is safe to share between threads.

## Failure

Any `Exception` from loading or prediction is rethrown as `ex-info` with
`:cognitect.anomalies/category :cognitect.anomalies/fault`, `:model-id`, a message naming the model
and the original as the cause. A prediction that returns the wrong number of vectors is the same
fault. There is no retry, no per-text fallback and no substitute vector. A `java.lang.Error`
propagates unchanged.

## Closing

The embedder is `java.lang.AutoCloseable`. Closing releases the model if one was loaded; closing an
embedder that never loaded one does nothing.
