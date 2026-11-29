# ColBERT fixtures: provenance

All three fixtures were made with the `answerdotai/answerai-colbert-small-v1` checkpoint, the
checkpoint this companion downloads by default.

- `python_scores.json`: the reference Python ColBERT implementation's exact, index-free rerank
  (the package pin is recorded inside the file) of 3 queries over 6 documents, on CPU, at the
  checkpoint's own 32 query rows. `rank` is 0-indexed.
- `token_ids.json`: the same reference implementation's query and document token ids and attention
  masks for those queries and documents, with the 32 query rows it used.
- `jvm_reference_parity.json`: captured from the earlier JVM implementation of this encoder, the
  code this companion replaces, running the same checkpoint through DJL and OnnxRuntime. For six
  texts (short, punctuation-heavy, accented and CJK, long, long with a distinct ending, and long
  with many multi-piece words, so that a passage boundary would fall inside a word without
  snapping) it
  records the passages at a passage size of 256 tokens and with each text kept whole: each
  passage's row count, its skipped positions, and the sum and the sum of squares of its row values.
  For three queries at 32 and 464 query rows it records the truncation report and the query rows'
  sums. It records every query's best-passage MaxSim against every text, split and whole, and, split, which passage scored best (its position and text; no two passages of a text tied). The
  earlier implementation reproduced `python_scores.json` (identical rankings, largest score
  difference 0.00001).

Tests read these files relative to the companion directory, `test/resources/colbert/`.
