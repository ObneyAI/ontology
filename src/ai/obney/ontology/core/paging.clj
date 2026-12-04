(ns ai.obney.ontology.core.paging
  "Cursors for reading a collection in pages. A cursor is an opaque string naming the kind of
   collection, the ontology, the revision the first page read and the last record of the page
   before it; later pages read that revision, so writes between pages neither repeat nor skip
   records."
  (:require [ai.obney.ontology.core.errors :as errors]
            [clojure.edn :as edn])
  (:import (java.util Base64)))

(def ^:private prefix "ont1.")

(defn encode
  "The cursor after `last-key`, the last record a page of `kind` (:concepts or :relationships)
   returned, read from `revision` of the ontology."
  [kind oid revision last-key]
  (str prefix (.encodeToString (.withoutPadding (Base64/getUrlEncoder))
                               (.getBytes (pr-str {:kind kind :ontology-id oid :revision revision :key last-key})
                                          "UTF-8"))))

(defn- unreadable! []
  (errors/fail! :cognitect.anomalies/incorrect "After is not a cursor this read gave"))

(defn decode
  "The {:revision :key} a cursor names, refused unless it is a cursor of this kind of read, read
   from this ontology."
  [kind oid cursor]
  (let [data (when (and (string? cursor) (.startsWith ^String cursor prefix))
               (try (edn/read-string (String. (.decode (Base64/getUrlDecoder) (subs cursor (count prefix))) "UTF-8"))
                    (catch Exception _ nil)))]
    (when-not (and (map? data) (:kind data) (pos-int? (:revision data)) (vector? (:key data))) (unreadable!))
    (errors/require! (= kind (:kind data)) (str "The cursor was read from a " (name (:kind data)) " collection, not " (name kind)))
    (errors/require! (= oid (:ontology-id data)) "The cursor was read from another ontology")
    (select-keys data [:revision :key])))

(defn after
  "The records of the vector that follow the one with `last-key`; the key of a record is
   (key-fn record)."
  [records key-fn last-key]
  (let [at (first (keep-indexed #(when (= last-key (key-fn %2)) %1) records))]
    (errors/require! at "The cursor's last record is not in this read: keep the selection the same across pages")
    (subvec records (inc at))))

(defn page
  "The first `limit` of the vector `records` (all of them without a limit). When more follow, the
   page carries the cursor of the next in its metadata as :next-after."
  [records key-fn limit kind oid revision]
  (if (and limit (> (count records) limit))
    (let [taken (subvec records 0 limit)]
      (with-meta taken {:next-after (encode kind oid revision (key-fn (peek taken)))}))
    records))
