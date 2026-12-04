(ns ai.obney.ontology.core.analysis
  "Text analyzers for the keyword and BM25 signals: a function from text to the tokens it matches
   by. Without a named analyzer, tokens are the lower-cased runs of letters and digits. The
   :stemming analyzer reduces each of those tokens to its English stem (Snowball, the Porter2
   algorithm, from Apache Lucene's analysis-common), for documents and queries alike, so that
   nurse, nurses and nursing are one token."
  (:require [clojure.string :as str])
  (:import (org.tartarus.snowball.ext EnglishStemmer)))

(def names
  "The analyzers a search may name."
  #{:stemming})

(defn- plain-tokens [text]
  (re-seq #"[\p{L}\p{N}]+" (str/lower-case (or text ""))))

(defn tokenizer
  "The function from text to tokens for an analyzer name, nil for the default. A stemming
   tokenizer holds a stemmer, which is not thread safe: take one per use, never share it."
  [analyzer]
  (case analyzer
    nil plain-tokens
    :stemming (let [stemmer (EnglishStemmer.)]
                (fn [text]
                  (mapv (fn [token]
                          (.setCurrent stemmer ^String token)
                          (.stem stemmer)
                          (.getCurrent stemmer))
                        (plain-tokens text))))))
