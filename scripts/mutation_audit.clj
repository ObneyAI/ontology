(require '[clojure.test :as test]
         '[ai.obney.ontology.boundary-test :as boundary]
         '[ai.obney.ontology.mutation-test :as mutations]
         '[ai.obney.ontology.lifecycle-test :as lifecycle-tests]
         '[ai.obney.ontology.core.lifecycle :as lifecycle]
         '[ai.obney.ontology.rdf-test :as rdf-tests]
         '[ai.obney.ontology.search-test :as search-tests]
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
         '[ai.obney.ontology.core.entity-resolver :as entity-resolver])

(defn run-isolated [test-var replacements]
  (binding [test/*report-counters* (ref test/*initial-report-counters*)
            test/*test-out* (java.io.StringWriter.)]
    (with-redefs-fn replacements #(test/test-vars [test-var]))
    @test/*report-counters*))

(let [command-result commands/command-result
      merge-guards prepare-ns/merge-guards
      prepare lifecycle/prepare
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
               {:name :merge-keeps-one-guard :test #'prepare-tests/merged-guards-reject-exactly-when-any-input-would
                :replace {#'prepare-ns/merge-guards (fn [& guards] (merge-guards (first guards)))}}
               {:name :write-once-never-binds :test #'immutability-tests/a-write-once-value-is-set-once-and-never-changed
                :replace {#'constraints/write-once-violation (fn [& _] nil)}}
               {:name :checkpoint-moves-backwards :test #'index-tests/a-checkpoint-behind-the-current-one-is-a-conflict
                :replace {#'index-store/reject-backwards! (fn [& _] nil)}}]
      results (mapv (fn [{:keys [name test replace]}]
                      (let [control (run-isolated test {}) mutant (run-isolated test replace)]
                        {:mutation name :control control :mutant mutant
                         :detected (and (zero? (+ (:fail control) (:error control))) (pos? (:fail mutant)))})) mutants)]
  (doseq [result results] (prn result))
  (prn {:detected (count (filter :detected results)) :total (count results)})
  (shutdown-agents)
  (System/exit (if (every? :detected results) 0 1)))
