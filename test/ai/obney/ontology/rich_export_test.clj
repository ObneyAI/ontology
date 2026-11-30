(ns ai.obney.ontology.rich-export-test
  "Labels and comments in other languages, see-also and is-defined-by annotations, the header's
   version, license, creator and prefixes, and a Turtle rendering of an export. Each returns from an
   export unchanged. Derived from LosslessExport, TaggedTextAndPrefixesAreChecked and
   TurtleHoldsTheSameStatements."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [ai.obney.ontology.interface :as o]
            [ai.obney.ontology.support :as h]))

(def ^:private base "http://example.org/workshop/")
(def ^:private shop "http://example.org/shop#")

(def ^:private header
  {:name "Workshop" :description "Parts and tools." :base-uri base
   :version "2.1" :license "https://creativecommons.org/licenses/by/4.0/" :creator "The Workshop Guild"
   :prefixes {"shop" shop}})

(def ^:private wheel
  {:uri "shop:wheel" :label "Wheel" :description "Turns on an axle."
   :labels {"fr" "Roue" "de-CH" "Rad"}
   :comments {"en" "Usually round." "fr" "Souvent rond."}
   :see-also ["https://en.wikipedia.org/wiki/Wheel" "urn:isbn:0451450523"]
   :is-defined-by base})

(defn- new-graph [ctx request] (:ontology-id (h/ok! (o/create-ontology! ctx request))))

(defn- build! [ctx graph]
  (h/ok! (o/register-predicate! ctx graph {:predicate "shop:partOf" :policy {}}))
  (h/ok! (o/create-concept! ctx graph {:uri "shop:cart" :label "Cart" :description "A wheeled assembly."}))
  (h/ok! (o/create-concept! ctx graph wheel))
  (h/ok! (o/create-relationship! ctx {:source-ontology-id graph :source-uri "shop:wheel" :target-ontology-id graph
                                      :target-uri "shop:cart" :predicate "shop:partOf"})))

(def ^:private fields [:uri :label :description :labels :comments :see-also :is-defined-by])

