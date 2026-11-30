(ns ai.obney.ontology.immutability-test
  "Write-once fields and identity-stable classes, for every writer.
   Derived from WriteOnceProperties, IdentityStableClasses and DeclareClass."
  (:require [clojure.test :refer [deftest is testing]]
            [ai.obney.grain.event-store-v3.interface :as es]
            [ai.obney.ontology.grain :as grain]
            [ai.obney.ontology.core.projection :as projection]
            [ai.obney.ontology.interface :as o]
            [ai.obney.ontology.support :as h]))

(defn- category [result] (:cognitect.anomalies/category result))
(defn- rejected? [result] (some? (category result)))
(defn- thing [uri class & {:as fields}] (merge (assoc (h/concept uri) :entity-type class) fields))
(defn- add! [ctx graph uri class & {:as fields}] (h/ok! (o/create-concept! ctx graph (merge (thing uri class) fields))))
(defn- declare! [ctx graph class & {:as axioms}] (h/ok! (o/declare-class! ctx graph (merge {:class class} axioms))))
(defn- id [ctx graph uri] (:concept-id (o/get-concept-by-uri ctx graph uri)))
(defn- update! [ctx graph uri changes] (o/update-concept! ctx graph (id ctx graph uri) {:changes changes}))
(defn- attribute [ctx graph uri k] (get-in (o/get-concept-by-uri ctx graph uri) [:attributes k]))
(defn- commit! [ctx prepared]
  (es/append (:event-store ctx) {:tenant-id (:tenant-id ctx)
                                 :events (vec (:command-result/events prepared))
                                 :cas (:command-result/cas prepared)}))

(defn- unchanged?
  "Whether f is rejected and records nothing."
  [ctx f]
  (let [before (count (h/graph-events ctx))
        result (f)]
    (and (rejected? result) (= before (count (h/graph-events ctx))))))

(defn- archive
  "A museum archive. An accession's number and kind are fixed once recorded; a rare accession
   is an accession. A landmark keeps its identity; a monument is a landmark."
  [ctx]
  (let [graph (h/graph ctx)]
    (declare! ctx graph "Accession" :write-once [[:attributes :accession-number] [:entity-type]])
    (declare! ctx graph "RareAccession" :super-classes ["Accession"])
    (declare! ctx graph "Landmark" :identity-stable? true)
    (declare! ctx graph "Monument" :super-classes ["Landmark"])
    graph))

(deftest write-once-and-identity-stable-declarations-are-readable
  (h/with-context [ctx]
    (let [graph (archive ctx)
          classes (:classes (o/get-ontology ctx graph))]
      (is (= {:class "Accession" :super-classes [] :disjoint-with [] :equivalent-to [] :exactly-once []
              :write-once [[:attributes :accession-number] [:entity-type]] :identity-stable? false :uri-stable? false}
             (get classes "Accession")))
      (is (true? (get-in classes ["Landmark" :identity-stable?])))
      (is (= [] (get-in classes ["Monument" :write-once])) "declarations read back with defaults")
      (testing "a write-once field is a concept field or one attribute key"
        (doseq [path [[:uri] [:concept-id] [:attributes] [:label :x] [:attributes :a :b] []]]
          (is (= :cognitect.anomalies/incorrect
                 (category (o/declare-class! ctx graph {:class "Odd" :write-once [path]})))
              (pr-str path)))
        (is (some? (h/ok! (o/declare-class! ctx graph {:class "Odd" :write-once [[:label] [:attributes "k"]]})))
            "a valid declaration commits")))))

