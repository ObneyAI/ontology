(ns ai.obney.ontology.core.lossless
  "The lossless export encoding and its reader: one RDF statement per line, full IRIs, no blank nodes.

   Library vocabulary: every library field lives under urn:ai.obney.ontology: (see `lib`).

   Names. A concept URI, predicate or class name becomes an IRI: a name with a standard prefix
   (rdf, rdfs, owl, skos, xsd, dcterms) or a prefix the ontology declares expands to that
   namespace, an absolute IRI stays as written, and any other name is resolved against the
   ontology's base IRI. Reading compacts an IRI in one of those namespaces, the longest first. When
   reading the IRI back would not give the exact name, the subject also carries lib:name with the
   exact name, so no name changes on the way through. A see-also name that would not read back
   carries an order literal with the exact names, and an is-defined-by name lib:isDefinedByName.
   The declared prefixes are statements on the base IRI under lib:prefix:.

   Attributes. One statement per key, on a predicate under the base IRI: a keyword is its
   percent-encoded name, a namespaced keyword is the encoded namespace, a slash and the encoded
   name, a string is a tilde and its encoded text. Percent-encoding keeps only letters, digits,
   dot, underscore and hyphen, so the tilde and the slash are always markers.

   Values. A string, integer, double or boolean is an XSD-typed literal. A keyword is a literal of
   the library keyword datatype, a nil a literal of the library nil datatype. A map with string
   keys or a sequence, holding only JSON values, is one rdf:JSON literal. Anything else is one
   literal of the library EDN datatype, printed in a canonical order. A value neither form can
   read back to an equal value is rejected by name when written."
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [cognitect.anomalies :as anom]
            [ai.obney.ontology.core.errors :as errors]
            [ai.obney.ontology.core.source-registry :as source-registry]))

;; =============================================================================
;; Vocabulary
;; =============================================================================

(def lib-namespace "urn:ai.obney.ontology:")
(defn lib [local] (str lib-namespace local))

(def namespaces
  {"rdf" "http://www.w3.org/1999/02/22-rdf-syntax-ns#"
   "rdfs" "http://www.w3.org/2000/01/rdf-schema#"
   "owl" "http://www.w3.org/2002/07/owl#"
   "skos" "http://www.w3.org/2004/02/skos/core#"
   "xsd" "http://www.w3.org/2001/XMLSchema#"
   "dcterms" "http://purl.org/dc/terms/"})

(defn- w3c [prefix local] (str (namespaces prefix) local))

(def format-version "1")
(def relationship-namespace (lib "relationship:"))

(def ^:private rdf-type (w3c "rdf" "type"))
(def ^:private json-datatype (w3c "rdf" "JSON"))
(def ^:private edn-datatype (lib "edn"))
(def ^:private keyword-datatype (lib "keyword"))
(def ^:private nil-datatype (lib "nil"))
(def ^:private xsd-string (w3c "xsd" "string"))
(def ^:private xsd-integer (w3c "xsd" "integer"))
(def ^:private xsd-double (w3c "xsd" "double"))
(def ^:private xsd-boolean (w3c "xsd" "boolean"))

