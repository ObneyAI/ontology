# colbert

An optional companion to the ontology library: a ColBERT late-interaction model for the core's
`LateInteractionModel` protocol, and a reranker built on it, through DJL with OnnxRuntime.
`answerdotai/answerai-colbert-small-v1` is the default checkpoint. The model reproduces the
reference ColBERT implementation on its checkpoint. It has its own dependencies root, so a host
that uses only the core never resolves DJL or OnnxRuntime.

## Dependency

```clojure
{:deps {ai.obney/ontology {:local/root "../ontology"}
        ai.obney/colbert  {:local/root "../ontology/companions/colbert"}}}
;; or, from git:
;; ai.obney/colbert {:git/url "<repository url>" :git/sha "<sha>" :deps/root "companions/colbert"}
```

## Usage

```clojure
(require '[ai.obney.ontology.colbert :as colbert]
         '[ai.obney.ontology.interface :as o])

(with-open [e (colbert/encoder)]
  (let [m (colbert/model e)
        ctx {:event-store ...
             :tenant-id ...
             :ontology/store-id ...
             :ontology/index-store ...
             :ontology/indexes {:passages {:kind :late-interaction
                                           :fields [:label :description]
                                           :model m}}
             :ontology/rerankers {:colbert (colbert/reranker m {:id "colbert" :text :description})}}]
    (o/search ctx graph {:query-text "who may end the agreement"
                         :signals #{:late-interaction}
                         :rerank :colbert})
    ;; MaxSim alone, as the index computes it:
    (colbert/score-texts m "who may end the agreement" ["Either party may terminate." "Bake the loaf."])))
;; => {:scores [..] :truncation {:query-token-count .. :maximum-query-tokens 32
;;                               :truncated? false :discarded-token-count 0}}
```

## Options

`(colbert/encoder opts)`:

- `:checkpoint` - default `colbert/default-checkpoint`. Any other checkpoint needs `:model-dir`,
  because only the default's file sizes are pinned; without it the encoder is rejected at
  construction.
- `:model-dir` - a string or File holding the checkpoint's files. Nothing is downloaded.
- `:cache-dir` - default `(colbert/default-cache-dir)`.
- `:fetch` - `(fn [url dest-file])`, the download capability. It defaults to the real HTTP download.

`(colbert/model encoder opts)`; several models can share one encoder, and making one loads nothing:

- `:maximum-query-tokens` - the query's rows, default the checkpoint's own `query_maxlen` (32). It
  must be greater than 3 and at most `max_position_embeddings`.
- `:passage-tokens` - the largest passage in word-piece tokens, default 256. It must be at most the
  checkpoint's document length less 3.
- `:split?` - default true. False keeps each text whole, cut at the model's document length.

A query is its tokens between the query markers, padded with mask rows to its rows; a longer query
is cut, and `encode-query` and `(colbert/query-truncation model text)` report how many tokens were
discarded. A document is its tokens between the document markers; its punctuation positions are
skipped. A text longer than the passage size is split into overlapping passages that start and end
on word boundaries. Each passage carries its text, verbatim from the document, as `:text`, so a
search can name the passage that matched best.

The model's id names its checkpoint and its passage settings (`<checkpoint> passages:256` or
`<checkpoint> whole`), so a change to either builds a new index. The query's rows are not part of
it.

Also: `(colbert/maximum-query-tokens model)`, the ceiling of a score;
`(colbert/score-texts model query texts)`; and `(colbert/reranker model {:id :text})`, which scores
each candidate's text against the query by the core's `late-interaction/score` and ranks by it,
ties keeping the candidates' order. A candidate whose text is nil or blank is left out.

## Files and the cache

The checkpoint's seven files are `model.onnx`, `tokenizer.json`, `config.json`,
`tokenizer_config.json`, `special_tokens_map.json`, `artifact.metadata` and `onnx_config.json`.

- With `:model-dir`, every file must exist, otherwise the error names the missing files. Their sizes
  are not checked and nothing is downloaded.
- Otherwise the default cache is `~/.cache/ai.obney.ontology/colbert/answerai-colbert-small-v1/`.
  Each file missing or of another size is downloaded once from
  `https://huggingface.co/<checkpoint>/resolve/main/<file>` through a `.part` file and verified by
  its pinned size; a mismatch is an error naming the file and both sizes. A complete cache downloads
  nothing.
- `onnx_config.json`'s `model_name` must equal the checkpoint.

## Failure

Loading happens on first use, once. Any `Exception` while loading or encoding is rethrown as
`ex-info` with `:cognitect.anomalies/category :cognitect.anomalies/fault`, `:checkpoint`, a message
starting `ColBERT checkpoint <checkpoint> failed: ` and the original as the cause. A fault this
companion already raised is not wrapped again. A setting the checkpoint cannot carry is
`:cognitect.anomalies/incorrect` and names the setting. A `java.lang.Error` propagates unchanged.
There is no retry, no fallback and no substitute result. A reranker's model fault is thrown, and the
core reports it as a failed rerank.

## Closing

The encoder is `java.lang.AutoCloseable`. Closing releases the tokenizer and the model if they were
loaded; closing an encoder that never loaded loads nothing. After it, an encoding through any model
of that encoder is a fault.

Each inference opens its own `Predictor`, one sequence per call, so an encoder is safe to share
between threads.
