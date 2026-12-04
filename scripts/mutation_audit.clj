(require '[clojure.test :as test]
         '[ai.obney.ontology.boundary-test :as boundary]
         '[ai.obney.ontology.mutation-test :as mutations]
         '[ai.obney.ontology.lifecycle-test :as lifecycle-tests]
         '[ai.obney.ontology.core.lifecycle :as lifecycle]
         '[ai.obney.ontology.rdf-test :as rdf-tests]
         '[ai.obney.ontology.search-test :as search-tests]
         '[ai.obney.ontology.search-filters-test :as filter-tests]
         '[ai.obney.ontology.bounded-reads-test :as bounded-tests]
         '[ai.obney.ontology.core.operations :as operations]
         '[ai.obney.ontology.footprint-test :as footprint-tests]
         '[ai.obney.ontology.prepare-test :as prepare-tests]
         '[ai.obney.ontology.immutability-test :as immutability-tests]
         '[ai.obney.ontology.index-changes-more-test :as index-tests]
         '[ai.obney.ontology.core.footprint :as footprint]
         '[ai.obney.ontology.core.prepare :as prepare-ns]
         '[ai.obney.ontology.core.constraints :as constraints]
         '[ai.obney.ontology.index-store :as index-store]
         '[ai.obney.ontology.core.commands :as commands]
         '[ai.obney.ontology.core.state :as state]
         '[ai.obney.ontology.core.rdf :as rdf]
         '[ai.obney.ontology.core.entity-resolver :as entity-resolver]
         '[ai.obney.ontology.core.lossless :as lossless]
         '[ai.obney.ontology.core.tagged :as tagged]
         '[ai.obney.ontology.lossless-export-test :as lossless-tests]
         '[ai.obney.ontology.rich-export-test :as rich-tests]
         '[ai.obney.ontology.rich-export-edges-test :as rich-edge-tests]
         '[clojure.string :as str])

(defn run-isolated [test-var replacements]
  (binding [test/*report-counters* (ref test/*initial-report-counters*)
            test/*test-out* (java.io.StringWriter.)]
    (with-redefs-fn replacements #(test/test-vars [test-var]))
    @test/*report-counters*))

(let [command-result commands/command-result
      merge-guards prepare-ns/merge-guards
      prepare lifecycle/prepare
      name->iri lossless/name->iri
      related-filter @#'operations/related-filter
      class-acceptor @#'operations/class-acceptor
      attribute-lookup @#'operations/attribute-lookup
      get-relationships operations/get-relationships
      mutants [{:name :discard-lifecycle-rdf-changes
                :test #'lifecycle-tests/imported-identities-rdf-and-schema-survive-edits
                :replace {#'lifecycle/prepare
                          (fn [& args] (assoc-in (apply prepare args) [:body :changes :rdf-triples]
                                                 {:additions [] :removals []}))}}
               {:name :lose-merged-alternate-labels
                :test #'lifecycle-tests/merge-keeps-target-data-and-deduplicates-logical-edges
                :replace {#'lifecycle/prepare
                          (fn [& args] (update-in (apply prepare args) [:body :changes :concepts :upserts]
                                                  update-vals #(dissoc % :alt-labels)))}}
               {:name :skip-graph-validation :test #'boundary/manual-hierarchy-maintains-inverses-and-rejects-cycles
                :replace {#'commands/validate-graph! (fn [s & _] s)}}
               {:name :drop-relationship-views :test #'boundary/declared-inverse-produces-reverse-predicate
                :replace {#'state/relationships (fn [_ _] [])}}
               {:name :ignore-request-payload :test #'mutations/every-mutation-retries-original-result-after-graph-advances
                :replace {#'commands/digest (constantly "constant")}}
               {:name :ignore-rdf-validity :test #'rdf-tests/raw-triple-contributions-are-validated-before-commit
                :replace {#'rdf/validate-triples! identity}}
               {:name :compare-invalid-vectors :test #'search-tests/unusable-vectors-do-not-participate-in-ranking
                :replace {#'entity-resolver/cosine-similarity (fn [& _] 1.0)}}
               {:name :remove-append-cas :test #'boundary/competing-contributions-check-revision-at-append
                :replace {#'commands/command-result (fn [& args] (dissoc (apply command-result args) :command-result/cas))}}
               {:name :footprint-covers-nothing :test #'footprint-tests/overlapping-writes-conflict
                :replace {#'footprint/overlaps? (fn [& _] false)}}
               {:name :exclusion-keeps-everything
                :test #'filter-tests/excluded-classes-remove-instances-of-those-classes-and-their-subclasses
                :replace {#'operations/class-acceptor (fn [s selection] (class-acceptor s (dissoc selection :exclude-classes)))}}
               {:name :related-requirement-ignored
                :test #'filter-tests/a-relationship-requirement-keeps-candidates-with-such-a-relationship-in-the-direction-named
                :replace {#'operations/related-filter (fn [_ _ _ concepts] concepts)}}
               {:name :related-direction-flipped
                :test #'filter-tests/a-relationship-requirement-keeps-candidates-with-such-a-relationship-in-the-direction-named
                :replace {#'operations/related-filter
                          (fn [ctx oid related concepts]
                            (related-filter ctx oid (mapv #(update % :direction {:outgoing :incoming :incoming :outgoing}) related) concepts))}}
               {:name :related-far-end-ignored
                :test #'filter-tests/a-relationship-requirement-may-name-the-concepts-at-the-other-end
                :replace {#'operations/related-filter
                          (fn [ctx oid related concepts] (related-filter ctx oid (mapv #(dissoc % :concepts) related) concepts))}}
               {:name :related-sub-properties-not-followed
                :test #'filter-tests/a-relationship-requirement-keeps-candidates-with-such-a-relationship-in-the-direction-named
                :replace {#'constraints/refinements (fn [_ _ _] #{})}}
               {:name :related-any-of-becomes-first-only
                :test #'filter-tests/a-relationship-requirement-may-name-several-properties-any-of-which-counts
                :replace {#'operations/related-filter
                          (fn [ctx oid related concepts]
                            (related-filter ctx oid (mapv #(cond-> % (:properties %) (update :properties (comp vector first))) related) concepts))}}
               {:name :related-any-of-becomes-all-of
                :test #'filter-tests/a-relationship-requirement-may-name-several-properties-any-of-which-counts
                :replace {#'operations/related-filter
                          (fn [ctx oid related concepts]
                            (related-filter ctx oid (into [] (mapcat (fn [r] (if (:properties r)
                                                                              (map #(-> r (dissoc :properties) (assoc :property %)) (:properties r))
                                                                              [r])))
                                                          related)
                                            concepts))}}
               {:name :related-reads-once-per-property
                :test #'bounded-tests/a-filtered-search-checks-the-store-the-same-number-of-times-on-a-graph-ten-times-larger
                :replace {#'operations/related-filter
                          (fn [ctx oid related concepts]
                            (doseq [r related p (or (:properties r) [(:property r)])]
                              (get-relationships ctx oid {:property p :concepts ["urn:fixture:t0"] :direction (:direction r)}))
                            (related-filter ctx oid related concepts))}}
               {:name :attribute-requirement-ignored
                :test #'filter-tests/an-attribute-requirement-keeps-candidates-whose-value-at-the-path-is-allowed
                :replace {#'operations/attributes-filter (fn [_ concepts] concepts)}}
               {:name :absent-attribute-never-matches
                :test #'filter-tests/an-attribute-requirement-keeps-candidates-whose-value-at-the-path-is-allowed
                :replace {#'operations/attribute-lookup
                          (fn [attributes path] (let [v (attribute-lookup attributes path)] (if (nil? v) ::absent v)))}}
               {:name :unknown-filter-names-accepted
                :test #'filter-tests/every-invalid-filter-is-rejected-by-name
                :replace {#'operations/validate-search-filters! (fn [& _] nil)}}
               {:name :related-reads-once-per-candidate
                :test #'bounded-tests/a-filtered-search-checks-the-store-the-same-number-of-times-on-a-graph-ten-times-larger
                :replace {#'operations/related-filter
                          (fn [ctx oid related concepts]
                            (doseq [c (take 3000 concepts)] (get-relationships ctx oid {:property (:property (first related)) :concepts [(:uri c)] :direction :incoming}))
                            (related-filter ctx oid related concepts))}}
               {:name :merge-keeps-one-guard :test #'prepare-tests/merged-guards-reject-exactly-when-any-input-would
                :replace {#'prepare-ns/merge-guards (fn [& guards] (merge-guards (first guards)))}}
               {:name :write-once-never-binds :test #'immutability-tests/a-write-once-value-is-set-once-and-never-changed
                :replace {#'constraints/write-once-violation (fn [& _] nil)}}
               {:name :checkpoint-moves-backwards :test #'index-tests/a-checkpoint-behind-the-current-one-is-a-conflict
                :replace {#'index-store/reject-backwards! (fn [& _] nil)}}
               {:name :raw-statements-written-plain
                :test #'lossless-tests/statements-the-library-did-not-understand-return-as-they-were
                :replace {#'lossless/consumable-raw? (fn [& _] false)}}
               {:name :declared-prefixes-ignored
                :test #'rich-tests/a-compact-name-is-written-in-the-namespace-its-prefix-declares
                :replace {#'lossless/name->iri (fn [env value] (name->iri (assoc env :declared {}) value))}}
               {:name :language-tags-unchecked
                :test #'rich-tests/malformed-tags-and-prefixes-are-refused-naming-them
                :replace {#'tagged/check-concept! (fn [_] nil)}}
               {:name :names-at-one-iri-merge
                :test #'rich-edge-tests/two-names-written-at-one-iri-are-refused-by-name
                :replace {#'lossless/check-distinct-iris! (fn [& _] nil)}}
               {:name :turtle-abbreviates-any-local-part
                :test #'rich-tests/the-turtle-rendering-holds-the-same-statements
                :replace {#'lossless/abbreviate
                          (fn [candidates iri]
                            (some (fn [[prefix ns]]
                                    (when (str/starts-with? iri ns)
                                      [prefix (str prefix ":" (subs iri (count ns)))]))
                                  candidates))}}]
      results (mapv (fn [{:keys [name test replace]}]
                      (let [control (run-isolated test {}) mutant (run-isolated test replace)]
                        {:mutation name :control control :mutant mutant
                         :detected (and (zero? (+ (:fail control) (:error control))) (pos? (:fail mutant)))})) mutants)]
  (doseq [result results] (prn result))
  (prn {:detected (count (filter :detected results)) :total (count results)})
  (shutdown-agents)
  (System/exit (if (every? :detected results) 0 1)))