(def ^:private value-datatypes
  #{xsd-string xsd-integer xsd-double xsd-boolean keyword-datatype nil-datatype json-datatype edn-datatype})

(def subject-types
  "The type each kind of subject carries in an export: what the reader looks for and the writer avoids."
  {:concept (w3c "skos" "Concept") :class (lib "Class") :policy (lib "Predicate") :raw (lib "RawStatement")})

(def ^:private policy-booleans
  "The six boolean rules of a predicate policy: the rule, its library name and its OWL type, if any."
  [[:symmetric? "symmetric" "SymmetricProperty"]
   [:transitive? "transitive" "TransitiveProperty"]
   [:functional? "functional" "FunctionalProperty"]
   [:inverse-functional? "inverseFunctional" "InverseFunctionalProperty"]
   [:hierarchical? "hierarchical" nil]
   [:cross-ontology? "crossOntology" nil]])

;; =============================================================================
;; Terms and statements
;; =============================================================================

(defn escape-literal [s]
  (-> (str (or s ""))
      (str/replace "\\" "\\\\")
      (str/replace "\"" "\\\"")
      (str/replace "\n" "\\n")
      (str/replace "\r" "\\r")
      (str/replace "\t" "\\t")
      (str/replace "\b" "\\b")
      (str/replace "\f" "\\f")))

(defn- iri-term [iri] (str "<" iri ">"))
(defn- plain [s] (str "\"" (escape-literal s) "\""))
(defn- typed [{:keys [lexical datatype]}] (str (plain lexical) "^^" (iri-term datatype)))
(defn- statement [subject predicate object-term]
  (str (iri-term subject) " " (iri-term predicate) " " object-term " ."))

(defn- invalid! [message data]
  (throw (ex-info message (merge {::anom/category ::anom/incorrect ::anom/message message} data))))

;; =============================================================================
;; Names and IRIs
;; =============================================================================

(defn- scheme? [s] (boolean (re-find #"^[A-Za-z][A-Za-z0-9+.-]*:" s)))

(defn env
  "What names are written and read against: the ontology's base IRI and the prefixes it declares,
   beside the standard ones."
  [base declared]
  {:base base :declared (or declared {}) :prefixes (merge namespaces declared)})

(defn name->iri
  "The IRI a name is written as: a name whose prefix is a standard one, or one the ontology declares,
   is in that prefix's namespace; an absolute IRI stays as written; any other name is resolved
   against the base IRI. A name whose local part starts with two slashes is an absolute IRI, not a
   compact name, even when its scheme is a declared prefix."
  [{:keys [base declared]} value]
  (let [value (str value)
        [prefix local] (str/split value #":" 2)
        iri (cond (and local (namespaces prefix)) (str (namespaces prefix) local)
                  (and local (get declared prefix) (not (str/starts-with? local "//"))) (str (get declared prefix) local)
                  (scheme? value) value
                  :else (str base value))]
    (when (re-find #"[<>\s\x00-\x20]" iri)
      (invalid! "Invalid RDF IRI" {:uri value}))
    iri))

(defn- compaction
  "The [prefix namespace] an IRI is compacted with: the longest namespace the IRI starts with, a
   declared prefix before a standard one and then the prefix name deciding between equals."
  [{:keys [prefixes declared]} iri]
  (first (sort-by (fn [[p ns]] [(- (count ns)) (if (contains? declared p) 0 1) p])
                  (filter (fn [[_ ns]] (and (seq ns) (str/starts-with? iri ns))) prefixes))))

(defn iri->name
  "The name an IRI reads back as. An IRI in a namespace of the env's prefixes is compacted with the
   longest matching one. With strip-base?, an IRI under the base loses the base."
  [{:keys [base] :as env} iri strip-base?]
  (if-let [[prefix ns] (compaction env iri)]
    (str prefix ":" (subs iri (count ns)))
    (if (and strip-base? base (str/starts-with? iri base) (> (count iri) (count base)))
      (subs iri (count base))
      iri)))

(defn roundtrips?
  "Whether reading the IRI a name is written as gives the exact name."
  [env value strip-base?]
  (= value (iri->name env (name->iri env value) strip-base?)))

(defn check-distinct-iris!
  "Reject names of one kind (concept, class or predicate) that are written at the same IRI, naming
   them: two subjects at one IRI would read back as one."
  [env kind names]
  (doseq [[iri same] (group-by #(name->iri env %) (distinct names))
          :when (next same)]
    (invalid! (str "These " kind " names are written at the same IRI " iri ": " (str/join ", " (map pr-str (sort same))))
              {:iri iri :names (vec (sort same))})))

(defn- exact-name-statements
  "lib:name on the subject when reading its IRI back would not give the exact name."
  [env subject value strip-base?]
  (when-not (roundtrips? env value strip-base?)
    [(statement subject (lib "name") (plain value))]))

(defn- percent-encode [s]
  (str/join (map (fn [b]
                   (let [u (bit-and (long b) 0xff)
                         c (char u)]
                     (if (and (< u 128) (or (Character/isLetterOrDigit c) (contains? #{\. \_ \-} c)))
                       (str c)
                       (format "%%%02X" u))))
                 (.getBytes ^String s "UTF-8"))))

(defn- percent-decode [s] (java.net.URLDecoder/decode ^String s "UTF-8"))

(defn attribute-predicate
  "The predicate an attribute key is written on."
  [base k]
  (str base
       (cond
         (keyword? k) (if-let [n (namespace k)]
                        (str (percent-encode n) "/" (percent-encode (name k)))
                        (percent-encode (name k)))
         (string? k) (str "~" (percent-encode k))
         :else (invalid! (str "An attribute key cannot be exported: " (pr-str k)) {:key k}))))

(defn- attribute-key
  "The key a predicate under the base is, or nil when the predicate is not an attribute one."
  [base predicate]
  (when (and (str/starts-with? predicate base) (> (count predicate) (count base)))
    (let [local (subs predicate (count base))]
      (try
        (cond
          (str/starts-with? local "~") (percent-decode (subs local 1))
          (str/includes? local "/") (let [[n k] (str/split local #"/" 2)] (keyword (percent-decode n) (percent-decode k)))
          :else (keyword (percent-decode local)))
        (catch IllegalArgumentException _ nil)))))

;; =============================================================================
;; JSON
;; =============================================================================

(defn- json-value? [v]
  (or (nil? v) (boolean? v) (string? v) (integer? v)
      (and (instance? Double v) (not (Double/isNaN v)) (not (Double/isInfinite v)))
      (and (map? v) (not (record? v)) (every? (fn [[k x]] (and (string? k) (json-value? x))) v))
      (and (sequential? v) (every? json-value? v))))

(defn- json-string [^String s]
  (str "\""
       (str/join (map (fn [c]
                        (case c
                          \" "\\\"" \\ "\\\\" \newline "\\n" \return "\\r" \tab "\\t" \backspace "\\b" \formfeed "\\f"
                          (if (< (int c) 0x20) (format "\\u%04x" (int c)) (str c))))
                      s))
       "\""))

(defn- json-str [v]
  (cond
    (nil? v) "null"
    (boolean? v) (str v)
    (string? v) (json-string v)
    (integer? v) (str v)
    (instance? Double v) (Double/toString v)
    (map? v) (str "{" (str/join "," (map (fn [[k x]] (str (json-string k) ":" (json-str x))) (sort-by key v))) "}")
    :else (str "[" (str/join "," (map json-str v)) "]")))

(defn- parse-json [^String s]
  (let [n (.length s)
        i (volatile! 0)
        fail (fn [] (invalid! "Invalid JSON literal" {:position @i}))
        ws (fn [] (while (and (< @i n) (Character/isWhitespace (.charAt s (int @i)))) (vswap! i inc)))
        ch (fn [] (when (< @i n) (.charAt s (int @i))))
        expect (fn [c] (ws) (if (= c (ch)) (vswap! i inc) (fail)))]
    (letfn [(value []
              (ws)
              (case (ch)
                \{ (object)
                \[ (array)
                \" (string)
                \t (word "true" true)
                \f (word "false" false)
                \n (word "null" nil)
                (number)))
            (word [w v]
              (if (.startsWith s ^String w (int @i)) (do (vswap! i + (count w)) v) (fail)))
            (number []
              (let [m (re-matcher #"-?\d+(\.\d+)?([eE][+-]?\d+)?" s)]
                (.region m (int @i) n)
                (if (.lookingAt m)
                  (let [text (.group m)]
                    (vreset! i (.end m))
                    (if (or (.group m 1) (.group m 2))
                      (Double/parseDouble text)
                      (try (Long/parseLong text) (catch NumberFormatException _ (bigint (BigInteger. text))))))
                  (fail))))
            (string []
              (vswap! i inc)
              (let [sb ^StringBuilder (StringBuilder.)]
                (loop []
                  (let [c (ch)]
                    (cond
                      (nil? c) (fail)
                      (= c \") (do (vswap! i inc) (str sb))
                      (= c \\) (do (vswap! i inc)
                                   (let [e (ch)]
                                     (vswap! i inc)
                                     (case e
                                       \" (.append sb \")
                                       \\ (.append sb \\)
                                       \/ (.append sb \/)
                                       \b (.append sb \backspace)
                                       \f (.append sb \formfeed)
                                       \n (.append sb \newline)
                                       \r (.append sb \return)
                                       \t (.append sb \tab)
                                       \u (do (when (> (+ @i 4) n) (fail))
                                              (.append sb (char (Integer/parseInt (subs s @i (+ @i 4)) 16)))
                                              (vswap! i + 4))
                                       (fail)))
                                   (recur))
                      :else (do (.append sb c) (vswap! i inc) (recur)))))))
            (array []
              (vswap! i inc)
              (ws)
              (if (= \] (ch))
                (do (vswap! i inc) [])
                (loop [items [(value)]]
                  (ws)
                  (case (ch)
                    \, (do (vswap! i inc) (recur (conj items (value))))
                    \] (do (vswap! i inc) items)
                    (fail)))))
            (object []
              (vswap! i inc)
              (ws)
              (if (= \} (ch))
                (do (vswap! i inc) {})
                (loop [m {}]
                  (ws)
                  (when-not (= \" (ch)) (fail))
                  (let [k (string)
                        _ (expect \:)
                        m (assoc m k (value))]
                    (ws)
                    (case (ch)
                      \, (do (vswap! i inc) (recur m))
                      \} (do (vswap! i inc) m)
                      (fail))))))]
      (let [v (value)]
        (ws)
        (when (< @i n) (fail))
        v))))

;; =============================================================================
;; EDN
;; =============================================================================

(defn- edn-str
  "A value printed in a canonical order: maps by their printed keys, sets by their printed members."
  [v]
  (cond
    (map? v) (str "{" (str/join ", " (map (fn [[k x]] (str k " " x))
                                          (sort-by first (map (fn [[k x]] [(edn-str k) (edn-str x)]) v))))
                  "}")
    (set? v) (str "#{" (str/join " " (sort (map edn-str v))) "}")
    (vector? v) (str "[" (str/join " " (map edn-str v)) "]")
    (sequential? v) (str "(" (str/join " " (map edn-str v)) ")")
    :else (binding [*print-length* nil *print-level* nil *print-meta* false *print-dup* false]
            (pr-str v))))

(defn- read-edn [s]
  (try (edn/read-string s)
       (catch Exception _ ::unreadable)))

;; =============================================================================
;; Values
;; =============================================================================

(defn encode-value
  "The literal a value is written as: {:lexical :datatype}. what names the value in a rejection."
  [v what]
  (let [edn-literal (fn []
                      (let [text (edn-str v)]
                        (when-not (= v (read-edn text))
                          (invalid! (str what " holds a value that cannot be exported exactly: " text) {:value text}))
                        {:lexical text :datatype edn-datatype}))]
    (cond
      (string? v) {:lexical v :datatype xsd-string}
      (boolean? v) {:lexical (str v) :datatype xsd-boolean}
      (integer? v) {:lexical (str v) :datatype xsd-integer}
      (instance? Double v) {:lexical (Double/toString v) :datatype xsd-double}
      (keyword? v) {:lexical (subs (str v) 1) :datatype keyword-datatype}
      (nil? v) {:lexical "" :datatype nil-datatype}
      (and (or (map? v) (sequential? v)) (json-value? v)) {:lexical (json-str v) :datatype json-datatype}
      :else (edn-literal))))

(defn decode-value
  "The value a literal reads back as, or ::foreign when its datatype is not a value datatype."
  [{:keys [literal datatype]}]
  (condp = datatype
    xsd-string literal
    xsd-boolean (contains? #{"true" "1"} literal)
    xsd-integer (try (Long/parseLong literal) (catch NumberFormatException _ (bigint (BigInteger. ^String literal))))
    xsd-double (Double/parseDouble literal)
    keyword-datatype (keyword literal)
    nil-datatype nil
    json-datatype (parse-json literal)
    edn-datatype (let [v (read-edn literal)]
                   (when (= ::unreadable v) (invalid! "Invalid EDN literal" {:literal literal}))
                   v)
    ::foreign))

;; =============================================================================
;; Writing
;; =============================================================================

(defn- order-statement
  "The literal that keeps a list's order, when the statements alone would not give it back (or force?
   says they would not)."
  ([subject predicate xs] (order-statement subject predicate xs false))
  ([subject predicate xs force?]
   (when (and (some? xs) (or force? (not= xs (when (seq xs) (vec (sort (distinct xs)))))))
     [(statement subject predicate (typed {:lexical (json-str (vec xs)) :datatype json-datatype}))])))

(defn- tagged [text language] (str (plain text) "@" language))

(defn concept-statements
  "The statements of one concept. edge-triples holds the [subject predicate object] IRIs of the
   stored relationships: an annotation that is also the plain statement of one is written with the
   names that keep it apart."
  ([env concept] (concept-statements env concept #{}))
  ([env {:keys [uri label description scope entity-type alt-labels indicators concept-id attributes
                labels comments see-also is-defined-by]} edge-triples]
   (when (and uri label)
     (let [base (:base env)
           s (name->iri env uri)
           see-also (vec see-also)
           see-also-objects (map #(name->iri env %) see-also)
           shared? (fn [predicate iri] (contains? edge-triples [s predicate iri]))
           see-also-exact? (and (every? #(roundtrips? env % false) see-also)
                                (not-any? #(shared? (w3c "rdfs" "seeAlso") %) see-also-objects))
           defined-iri (when is-defined-by (name->iri env is-defined-by))
           defined-exact? (and (some? is-defined-by) (roundtrips? env is-defined-by false)
                               (not (shared? (w3c "rdfs" "isDefinedBy") defined-iri)))]
       (concat
        [(statement s rdf-type (iri-term (subject-types :concept)))
         (statement s (w3c "skos" "prefLabel") (plain label))]
        (exact-name-statements env s uri false)
        (map (fn [[tag text]] (statement s (w3c "skos" "prefLabel") (tagged text tag))) (sort-by key labels))
        (when description [(statement s (w3c "skos" "definition") (plain description))])
        (map (fn [[tag text]] (statement s (w3c "rdfs" "comment") (tagged text tag))) (sort-by key comments))
        (map #(statement s (w3c "rdfs" "seeAlso") (iri-term %)) (distinct see-also-objects))
        (order-statement s (lib "seeAlsoOrder") (not-empty see-also) (not see-also-exact?))
        (when defined-iri [(statement s (w3c "rdfs" "isDefinedBy") (iri-term defined-iri))])
        (when (and defined-iri (not defined-exact?)) [(statement s (lib "isDefinedByName") (plain is-defined-by))])
        (map #(statement s (w3c "skos" "altLabel") (plain %)) (distinct alt-labels))
        (order-statement s (lib "altLabelOrder") alt-labels)
        (when (some? scope) [(statement s (lib "scope") (typed (encode-value scope (str "The scope of " uri))))])
        (when (some? entity-type) [(statement s (lib "entityType") (typed (encode-value entity-type (str "The entity type of " uri))))])
        (map #(statement s (lib "indicator") (plain %)) (distinct indicators))
        (order-statement s (lib "indicatorOrder") indicators)
        (when concept-id [(statement s (lib "conceptId") (plain (str concept-id)))])
        (when (and (map? attributes) (empty? attributes))
          [(statement s (lib "attributes") (typed {:lexical "{}" :datatype json-datatype}))])
        (map (fn [[k v]]
               (statement s (attribute-predicate base k)
                          (typed (encode-value v (str "The attribute " (pr-str k) " of " uri)))))
             attributes))))))

(defn relationship-statements
  "The statements of one stored relationship: the edge itself, and a statement on a stable IRI
   derived from its identifier that carries the edge's parts and metadata."
  [env {:keys [relationship-id source-uri target-uri predicate metadata]}]
  (let [s (name->iri env source-uri)
        p (name->iri env predicate)
        o (name->iri env target-uri)
        node (str relationship-namespace relationship-id)]
    (concat
     [(statement s p (iri-term o))
      (statement node rdf-type (iri-term (w3c "rdf" "Statement")))
      (statement node (w3c "rdf" "subject") (iri-term s))
      (statement node (w3c "rdf" "predicate") (iri-term p))
      (statement node (w3c "rdf" "object") (iri-term o))]
     (when (not= predicate (iri->name env p false))
       [(statement node (lib "predicateName") (plain predicate))])
     (when (some? metadata)
       [(statement node (lib "metadata")
                   (typed (encode-value metadata (str "The metadata of the relationship " relationship-id))))]))))

(defn- name-objects [env names] (map #(iri-term (name->iri env %)) (distinct names)))

(defn class-statements
  "The statements of a declared class, as OWL where OWL has the rule."
  [env {:keys [class super-classes disjoint-with equivalent-to exactly-once write-once identity-stable? uri-stable?]}]
  (let [s (name->iri env class)
        multi (fn [predicate objects] (map #(statement s predicate %) (name-objects env objects)))]
    (concat
     [(statement s rdf-type (iri-term (w3c "owl" "Class")))
      (statement s rdf-type (iri-term (subject-types :class)))]
     (exact-name-statements env s class true)
     (multi (w3c "rdfs" "subClassOf") super-classes)
     (order-statement s (lib "superClassesOrder") (not-empty super-classes))
     (multi (w3c "owl" "disjointWith") disjoint-with)
     (order-statement s (lib "disjointWithOrder") (not-empty disjoint-with))
     (multi (w3c "owl" "equivalentClass") equivalent-to)
     (order-statement s (lib "equivalentClassOrder") (not-empty equivalent-to))
     (when (seq exactly-once)
       [(statement s (lib "exactlyOnce") (typed (encode-value exactly-once (str "The restrictions of " class))))])
     (when (seq write-once)
       [(statement s (lib "writeOnce") (typed (encode-value write-once (str "The write-once fields of " class))))])
     (when identity-stable?
       [(statement s (lib "identityStable") (typed (encode-value true "identity-stable")))])
     (when uri-stable?
       [(statement s (lib "uriStable") (typed (encode-value true "uri-stable")))]))))

(defn policy-statements
  "The statements of a registered predicate's policy, as OWL where OWL has the rule."
  [env predicate policy]
  (let [s (name->iri env predicate)
        multi (fn [p objects] (map #(statement s p %) (name-objects env objects)))]
    (concat
     [(statement s rdf-type (iri-term (subject-types :policy)))]
     (exact-name-statements env s predicate false)
     (mapcat (fn [[rule local owl]]
               (let [value (get policy rule)]
                 (cond
                   (and (true? value) owl) [(statement s rdf-type (iri-term (w3c "owl" owl)))]
                   (some? value) [(statement s (lib local) (typed (encode-value value (str "The rule " rule))))])))
             policy-booleans)
     (when (:inverse policy) (multi (w3c "owl" "inverseOf") [(:inverse policy)]))
     (multi (w3c "rdfs" "subPropertyOf") (:refines policy))
     (order-statement s (lib "refinesOrder") (:refines policy))
     (multi (w3c "owl" "equivalentProperty") (:equivalent-to policy))
     (order-statement s (lib "equivalentToOrder") (:equivalent-to policy))
     (when (:domain policy) (multi (w3c "rdfs" "domain") [(:domain policy)]))
     (when (:range policy) (multi (w3c "rdfs" "range") [(:range policy)])))))

(def prefix-predicate-namespace
  "A prefix the ontology declares is written on the base IRI, on a predicate under this namespace
   named for the prefix, with the prefix's namespace as its object."
  (lib "prefix:"))

(defn absolute-iri?
  "Whether text is an absolute IRI: a scheme, a colon and nothing an IRI cannot hold."
  [text]
  (and (string? text) (scheme? text) (not (re-find #"[<>\s\x00-\x20]" text))))

(defn- text-or-iri
  "A header value as an IRI when it is an absolute IRI, else as plain text."
  [text]
  (if (absolute-iri? text) (iri-term text) (plain text)))

(defn header-statements
  "The statements of the ontology's header, on the base IRI: its name, description, scope, version,
   license, creator and prefixes."
  [{:keys [base declared]} {:keys [name description scope version license creator]}]
  (concat
   [(statement base rdf-type (iri-term (w3c "owl" "Ontology")))
    (statement base (lib "format") (plain format-version))]
   (when (some? name) [(statement base (w3c "rdfs" "label") (plain name))])
   (when (some? description) [(statement base (w3c "rdfs" "comment") (plain description))])
   (when (some? scope) [(statement base (lib "scope") (typed (encode-value scope "The scope of the ontology")))])
   (when (some? version) [(statement base (w3c "owl" "versionInfo") (plain version))])
   (when (some? license) [(statement base (w3c "dcterms" "license") (text-or-iri license))])
   (when (some? creator) [(statement base (w3c "dcterms" "creator") (text-or-iri creator))])
   (map (fn [[prefix namespace]] (statement base (str prefix-predicate-namespace prefix) (iri-term namespace)))
        (sort-by key declared))))

;; =============================================================================
;; Turtle
;; =============================================================================

(def ^:private local-name #"[A-Za-z0-9_]([A-Za-z0-9_.-]*[A-Za-z0-9_-])?")
(def ^:private statement-line #"(?s)<([^>]*)> <([^>]*)> (<[^>]*>|\"(?:[^\"\\]|\\.)*\"(?:@[A-Za-z0-9-]+|\^\^<[^>]*>)?) \.")

(defn- abbreviate
  "p:local for an IRI that starts with the namespace of one of the prefixes and whose rest a Turtle
   prefixed name can hold, the longest namespace first, else nil."
  [candidates iri]
  (some (fn [[prefix ns]]
          (when (and (str/starts-with? iri ns) (re-matches local-name (subs iri (count ns))))
            [prefix (str prefix ":" (subs iri (count ns)))]))
        candidates))

(defn turtle
  "The Turtle rendering of an export's statement lines: the prefix declarations (the ontology's and
   every standard prefix the statements use), then the same statements in the same order, one per
   line, each term abbreviated through the prefixes when Turtle can write it so. Returns
   {:turtle string :triple-count n}."
  [{:keys [declared prefixes] :as env} lines]
  (let [candidates (sort-by (fn [[p ns]] [(- (count ns)) (if (contains? declared p) 0 1) p]) prefixes)
        used (volatile! #{})
        iri-term* (fn [iri]
                    (if-let [[prefix name] (abbreviate candidates iri)]
                      (do (vswap! used conj prefix) name)
                      (iri-term iri)))
        render (fn [line]
                 (let [[_ s p o] (or (re-matches statement-line line)
                                     (invalid! "A statement cannot be written as Turtle" {:statement line}))
                       object (if (str/starts-with? o "<")
                                (iri-term* (subs o 1 (dec (count o))))
                                (if-let [[_ literal datatype] (re-matches #"(?s)(\".*\")\^\^<([^>]*)>" o)]
                                  (str literal "^^" (iri-term* datatype))
                                  o))]
                   (str (iri-term* s) " " (if (= p rdf-type) "a" (iri-term* p)) " " object " .")))
        statements (mapv render lines)
        declarations (->> (merge (select-keys prefixes (filter #(contains? @used %) (keys prefixes))) declared)
                          (sort-by key)
                          (map (fn [[prefix ns]] (str "@prefix " prefix ": " (iri-term ns) " ."))))]
    {:turtle (str/join "\n" (concat declarations statements))
     :triple-count (count statements)}))

;; =============================================================================
;; Reading
;; =============================================================================

(defn export?
  "Whether parsed statements are a library export: they carry its format statement."
  [triples]
  (boolean (some #(= (lib "format") (:predicate %)) triples)))

(defn- literals [ts predicate]
  (filter #(and (= predicate (:predicate %)) (nil? (:object-uri %))) ts))

(defn- objects [ts predicate]
  (keep #(when (= predicate (:predicate %)) (:object-uri %)) ts))

(defn- single-literal
  "The one literal a subject holds for a predicate: an untagged one first, then the lowest."
  [ts predicate]
  (first (sort-by (juxt #(some? (:language %)) :literal) (literals ts predicate))))

(defn- language-literal? [t] (boolean (seq (:language t))))

(defn- untagged-literal
  "The lowest literal a subject holds for a predicate that carries no language tag."
  [ts predicate]
  (first (sort-by :literal (remove language-literal? (literals ts predicate)))))

(defn- tagged-texts
  "The texts a subject holds for a predicate in a language: a map from language tag to text, the
   lowest text where a language has several."
  [ts predicate]
  (reduce (fn [m t] (if (contains? m (:language t)) m (assoc m (:language t) (:literal t))))
          {} (sort-by (juxt :language :literal) (filter language-literal? (literals ts predicate)))))

(defn- listed
  "A multi-valued field: the order literal when the subject has one, else the sorted distinct values,
   else nil."
  [order-triple values]
  (if order-triple
    (vec (parse-json (:literal order-triple)))
    (when (seq values) (vec (sort (distinct values))))))

(defn- typed-literal [triple] (decode-value triple))

(defn- reserved-predicate? [predicate]
  (or (str/starts-with? predicate lib-namespace)
      (some #(str/starts-with? predicate %) (vals namespaces))))

(defn- attribute-triple?
  "Whether the reader takes a statement as an attribute of its subject concept."
  [base t]
  (and (nil? (:object-uri t))
       (not (reserved-predicate? (:predicate t)))
       (contains? value-datatypes (:datatype t))
       (some? (attribute-key base (:predicate t)))))

(def ^:private consumed-predicates
  "The predicates a reader consumes on a subject of each kind: the one definition the reader's
   :consumed statements and consumable-raw? both use. A concept also consumes its attributes and the
   type statement naming it a concept (see `consumed?`)."
  {:concept (into #{} (concat (map #(w3c "skos" %) ["prefLabel" "definition" "altLabel"])
                              (map lib ["name" "scope" "entityType" "indicator" "altLabelOrder" "indicatorOrder"
                                        "conceptId" "attributes" "seeAlsoOrder" "isDefinedByName"])))
   :class (into #{rdf-type (w3c "rdfs" "subClassOf") (w3c "owl" "disjointWith") (w3c "owl" "equivalentClass")}
                (map lib ["name" "superClassesOrder" "disjointWithOrder" "equivalentClassOrder" "exactlyOnce"
                          "writeOnce" "identityStable" "uriStable"]))
   :policy (into #{rdf-type (w3c "owl" "inverseOf") (w3c "rdfs" "subPropertyOf") (w3c "owl" "equivalentProperty")
                   (w3c "rdfs" "domain") (w3c "rdfs" "range")}
                 (concat (map lib ["name" "refinesOrder" "equivalentToOrder"])
                         (map #(lib (second %)) policy-booleans)))
   :header #{rdf-type (lib "format") (w3c "rdfs" "label") (w3c "rdfs" "comment") (lib "scope")
            (w3c "owl" "versionInfo") (w3c "dcterms" "license") (w3c "dcterms" "creator")}
   :statement #{rdf-type (w3c "rdf" "subject") (w3c "rdf" "predicate") (w3c "rdf" "object")
                (lib "predicateName") (lib "metadata")}})

(def ^:private concept-annotation-predicates
  "The predicates whose statements a reader takes, on a concept, as annotations naming another resource."
  #{(w3c "rdfs" "seeAlso") (w3c "rdfs" "isDefinedBy")})

(defn- consumed?
  "Whether a reader consumes a statement on a subject of the kind. A raw subject is consumed whole.
   A concept consumes its comments in a language but not an untagged comment, and its annotations
   that name a resource."
  [kind base {:keys [predicate object-uri] :as t}]
  (case kind
    :raw true
    :concept (or (attribute-triple? base t)
                 (cond
                   (= rdf-type predicate) (= (subject-types :concept) object-uri)
                   (some? object-uri) (contains? concept-annotation-predicates predicate)
                   (= (w3c "rdfs" "comment") predicate) (language-literal? t)
                   :else (contains? (consumed-predicates :concept) predicate)))
    :header (or (contains? (consumed-predicates :header) predicate)
                (str/starts-with? predicate prefix-predicate-namespace))
    (contains? (consumed-predicates kind) predicate)))

(defn consumable-raw?
  "Whether the reader would take a raw statement as something other than a raw statement if it were
   written as a plain triple: it would consume it on its subject (by `consumed?`), the subject is under
   the library namespace, it types its subject as a kind the reader recognises, it is the export's
   format statement, or it is the plain triple of a stored relationship. known holds the IRIs of the
   export's :concept, :class, :policy and :header subjects, and :edge-triples the
   [subject predicate object] IRIs of its stored relationships."
  [{:keys [base]} {:keys [known edge-triples]} {:keys [subject predicate object-uri] :as t}]
  (boolean (or (some (fn [kind] (and (contains? (get known kind) subject) (consumed? kind base t)))
                     [:concept :class :policy :header])
               (str/starts-with? subject lib-namespace)
               (and (= rdf-type predicate) (contains? (set (vals subject-types)) object-uri))
               (= (lib "format") predicate)
               (and object-uri (contains? edge-triples [subject predicate object-uri])))))

(defn raw-statements
  "A raw statement in its unambiguous form: a node on an IRI derived from the statement's content,
   marked as raw, holding the statement's parts. The reader returns exactly the statement."
  [{:keys [subject predicate object-uri literal language datatype] :as t}]
  (let [node (str (lib "raw:") (source-registry/sha256 (pr-str [subject predicate object-uri literal language datatype])))]
    (concat
     [(statement node rdf-type (iri-term (subject-types :raw)))
      (statement node (lib "rawSubject") (iri-term subject))
      (statement node (lib "rawPredicate") (iri-term predicate))]
     (when object-uri [(statement node (lib "rawObject") (iri-term object-uri))])
     (when (some? literal) [(statement node (lib "rawLiteral") (plain literal))])
     (when language [(statement node (lib "rawLanguage") (plain language))])
     (when datatype [(statement node (lib "rawDatatype") (iri-term datatype))]))))

(defn- read-raw [ts]
  (let [object #(first (objects ts (lib %)))
        literal #(:literal (single-literal ts (lib %)))]
    {:triple {:subject (object "rawSubject") :predicate (object "rawPredicate") :object-uri (object "rawObject")
              :language (literal "rawLanguage") :datatype (object "rawDatatype") :literal (literal "rawLiteral")}
     :consumed ts}))

(defn- read-concept [env edge-keys iri ts]
  (let [base (:base env)
        text-of #(:literal (single-literal ts %))
        exact (text-of (lib "name"))
        uri (or exact (iri->name env iri false))
        attribute-triples (filter #(attribute-triple? base %) ts)
        marker (single-literal ts (lib "attributes"))
        attributes (when (or marker (seq attribute-triples))
                     (into {} (map (fn [t] [(attribute-key base (:predicate t)) (decode-value t)])) attribute-triples))
        alt-labels (listed (single-literal ts (lib "altLabelOrder")) (map :literal (literals ts (w3c "skos" "altLabel"))))
        indicators (listed (single-literal ts (lib "indicatorOrder")) (map :literal (literals ts (lib "indicator"))))
        annotation-objects (fn [predicate]
                             (keep #(when (and (= predicate (:predicate %)) (:object-uri %)
                                               (not (contains? edge-keys [iri predicate (:object-uri %)])))
                                      (iri->name env (:object-uri %) false))
                                   ts))
        see-also (listed (single-literal ts (lib "seeAlsoOrder")) (annotation-objects (w3c "rdfs" "seeAlso")))
        is-defined-by (or (text-of (lib "isDefinedByName"))
                          (first (sort (annotation-objects (w3c "rdfs" "isDefinedBy")))))
        labels (tagged-texts ts (w3c "skos" "prefLabel"))
        comments (tagged-texts ts (w3c "rdfs" "comment"))
        consumed (filter #(consumed? :concept base %) ts)
        scope-triple (single-literal ts (lib "scope"))
        entity-triple (single-literal ts (lib "entityType"))
        concept-id (text-of (lib "conceptId"))]
    {:concept (cond-> {:uri uri
                       :label (or (:literal (untagged-literal ts (w3c "skos" "prefLabel"))) uri)
                       :description (or (text-of (w3c "skos" "definition")) "Imported RDF concept")}
                scope-triple (assoc :scope (typed-literal scope-triple))
                entity-triple (assoc :entity-type (typed-literal entity-triple))
                (some? alt-labels) (assoc :alt-labels alt-labels)
                (some? indicators) (assoc :indicators indicators)
                (seq labels) (assoc :labels labels)
                (seq comments) (assoc :comments comments)
                (some? see-also) (assoc :see-also see-also)
                is-defined-by (assoc :is-defined-by is-defined-by)
                concept-id (assoc :concept-id (or (parse-uuid concept-id)
                                                  (invalid! "A concept identifier is not a UUID" {:uri uri})))
                (some? attributes) (assoc :attributes attributes))
     :consumed consumed}))

(defn- name-resolver
  "A function from an IRI to the name it stands for: the exact name its own statements give, else
   the name read back from the IRI."
  [exact-names env strip-base?]
  (fn [iri] (or (get exact-names iri) (iri->name env iri strip-base?))))

(defn- subjects-typed [by-subject type-iri]
  (sort (keep (fn [[subject ts]]
                (when (some #(and (= rdf-type (:predicate %)) (= type-iri (:object-uri %))) ts) subject))
              by-subject)))

(defn- exact-name-of [ts]
  (:literal (single-literal ts (lib "name"))))

(defn read-export
  "What a library export holds: {:base :concepts :relationships :classes :policies :rdf-triples},
   where :rdf-triples are the statements the reader did not understand."
  [triples]
  (let [format-triple (first (filter #(= (lib "format") (:predicate %)) triples))
        _ (when-not (= format-version (:literal format-triple))
            (invalid! (str "Unsupported export format: " (pr-str (:literal format-triple))) {}))
        base (:subject format-triple)
        declared (into {} (keep (fn [t] (when (and (= base (:subject t)) (:object-uri t)
                                                  (str/starts-with? (:predicate t) prefix-predicate-namespace))
                                         [(subs (:predicate t) (count prefix-predicate-namespace)) (:object-uri t)])))
                       (sort-by pr-str triples))
        env (env base declared)
        by-subject (group-by :subject triples)
        class-iris (subjects-typed by-subject (subject-types :class))
        policy-iris (subjects-typed by-subject (subject-types :policy))
        concept-iris (subjects-typed by-subject (subject-types :concept))
        exact (fn [iris] (into {} (keep (fn [iri] (when-let [n (exact-name-of (by-subject iri))] [iri n]))) iris))
        concept-name (name-resolver (exact concept-iris) env false)
        class-name (name-resolver (exact class-iris) env true)
        predicate-name (name-resolver (exact policy-iris) env false)
        statement-iris (sort (filter #(str/starts-with? % relationship-namespace) (keys by-subject)))
        relationship-reads
        (mapv (fn [iri]
                (let [ts (by-subject iri)
                      id (parse-uuid (subs iri (count relationship-namespace)))
                      [s p o] (map #(first (objects ts (w3c "rdf" %))) ["subject" "predicate" "object"])
                      _ (when-not (and id s p o)
                          (invalid! "A relationship statement lacks its identifier, subject, predicate or object" {:iri iri}))
                      metadata (some-> (single-literal ts (lib "metadata")) typed-literal)
                      predicate (or (:literal (single-literal ts (lib "predicateName"))) (iri->name env p false))]
                  {:entry (cond-> {:relationship-id id :source-uri (concept-name s) :predicate predicate
                                   :target-uri (concept-name o)}
                            (some? metadata) (assoc :metadata metadata))
                   :edge [s p o]
                   :consumed (filter #(consumed? :statement base %) ts)}))
              statement-iris)
        edge-keys (into #{} (map :edge) relationship-reads)
        concept-reads (mapv #(read-concept env edge-keys % (by-subject %)) concept-iris)
        class-reads
        (mapv (fn [iri]
                (let [ts (by-subject iri)
                      refs (fn [predicate order]
                             (some-> (listed (single-literal ts (lib order)) (map class-name (objects ts predicate))) vec))
                      flag (fn [local] (boolean (some-> (single-literal ts (lib local)) typed-literal)))
                      value (fn [local] (some-> (single-literal ts (lib local)) typed-literal))]
                  {:declaration {:class (class-name iri)
                                 :super-classes (or (refs (w3c "rdfs" "subClassOf") "superClassesOrder") [])
                                 :disjoint-with (or (refs (w3c "owl" "disjointWith") "disjointWithOrder") [])
                                 :equivalent-to (or (refs (w3c "owl" "equivalentClass") "equivalentClassOrder") [])
                                 :exactly-once (vec (value "exactlyOnce"))
                                 :write-once (vec (value "writeOnce"))
                                 :identity-stable? (flag "identityStable")
                                 :uri-stable? (flag "uriStable")}
                   :consumed (filter #(consumed? :class base %) ts)}))
              class-iris)
        policy-reads
        (mapv (fn [iri]
                (let [ts (by-subject iri)
                      types (set (objects ts rdf-type))
                      booleans (into {}
                                     (keep (fn [[rule local owl]]
                                             (cond
                                               (and owl (contains? types (w3c "owl" owl))) [rule true]
                                               (single-literal ts (lib local)) [rule (typed-literal (single-literal ts (lib local)))])))
                                     policy-booleans)
                      refs (fn [predicate order resolve]
                             (let [values (map resolve (objects ts predicate))
                                   order-triple (single-literal ts (lib order))]
                               (when (or order-triple (seq values)) (listed order-triple values))))
                      one (fn [predicate resolve] (some-> (first (objects ts predicate)) resolve))]
                  {:predicate (predicate-name iri)
                   :policy (cond-> booleans
                             (one (w3c "owl" "inverseOf") predicate-name) (assoc :inverse (one (w3c "owl" "inverseOf") predicate-name))
                             (refs (w3c "rdfs" "subPropertyOf") "refinesOrder" predicate-name)
                             (assoc :refines (refs (w3c "rdfs" "subPropertyOf") "refinesOrder" predicate-name))
                             (refs (w3c "owl" "equivalentProperty") "equivalentToOrder" predicate-name)
                             (assoc :equivalent-to (refs (w3c "owl" "equivalentProperty") "equivalentToOrder" predicate-name))
                             (one (w3c "rdfs" "domain") class-name) (assoc :domain (one (w3c "rdfs" "domain") class-name))
                             (one (w3c "rdfs" "range") class-name) (assoc :range (one (w3c "rdfs" "range") class-name)))
                   :consumed (filter #(consumed? :policy base %) ts)}))
              policy-iris)
        raw-iris (subjects-typed by-subject (subject-types :raw))
        raw-reads (mapv #(read-raw (by-subject %)) raw-iris)
        header (filter #(and (= base (:subject %)) (consumed? :header base %)) triples)
        consumed (into #{} (concat header
                                   (mapcat :consumed concept-reads)
                                   (mapcat :consumed relationship-reads)
                                   (mapcat :consumed class-reads)
                                   (mapcat :consumed policy-reads)
                                   (mapcat :consumed raw-reads)
                                   (filter #(and (:object-uri %) (contains? edge-keys [(:subject %) (:predicate %) (:object-uri %)]))
                                           triples)))]
    {:base base
     :prefixes declared
     :concepts (mapv :concept concept-reads)
     :relationships (mapv :entry relationship-reads)
     :classes (mapv :declaration class-reads)
     :policies (mapv #(select-keys % [:predicate :policy]) policy-reads)
     :rdf-triples (vec (concat (map :triple raw-reads) (remove consumed triples)))}))

;; =============================================================================
;; Schema plan
;; =============================================================================

(def ^:private policy-rules
  [:symmetric? :transitive? :functional? :inverse-functional? :hierarchical? :cross-ontology?
   :inverse :refines :equivalent-to :domain :range])

(defn schema-plan
  "The operations that bring an ontology's classes and predicate policies to the declared ones, as
   [command-name request] in the order they apply: classes declared, predicates registered, rules that
   name other predicates set, then the class parts that name other classes or predicates."
  [ontology classes policies]
  (let [have-classes (:classes ontology) have-policies (:predicate-policies ontology)
        new-classes (remove #(contains? have-classes (:class %)) classes)
        new-policies (remove #(contains? have-policies (:predicate %)) policies)
        changed-classes (filter #(and (contains? have-classes (:class %)) (not= % (get have-classes (:class %)))) classes)
        changed-policies (filter #(and (contains? have-policies (:predicate %))
                                       (not= (:policy %) (get have-policies (:predicate %)))) policies)
        references [:super-classes :disjoint-with :equivalent-to :exactly-once]]
    (vec (concat
          (for [c new-classes]
            [:ontology/declare-class (select-keys c [:class :write-once :identity-stable? :uri-stable?])])
          (for [p new-policies]
            [:ontology/register-predicate {:predicate (:predicate p)
                                           :policy (apply dissoc (:policy p) [:refines :equivalent-to])}])
          (for [p new-policies :let [named (select-keys (:policy p) [:refines :equivalent-to])] :when (seq named)]
            [:ontology/update-predicate {:predicate (:predicate p) :policy named}])
          (for [{:keys [predicate policy]} changed-policies
                :let [old (get have-policies predicate)]]
            [:ontology/update-predicate {:predicate predicate
                                         :policy (into {} (keep (fn [rule]
                                                                  (when (not= (get policy rule) (get old rule))
                                                                    [rule (get policy rule)])))
                                                       policy-rules)}])
          (for [c new-classes :let [named (select-keys c references)] :when (some seq (vals named))]
            [:ontology/update-class (into {:class (:class c)} (filter (comp seq val)) named)])
          (for [c changed-classes]
            [:ontology/update-class (select-keys c [:class :super-classes :disjoint-with :equivalent-to :exactly-once
                                                    :write-once :identity-stable? :uri-stable?])])))))
