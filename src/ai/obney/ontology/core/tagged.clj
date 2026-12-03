(ns ai.obney.ontology.core.tagged
  "The checks on the fields that carry text in a language, annotations and the header's prefixes.
   Each refusal is an incorrect anomaly that names the offending value."
  (:require [clojure.string :as str]
            [ai.obney.ontology.core.errors :as errors]
            [ai.obney.ontology.core.lossless :as lossless]))

(def ^:private language-tag #"[A-Za-z]{1,8}(-[A-Za-z0-9]{1,8})*")
(def ^:private prefix-name #"[A-Za-z][A-Za-z0-9_.-]*")

(defn- nonblank? [x] (and (string? x) (not (str/blank? x))))

(defn- check-texts!
  "A map from language tag to text: every tag a well-formed BCP 47 tag, every text a nonblank string."
  [texts what]
  (errors/require! (map? texts) (str what " must be a map from language tag to text"))
  (doseq [[tag text] texts]
    (errors/require! (and (string? tag) (re-matches language-tag tag))
                     (str "Language tag is not a well-formed BCP 47 tag: " (pr-str tag)))
    (errors/require! (nonblank? text)
                     (str what " text for language " (pr-str tag) " must be a nonblank string: " (pr-str text)))))

(defn- check-name!
  "A name that is written as an IRI: a nonblank string that is a valid IRI reference once expanded."
  [value what]
  (errors/require! (nonblank? value) (str what " must be a nonblank string: " (pr-str value)))
  (errors/require! (not (re-find #"[<>\s\x00-\x20]" value))
                   (str what " is not a valid IRI reference: " (pr-str value))))

(defn check-concept!
  "Refuse a concept definition or change whose labels, comments, see-also or is-defined-by break the rules."
  [{:keys [labels comments see-also is-defined-by] :as fields}]
  (when (contains? fields :labels) (check-texts! labels "Label"))
  (when (contains? fields :comments) (check-texts! comments "Comment"))
  (when (contains? fields :see-also)
    (errors/require! (sequential? see-also) "See-also must be a vector of names")
    (doseq [name see-also] (check-name! name "A see-also name")))
  (when (contains? fields :is-defined-by) (check-name! is-defined-by "The is-defined-by name")))

(defn check-prefixes!
  "Refuse prefixes that are not a map from a well-formed Turtle prefix to an absolute IRI, or that
   declare a standard prefix with another namespace."
  [prefixes]
  (errors/require! (map? prefixes) "Prefixes must be a map from prefix name to namespace IRI")
  (doseq [[prefix namespace] prefixes]
    (errors/require! (and (string? prefix) (re-matches prefix-name prefix) (not (str/ends-with? prefix ".")))
                     (str "Prefix name is not a well-formed Turtle prefix: " (pr-str prefix)))
    (errors/require! (lossless/absolute-iri? namespace)
                     (str "Namespace of prefix " (pr-str prefix) " is not an absolute IRI: " (pr-str namespace)))
    (when-let [standard (get lossless/namespaces prefix)]
      (errors/require! (= standard namespace)
                       (str "Prefix " (pr-str prefix) " is a standard prefix for " standard
                            " and cannot be declared with another namespace: " (pr-str namespace))))))

(defn check-header!
  "Refuse header fields that break the rules: a version, license or creator that is not a nonblank
   string, and prefixes (see check-prefixes!)."
  [{:keys [version license creator prefixes] :as fields}]
  (doseq [[field value] [[:version version] [:license license] [:creator creator]]
          :when (contains? fields field)]
    (errors/require! (nonblank? value)
                     (str "Ontology " (name field) " must be a nonblank string: " (pr-str value))))
  (when (contains? fields :prefixes) (check-prefixes! prefixes)))
