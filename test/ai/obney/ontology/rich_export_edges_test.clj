(ns ai.obney.ontology.rich-export-edges-test
  "The corners of tagged text, annotations, prefixes and the Turtle rendering: names that do not
   read back from their IRIs, annotations that share a statement with a relationship, statements the
   library holds without understanding, and every write path checking its fields. Derived from
   LosslessExport and TaggedTextAndPrefixesAreChecked."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [ai.obney.ontology.grain :as grain]
            [ai.obney.ontology.interface :as o]
            [ai.obney.ontology.support :as h]))

(def ^:private base "http://example.org/w/")
(def ^:private rdfs "http://www.w3.org/2000/01/rdf-schema#")

(defn- import! [ctx graph text]
  (o/import-rdf! ctx graph {:content text :contribution-id (random-uuid)
                            :source {:source-id (random-uuid) :content-hash "export"}}))

(def ^:private fields [:uri :label :labels :comments :see-also :is-defined-by])

(defn- round-trips?
  "Whether an export of the graph builds returns, imported into a fresh ontology with the same header,
   as the same concepts and relationships and exports again identically."
  [header build!]
  (h/with-context [a]
    (let [graph (:ontology-id (h/ok! (o/create-ontology! a header)))
          _ (build! a graph)
          export (:ttl-output (h/ok! (o/export-snapshot a graph)))
          view (fn [ctx g] {:concepts (set (map #(select-keys % fields) (o/get-concepts ctx {:ontology-id g})))
                            :edges (set (map (juxt :source-uri :predicate :target-uri) (o/get-relationships ctx g)))})]
      (h/with-context [b]
        (let [graph-b (:ontology-id (h/ok! (o/create-ontology! b header)))]
          (h/ok! (import! b graph-b export))
          (and (= (view a graph) (view b graph-b))
               (= export (:ttl-output (o/export-snapshot b graph-b)))
               (= (:triple-count (o/export-snapshot a graph)) (:triple-count (o/export-turtle a graph)))))))))

(defn- concept! [ctx graph uri more]
  (h/ok! (o/create-concept! ctx graph (merge {:uri uri :label uri :description "d."} more))))

(deftest names-that-do-not-read-back-from-their-iris-keep-their-exact-form
  (testing "overlapping namespaces: the longest matches, and the exact name is still written"
    (is (round-trips? {:name "W" :base-uri base :prefixes {"shop" "http://e/shop#" "shop2" "http://e/shop#x"}}
                      (fn [ctx g]
                        (doseq [uri ["shop:xy" "shop:wheel" "shop2:q" "shop:x"]] (concept! ctx g uri {}))
                        (h/ok! (o/register-predicate! ctx g {:predicate "shop:xp" :policy {}}))
                        (h/ok! (o/create-relationship! ctx {:source-ontology-id g :source-uri "shop:xy" :target-ontology-id g
                                                            :target-uri "shop2:q" :predicate "shop:xp"}))))))
  (testing "see-also and is-defined-by names that are bare, unsorted, repeated or overlapped"
    (is (round-trips? {:name "W" :base-uri base :prefixes {"shop" "http://e/shop#" "shop2" "http://e/shop#x"}}
                      (fn [ctx g]
                        (concept! ctx g "urn:c" {:see-also ["urn:z" "foo" "shop:xy" "urn:a" "urn:z"] :is-defined-by "foo"})
                        (concept! ctx g "urn:d" {:see-also ["shop:xy" "shop2:y"] :is-defined-by "http://e/shop#xy"})))))
  (testing "absolute IRIs and local parts Turtle cannot abbreviate, with a prefix named like a scheme"
    (is (round-trips? {:name "W" :base-uri base :prefixes {"shop" "http://e/shop#" "http" "http://h/"}}
                      (fn [ctx g]
                        (concept! ctx g "http://e/shop#wheel" {})
                        (concept! ctx g "http://x.org/y" {:see-also ["http://x.org/y" "http://h/q"]})
                        (concept! ctx g "shop:a-" {})
                        (concept! ctx g "shop:1.2" {}))))))

(deftest an-annotation-that-is-also-a-relationship-statement-is-kept-apart-from-it
  (let [build (fn [annotate?]
                (fn [ctx g]
                  (h/ok! (o/register-predicate! ctx g {:predicate "rdfs:seeAlso" :policy {}}))
                  (h/ok! (o/register-predicate! ctx g {:predicate "rdfs:isDefinedBy" :policy {}}))
                  (concept! ctx g "urn:a" (when annotate? {:see-also ["urn:b"] :is-defined-by "urn:b"}))
                  (concept! ctx g "urn:b" {})
                  (doseq [p ["rdfs:seeAlso" "rdfs:isDefinedBy"]]
                    (h/ok! (o/create-relationship! ctx {:source-ontology-id g :source-uri "urn:a" :target-ontology-id g
                                                        :target-uri "urn:b" :predicate p})))))]
    (is (round-trips? {:name "W" :base-uri base} (build true)) "both the annotation and the relationship return")
    (is (round-trips? {:name "W" :base-uri base} (build false)) "a relationship alone does not become an annotation")))

(deftest statements-the-library-holds-without-understanding-stay-statements
  (is (round-trips?
       {:name "W" :base-uri base}
       (fn [ctx g]
         (concept! ctx g "urn:a" {})
         (h/ok! (o/import-contribution!
                 ctx g {:contribution-id (random-uuid) :source {:source-id (random-uuid) :content-hash "x"} :concepts []
                        :rdf-triples [{:subject "urn:a" :predicate (str rdfs "seeAlso") :object-uri "urn:z"}
                                      {:subject "urn:a" :predicate (str rdfs "isDefinedBy") :object-uri "urn:q"}
                                      {:subject "urn:a" :predicate (str rdfs "comment") :literal "hi" :language "en"}
                                      {:subject "urn:a" :predicate (str rdfs "comment") :literal "plain"}
                                      {:subject "urn:a" :predicate "http://www.w3.org/2004/02/skos/core#prefLabel" :literal "Rue" :language "fr"}
                                      {:subject base :predicate "http://purl.org/dc/terms/creator" :literal "me"}
                                      {:subject base :predicate "http://www.w3.org/2002/07/owl#versionInfo" :literal "9"}
                                      {:subject base :predicate "urn:ai.obney.ontology:prefix:zz" :object-uri "http://zz/"}]})))))
  (h/with-context [ctx]
    (let [graph (:ontology-id (h/ok! (o/create-ontology! ctx {:name "W" :base-uri base})))]
      (concept! ctx graph "urn:a" {})
      (h/ok! (o/import-contribution!
              ctx graph {:contribution-id (random-uuid) :source {:source-id (random-uuid) :content-hash "x"} :concepts []
                         :rdf-triples [{:subject "urn:a" :predicate (str rdfs "seeAlso") :object-uri "urn:z"}]}))
      (is (nil? (:see-also (o/get-concept-by-uri ctx graph "urn:a"))) "the statement is not a field"))))

(deftest header-values-read-back-as-the-same-text
  (is (round-trips? {:name "W" :base-uri base :version "1" :license "Note: see below" :creator "mailto:a@b.c"
                     :prefixes {"dcterms" "http://purl.org/dc/terms/" "skos" "http://www.w3.org/2004/02/skos/core#"}}
                    (fn [ctx g] (concept! ctx g "dcterms:x" {:labels {"en" "X" "EN" "x"}}))))
  (h/with-context [ctx]
    (let [graph (:ontology-id (h/ok! (o/create-ontology! ctx {:name "W" :base-uri base :license "Note: see below" :creator "mailto:a@b.c"})))
          lines (set (str/split-lines (:ttl-output (o/export-snapshot ctx graph))))]
      (is (contains? lines (str "<" base "> <http://purl.org/dc/terms/license> \"Note: see below\" .")) "text with a colon stays text")
      (is (contains? lines (str "<" base "> <http://purl.org/dc/terms/creator> <mailto:a@b.c> .")) "an absolute IRI is an IRI"))))

(deftest two-names-written-at-one-iri-are-refused-by-name
  (h/with-context [ctx]
    (let [graph (:ontology-id (h/ok! (o/create-ontology! ctx {:name "W" :base-uri base
                                                              :prefixes {"shop" "http://e/shop#" "shop2" "http://e/shop#x"}})))]
      (concept! ctx graph "shop:xy" {})
      (concept! ctx graph "shop2:y" {})
      (doseq [export [(o/export-snapshot ctx graph) (o/export-turtle ctx graph)]]
        (is (= :cognitect.anomalies/incorrect (:cognitect.anomalies/category export)))
        (is (re-find #"shop2:y" (pr-str export)))
        (is (re-find #"shop:xy" (pr-str export)))))))

(deftest every-write-path-checks-the-new-fields
  (h/with-context [ctx]
    (let [graph (:ontology-id (h/ok! (o/create-ontology! ctx {:name "W" :base-uri base})))
          id (:concept-id (concept! ctx graph "urn:a" {}))
          refused? (fn [result pattern] (and (= :cognitect.anomalies/incorrect (:cognitect.anomalies/category result))
                                              (boolean (re-find pattern (pr-str result)))))
          entry {:uri "urn:z" :label "Z" :description "d."}]
      (is (refused? (o/update-concept! ctx graph id {:changes {:labels {"bad tag" "x"}}}) #"bad tag") "an update")
      (is (refused? (o/update-concept! ctx graph id {:changes {:comments {"en" "  "}}}) #"nonblank") "a blank comment")
      (is (refused? (o/update-concept! ctx graph id {:changes {:see-also ["has space"]}}) #"has space") "a see-also that is not an IRI")
      (is (refused? (o/update-concept! ctx graph id {:changes {:is-defined-by " "}}) #"nonblank") "a blank is-defined-by")
      (is (refused? (o/import-contribution! ctx graph {:contribution-id (random-uuid) :source {:source-id (random-uuid) :content-hash "x"}
                                                       :concepts [(assoc entry :labels {"toolongtag1" "x"})]})
                    #"toolongtag1") "a contribution")
      (is (refused? (o/update-ontology! ctx graph {:prefixes {"rdf" "http://example.org/rdf#"}}) #"rdf") "a standard prefix with another namespace")
      (is (refused? (o/update-ontology! ctx graph {:prefixes {"ends." "http://e/"}}) #"ends\.") "a prefix ending in a dot")
      (is (refused? (o/update-ontology! ctx graph {:license " "}) #"license") "a blank license")
      (is (:ontology-id (o/update-ontology! ctx graph {:prefixes {"rdf" "http://www.w3.org/1999/02/22-rdf-syntax-ns#"}}))
          "a standard prefix with its own namespace is accepted")
      (testing "a prepared batch checks them too"
        (is (refused? (grain/prepare ctx [[:update-concept {:ontology-id graph :concept-id id :changes {:labels {"x_y" "x"}}}]]) #"x_y"))
        (is (refused? (grain/prepare ctx [[:update-ontology {:ontology-id graph :prefixes {"9a" "http://e/"}}]]) #"9a"))
        (is (refused? (grain/prepare ctx [[:create-ontology {:name "P" :prefixes {"p" "relative"}}]]) #"relative"))
        (let [prepared (grain/prepare ctx [[:create-concept {:ontology-id graph :uri "urn:ok" :label "Ok" :description "d."
                                                           :labels {"fr" "Bien"} :see-also ["urn:x"] :is-defined-by "urn:y"}]
                                           [:update-ontology {:ontology-id graph :version "3" :creator "Me"}]])]
          (is (not (h/anomaly? prepared)) "valid fields are accepted"))))))

(deftest turtle-of-a-past-revision-holds-that-revisions-statements
  (h/with-context [ctx]
    (let [graph (:ontology-id (h/ok! (o/create-ontology! ctx {:name "W" :base-uri base :prefixes {"p" "http://e/p#"}})))
          _ (concept! ctx graph "p:one" {})
          first-revision (o/get-revision ctx graph)
          _ (concept! ctx graph "p:two" {})
          then (o/export-turtle ctx graph first-revision)
          now (o/export-turtle ctx graph)]
      (is (= first-revision (:revision then)))
      (is (str/includes? (:turtle-output then) "p:one a skos:Concept"))
      (is (not (str/includes? (:turtle-output then) "p:two")))
      (is (str/includes? (:turtle-output now) "p:two a skos:Concept"))
      (is (= (:triple-count then) (:triple-count (o/export-snapshot ctx graph first-revision)))))))