(deftest a-write-once-value-is-set-once-and-never-changed
  (h/with-context [ctx]
    (let [graph (archive ctx)]
      (add! ctx graph "urn:vase" "Accession" :attributes {:room "A"})
      (is (nil? (category (update! ctx graph "urn:vase" {:attributes {:room "A" :accession-number "1990.1"}})))
          "an instance without a value may gain one")
      (is (unchanged? ctx #(update! ctx graph "urn:vase" {:attributes {:room "A" :accession-number "1990.2"}})))
      (is (unchanged? ctx #(update! ctx graph "urn:vase" {:attributes {:room "B"}})) "removing it is a change")
      (is (nil? (category (update! ctx graph "urn:vase" {:attributes {:room "B" :accession-number "1990.1"}})))
          "other attributes may change")
      (is (nil? (category (update! ctx graph "urn:vase" {:label "Blue vase"}))) "other fields may change")
      (is (unchanged? ctx #(update! ctx graph "urn:vase" {:entity-type "Specimen"})) "a write-once class is fixed")
      (is (= "1990.1" (attribute ctx graph "urn:vase" :accession-number))))))

(deftest write-once-holds-for-every-writer
  (h/with-context [ctx]
    (let [graph (archive ctx)
          entry #(thing "urn:vase" "Accession" :attributes {:accession-number %})
          import! #(o/import-contribution! ctx graph (merge (dissoc (h/request ctx graph [%1]) :expected-revision) %2))]
      (add! ctx graph "urn:vase" "Accession" :attributes {:accession-number "1990.1"})
      (is (unchanged? ctx #(import! (entry "1990.9") {})) "an import that replaces it")
      (is (nil? (category (import! (entry "1990.9") {:on-existing :keep}))) "an import that keeps it")
      (is (rejected? (grain/prepare ctx [[:update-concept {:ontology-id graph :concept-id (id ctx graph "urn:vase")
                                                           :changes {:attributes {:accession-number "x"}}}]])))
      (h/ok! (o/rename-concept! ctx graph (id ctx graph "urn:vase") {:new-uri "urn:urn"}))
      (is (= "1990.1" (attribute ctx graph "urn:urn" :accession-number)) "a rename keeps the value")
      (add! ctx graph "urn:shard" "Note")
      (h/ok! (o/merge-concepts! ctx graph (id ctx graph "urn:shard") {:target-concept-id (id ctx graph "urn:urn")}))
      (is (= "1990.1" (attribute ctx graph "urn:urn" :accession-number)) "a merge into it keeps the value"))))

(deftest write-once-binds-subclass-instances-and-earlier-instances
  (h/with-context [ctx]
    (let [graph (h/graph ctx)]
      (add! ctx graph "urn:early" "Ledger" :attributes {:folio "12"})
      (declare! ctx graph "Ledger" :write-once [[:attributes :folio]])
      (declare! ctx graph "PrivateLedger" :super-classes ["Ledger"])
      (add! ctx graph "urn:private" "PrivateLedger" :attributes {:folio "3"})
      (is (unchanged? ctx #(update! ctx graph "urn:early" {:attributes {:folio "13"}}))
          "an instance that existed before the declaration")
      (is (unchanged? ctx #(update! ctx graph "urn:private" {:attributes {:folio "4"}})) "an instance of a subclass"))))

(deftest identity-stable-instances-cannot-be-renamed-merged-or-deleted
  (h/with-context [ctx]
    (let [graph (archive ctx)]
      (add! ctx graph "urn:tower" "Landmark")
      (add! ctx graph "urn:arch" "Monument")
      (add! ctx graph "urn:sketch" "Note")
      (is (unchanged? ctx #(o/rename-concept! ctx graph (id ctx graph "urn:tower") {:new-uri "urn:spire"})))
      (is (unchanged? ctx #(o/merge-concepts! ctx graph (id ctx graph "urn:tower") {:target-concept-id (id ctx graph "urn:sketch")})))
      (is (unchanged? ctx #(o/delete-concept! ctx graph (id ctx graph "urn:tower") {})))
      (is (unchanged? ctx #(o/delete-concept! ctx graph (id ctx graph "urn:arch") {})) "a subclass instance")
      (is (unchanged? ctx #(update! ctx graph "urn:tower" {:entity-type "Note"})) "its class cannot lose the rule")
      (is (nil? (category (update! ctx graph "urn:tower" {:entity-type "Monument"})))
          "it may move to a class whose instances are identity-stable")
      (is (nil? (category (o/merge-concepts! ctx graph (id ctx graph "urn:sketch") {:target-concept-id (id ctx graph "urn:tower")})))
          "merging another concept into it keeps its identity")
      (is (some? (o/get-concept-by-uri ctx graph "urn:tower"))))))

(deftest identity-stability-holds-for-every-writer
  (h/with-context [ctx]
    (let [graph (archive ctx)]
      (add! ctx graph "urn:tower" "Landmark")
      (is (rejected? (grain/prepare ctx [[:delete-concept {:ontology-id graph :concept-id (id ctx graph "urn:tower")}]])))
      (testing "a class declared identity-stable later protects its existing instances"
        (add! ctx graph "urn:bridge" "Crossing")
        (let [delete (grain/prepare ctx [[:delete-concept {:ontology-id graph :concept-id (id ctx graph "urn:bridge")}]])]
          (declare! ctx graph "Crossing" :identity-stable? true)
          (is (= :cognitect.anomalies/conflict (category (commit! ctx delete)))
              "a deletion prepared before the declaration conflicts with it"))
        (is (unchanged? ctx #(o/delete-concept! ctx graph (id ctx graph "urn:bridge") {})))))))

(deftest projections-cached-before-write-once-defaults-are-never-served
  (is (<= 3 projection/projection-generation)
      "every class declaration now reads back with :write-once and :identity-stable?"))