(defn- concepts [ctx graph]
  (into {} (map (juxt :uri #(select-keys % fields))) (o/get-concepts ctx {:ontology-id graph})))

(defn- header-of [ctx graph]
  (select-keys (o/get-ontology ctx graph) [:name :description :base-uri :version :license :creator :prefixes]))

(defn- import! [ctx graph text]
  (h/ok! (o/import-rdf! ctx graph {:content text :contribution-id (random-uuid)
                                   :source {:source-id (random-uuid) :content-hash "export"}})))

(defn- lines [text] (set (str/split-lines text)))

(deftest tagged-text-and-annotations-return-from-an-export-unchanged
  (h/with-context [ctx]
    (let [a (new-graph ctx header)
          _ (build! ctx a)
          export (:ttl-output (o/export-snapshot ctx a))
          wheel-iri (str "<" shop "wheel>")]
      (testing "the export writes them with their standard predicates"
        (is (contains? (lines export) (str wheel-iri " <http://www.w3.org/2004/02/skos/core#prefLabel> \"Wheel\" .")) "the label is untagged")
        (is (contains? (lines export) (str wheel-iri " <http://www.w3.org/2004/02/skos/core#prefLabel> \"Roue\"@fr .")))
        (is (contains? (lines export) (str wheel-iri " <http://www.w3.org/2004/02/skos/core#prefLabel> \"Rad\"@de-CH .")))
        (is (contains? (lines export) (str wheel-iri " <http://www.w3.org/2000/01/rdf-schema#comment> \"Souvent rond.\"@fr .")))
        (is (contains? (lines export) (str wheel-iri " <http://www.w3.org/2000/01/rdf-schema#seeAlso> <https://en.wikipedia.org/wiki/Wheel> .")))
        (is (contains? (lines export) (str wheel-iri " <http://www.w3.org/2000/01/rdf-schema#isDefinedBy> <" base "> ."))))
      (h/with-context [fresh]
        (let [b (new-graph fresh header)]
          (import! fresh b export)
          (is (= (concepts ctx a) (concepts fresh b)) "labels, comments and annotations return, in their order")
          (is (= export (:ttl-output (o/export-snapshot fresh b))) "a second export is identical"))))))

(deftest tagged-text-and-annotations-can-change
  (h/with-context [ctx]
    (let [graph (new-graph ctx header)
          _ (build! ctx graph)
          id (:concept-id (o/get-concept-by-uri ctx graph "shop:wheel"))]
      (h/ok! (o/update-concept! ctx graph id {:changes {:labels {"it" "Ruota"} :comments {"it" "Gira."}
                                                        :see-also ["urn:isbn:0000000000"] :is-defined-by "urn:other"}}))
      (is (= {:labels {"it" "Ruota"} :comments {"it" "Gira."} :see-also ["urn:isbn:0000000000"] :is-defined-by "urn:other"}
             (select-keys (o/get-concept-by-uri ctx graph "shop:wheel") [:labels :comments :see-also :is-defined-by]))))))

(deftest the-header-returns-from-an-export-unchanged
  (h/with-context [ctx]
    (let [a (new-graph ctx header)
          export (:ttl-output (o/export-snapshot ctx a))
          head (str "<" base ">")]
      (is (= (select-keys header [:version :license :creator :prefixes]) (select-keys (header-of ctx a) [:version :license :creator :prefixes]))
          "the ontology holds them")
      (is (contains? (lines export) (str head " <http://www.w3.org/2002/07/owl#versionInfo> \"2.1\" .")))
      (is (contains? (lines export) (str head " <http://purl.org/dc/terms/license> <https://creativecommons.org/licenses/by/4.0/> .")) "a license IRI is an IRI")
      (is (contains? (lines export) (str head " <http://purl.org/dc/terms/creator> \"The Workshop Guild\" .")) "a creator that is not an IRI is text")
      (h/with-context [fresh]
        (let [b (new-graph fresh header)]
          (import! fresh b export)
          (is (= (header-of ctx a) (header-of fresh b)))
          (is (= export (:ttl-output (o/export-snapshot fresh b))) "a second export is identical")))
      (testing "they change through update-ontology!"
        (h/ok! (o/update-ontology! ctx a {:version "2.2" :license "MIT" :creator "urn:guild" :prefixes {"shop" shop "tool" "http://example.org/tool#"}}))
        (is (= {:version "2.2" :license "MIT" :creator "urn:guild" :prefixes {"shop" shop "tool" "http://example.org/tool#"}}
               (select-keys (header-of ctx a) [:version :license :creator :prefixes])))))))

(deftest a-compact-name-is-written-in-the-namespace-its-prefix-declares
  (h/with-context [ctx]
    (let [a (new-graph ctx header)
          _ (build! ctx a)
          export (:ttl-output (o/export-snapshot ctx a))]
      (is (contains? (lines export) (str "<" shop "wheel> <" shop "partOf> <" shop "cart> .")) "the edge uses the declared namespace")
      (is (not (str/includes? export "<shop:")) "no compact name is written as if its prefix were a URI scheme")
      (h/with-context [fresh]
        (let [b (new-graph fresh header)]
          (import! fresh b export)
          (is (= #{"shop:wheel" "shop:cart"} (set (map :uri (o/get-concepts fresh {:ontology-id b})))) "the names read back compact")
          (is (= #{["shop:wheel" "shop:partOf" "shop:cart"]}
                 (set (map (juxt :source-uri :predicate :target-uri)
                           (filter #(= "shop:partOf" (:predicate %)) (o/get-relationships fresh b))))))
          (is (= export (:ttl-output (o/export-snapshot fresh b))) "a second export is identical"))))))

(deftest malformed-tags-and-prefixes-are-refused-naming-them
  (h/with-context [ctx]
    (let [graph (new-graph ctx header)]
      (doseq [[label request expected]
              [["a language tag that is not BCP 47" {:uri "urn:a" :label "A" :description "x." :labels {"not a tag" "A"}} #"not a tag"]
               ["a comment tag that is not BCP 47" {:uri "urn:b" :label "B" :description "x." :comments {"en_GB" "B"}} #"en_GB"]]]
        (testing label
          (let [refused (o/create-concept! ctx graph request)]
            (is (= :cognitect.anomalies/incorrect (:cognitect.anomalies/category refused)))
            (is (re-find expected (pr-str refused))))))
      (doseq [[label prefixes expected]
              [["a prefix name Turtle cannot write" {"9shop" shop} #"9shop"]
               ["a namespace that is not an absolute IRI" {"shop" "example/shop#"} #"example/shop#"]
               ["a standard prefix declared with another namespace" {"skos" "http://example.org/skos#"} #"skos"]]]
        (testing label
          (let [refused (o/create-ontology! ctx (assoc header :name "Other" :prefixes prefixes))]
            (is (= :cognitect.anomalies/incorrect (:cognitect.anomalies/category refused)))
            (is (re-find expected (pr-str refused)))))))))

;; -----------------------------------------------------------------------------
;; Turtle
;; -----------------------------------------------------------------------------

(def ^:private prefixed-name #"([A-Za-z][A-Za-z0-9_.-]*):([A-Za-z0-9_](?:[A-Za-z0-9_.-]*[A-Za-z0-9_-])?)")
(def ^:private literal #"\"(?:[^\"\\\\]|\\\\.)*\"")

(defn- expand-terms
  "A Turtle statement line with every prefixed name outside literals and IRIs replaced by its full
   IRI, and `a` in the predicate position by rdf:type."
  [prefixes line]
  (let [lit (re-pattern (str "^" (.pattern ^java.util.regex.Pattern literal)))
        pname (re-pattern (str "^" (.pattern ^java.util.regex.Pattern prefixed-name)))
        text (loop [out "" rest line]
               (cond
                 (= "" rest) out
                 (re-find lit rest) (let [m (re-find lit rest)] (recur (str out m) (subs rest (count m))))
                 (re-find #"^<[^>]*>" rest) (let [m (re-find #"^<[^>]*>" rest)] (recur (str out m) (subs rest (count m))))
                 :else (let [[m p local] (re-find pname rest)]
                         (if (and m (contains? prefixes p))
                           (recur (str out "<" (prefixes p) local ">") (subs rest (count m)))
                           (recur (str out (subs rest 0 1)) (subs rest 1))))))]
    (str/replace-first text #"^(<[^>]*>) a " "$1 <http://www.w3.org/1999/02/22-rdf-syntax-ns#type> ")))

(deftest the-turtle-rendering-holds-the-same-statements
  (h/with-context [ctx]
    (let [graph (new-graph ctx header)
          _ (build! ctx graph)
          _ (h/ok! (o/update-concept! ctx graph (:concept-id (o/get-concept-by-uri ctx graph "shop:cart"))
                                      {:changes {:attributes {"Legacy Code" "LX-1" :size 3}}}))
          n-triples (:ttl-output (o/export-snapshot ctx graph))
          turtle (:turtle-output (o/export-turtle ctx graph))
          [declarations statements] ((juxt filter remove) #(str/starts-with? % "@prefix ") (remove str/blank? (str/split-lines turtle)))
          prefixes (into {} (map (fn [d] (let [[_ p ns] (re-find #"^@prefix ([A-Za-z][A-Za-z0-9_.-]*): <([^>]*)> \.$" d)] [p ns]))) declarations)]
      (is (= shop (prefixes "shop")) "the ontology's prefixes are declared")
      (is (every? some? (keys prefixes)) "every declaration is well formed")
      (is (= (set (str/split-lines n-triples)) (set (map #(expand-terms prefixes %) statements)))
          "expanded, the Turtle statements are exactly the N-Triples statements")
      (is (= (count (str/split-lines n-triples)) (count statements)) "one statement per line")
      (is (some #(str/includes? % "shop:wheel") statements) "names in a declared namespace are abbreviated")
      (testing "every abbreviation is one Turtle can write, and its prefix is declared"
        (doseq [statement statements
                :let [outside (str/replace (str/replace statement literal "\"\"") #"<[^>]*>" "<>")]
                [_ p] (re-seq #"(?:^|\s|\^\^)([A-Za-z][A-Za-z0-9_.-]*):" outside)]
          (is (contains? prefixes p) (str p " is declared, in " statement))))
      (is (some #(str/includes? % (str "<" base "~Legacy%20Code>")) statements)
          "a name whose local part Turtle cannot abbreviate stays a full IRI"))))
