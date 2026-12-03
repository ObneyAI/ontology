(ns ai.obney.ontology.import-options-test
  "Import conflict options, the conflict report and redirects to surviving concepts.
   Derived from ImportConflictOptions."
  (:require [clojure.test :refer [deftest is testing]]
            [ai.obney.ontology.interface :as o]
            [ai.obney.ontology.support :as h]))

(defn- category [result] (:cognitect.anomalies/category result))

(defn- import! [ctx graph concepts & {:as options}]
  (o/import-contribution! ctx graph (merge (dissoc (h/request ctx graph concepts) :expected-revision) options)))

(defn- label [ctx graph uri] (:label (o/get-concept-by-uri ctx graph uri)))

(defn- deletion-of
  "The identifier of the event that deleted the concept identified by `concept-id`."
  [ctx concept-id]
  (:event/id (first (filter #(and (= :ontology/concept-deleted (:event/type %))
                                  (= concept-id (get-in % [:result :concept-id])))
                            (h/graph-events ctx)))))

(defn- humanised [ctx graph]
  (h/ok! (import! ctx graph [(assoc (h/concept "urn:a") :label "Imported")]))
  (h/ok! (o/update-concept! ctx graph (:concept-id (o/get-concept-by-uri ctx graph "urn:a")) {:changes {:label "Human"}})))

(deftest replacing-is-the-default-and-every-conflict-is-reported
  (h/with-context [ctx]
    (let [graph (h/graph ctx)]
      (humanised ctx graph)
      (let [result (h/ok! (import! ctx graph [(assoc (h/concept "urn:a") :label "Imported")]))]
        (is (= "Imported" (label ctx graph "urn:a")) "today's behaviour: the import replaces the stored value")
        (is (some #{{:uri "urn:a" :field :label :stored "Human" :incoming "Imported"}} (:conflicts result)))))))

(deftest keeping-keeps-stored-values-and-fills-empty-fields
  (h/with-context [ctx]
    (let [graph (h/graph ctx)]
      (humanised ctx graph)
      (let [result (h/ok! (import! ctx graph [(assoc (h/concept "urn:a") :label "Imported" :indicators ["green"])]
                                   :on-existing :keep))]
        (is (= "Human" (label ctx graph "urn:a")))
        (is (= ["green"] (:indicators (o/get-concept-by-uri ctx graph "urn:a"))) "a field with no stored value is filled")
        (is (some #{{:uri "urn:a" :field :label :stored "Human" :incoming "Imported"}} (:conflicts result)))))))

(deftest failing-rejects-the-import-and-records-nothing
  (h/with-context [ctx]
    (let [graph (h/graph ctx)]
      (humanised ctx graph)
      (let [before (count (h/graph-events ctx))
            result (import! ctx graph [(assoc (h/concept "urn:a") :label "Imported") (h/concept "urn:new")]
                            :on-existing :fail)]
        (is (= :cognitect.anomalies/conflict (category result)))
        (is (re-find #"urn:a" (str (:cognitect.anomalies/message result))))
        (is (some #{{:uri "urn:a" :field :label :stored "Human" :incoming "Imported"}} (:conflicts result))
            "a failed import reports its conflicts the same way")
        (is (= "Human" (label ctx graph "urn:a")))
        (is (nil? (o/get-concept-by-uri ctx graph "urn:new")))
        (is (= before (count (h/graph-events ctx))))))))

(deftest deleted-uris-are-recreated-by-default-or-skipped-and-always-reported
  (h/with-context [ctx]
    (let [graph (h/graph ctx)]
      (h/ok! (import! ctx graph [(h/concept "urn:gone") (h/concept "urn:also-gone")]))
      (let [gone (o/get-concept-by-uri ctx graph "urn:gone")
            also (o/get-concept-by-uri ctx graph "urn:also-gone")]
        (h/ok! (o/delete-concept! ctx graph (:concept-id gone) {}))
        (h/ok! (o/delete-concept! ctx graph (:concept-id also) {}))
        (testing "recreate, the default"
          (let [result (h/ok! (import! ctx graph [(h/concept "urn:gone")]))
                recreated (o/get-concept-by-uri ctx graph "urn:gone")]
            (is (some? recreated))
            (is (not= (:concept-id gone) (:concept-id recreated)) "a recreated URI has a fresh identity")
            (is (some #{{:uri "urn:gone" :deleted-by (deletion-of ctx (:concept-id gone))}} (:deleted result)))))
        (testing "skip"
          (let [result (h/ok! (import! ctx graph [(h/concept "urn:also-gone")] :on-deleted :skip))]
            (is (nil? (o/get-concept-by-uri ctx graph "urn:also-gone")))
            (is (some #{{:uri "urn:also-gone" :deleted-by (deletion-of ctx (:concept-id also))}} (:deleted result)))))))))

(deftest renamed-and-merged-uris-land-on-the-surviving-concept
  (h/with-context [ctx]
    (let [graph (h/graph ctx)]
      (h/ok! (import! ctx graph [(h/concept "urn:old") (h/concept "urn:m1") (h/concept "urn:m2")]))
      (h/ok! (o/rename-concept! ctx graph (:concept-id (o/get-concept-by-uri ctx graph "urn:old")) {:new-uri "urn:new"}))
      (h/ok! (o/merge-concepts! ctx graph (:concept-id (o/get-concept-by-uri ctx graph "urn:m1"))
                                {:target-concept-id (:concept-id (o/get-concept-by-uri ctx graph "urn:m2"))}))
      (let [result (h/ok! (import! ctx graph [(assoc (h/concept "urn:old") :label "Old again")
                                              (assoc (h/concept "urn:m1") :label "M1 again")]))]
        (is (nil? (o/get-concept-by-uri ctx graph "urn:old")) "no duplicate at the renamed URI")
        (is (nil? (o/get-concept-by-uri ctx graph "urn:m1")) "no duplicate at the merged URI")
        (is (= "Old again" (label ctx graph "urn:new")))
        (is (= "M1 again" (label ctx graph "urn:m2")))
        (is (some #{{:uri "urn:old" :survivor "urn:new"}} (:redirected result)))
        (is (some #{{:uri "urn:m1" :survivor "urn:m2"}} (:redirected result))))
      (testing "a live concept holding the URI again wins over the redirect"
        (h/ok! (o/create-concept! ctx graph (assoc (h/concept "urn:old") :label "Fresh")))
        (h/ok! (import! ctx graph [(assoc (h/concept "urn:old") :label "Fresh import")]))
        (is (= "Fresh import" (label ctx graph "urn:old")))
        (is (= "Old again" (label ctx graph "urn:new")))))))

(deftest relationship-metadata-is-one-field
  (h/with-context [ctx]
    (let [graph (h/graph ctx)
          link (fn [metadata] [{:subject "urn:x" :predicate "skos:related" :object "urn:y" :metadata metadata}])
          concepts [(h/concept "urn:x") (h/concept "urn:y")]
          stored-metadata #(:metadata (first (filter (fn [r] (and (= "urn:x" (:source-uri r)) (= "urn:y" (:target-uri r))))
                                                      (o/get-relationships ctx graph))))]
      (h/ok! (o/import-contribution! ctx graph (assoc (dissoc (h/request ctx graph concepts) :expected-revision) :relationships (link {:weight 1}))))
      (let [kept (h/ok! (o/import-contribution! ctx graph (assoc (dissoc (h/request ctx graph concepts) :expected-revision)
                                                                 :relationships (link {:weight 2}) :on-existing :keep)))]
        (is (= {:weight 1} (stored-metadata)))
        (is (some #(and (= :metadata (:field %)) (= {:weight 1} (:stored %)) (= {:weight 2} (:incoming %))) (:conflicts kept))))
      (h/ok! (o/import-contribution! ctx graph (assoc (dissoc (h/request ctx graph concepts) :expected-revision) :relationships (link {:weight 3}))))
      (is (= {:weight 3} (stored-metadata)) "replacing is the default")
      (let [dropped (h/ok! (o/import-contribution! ctx graph (assoc (dissoc (h/request ctx graph concepts) :expected-revision)
                                                                    :relationships (link nil))))]
        (is (nil? (stored-metadata)) "today's behaviour: replacing with an entry that has no metadata removes it")
        (is (some #(and (= :metadata (:field %)) (= {:weight 3} (:stored %)) (nil? (:incoming %))) (:conflicts dropped)))))))

(deftest unknown-option-values-are-rejected
  (h/with-context [ctx]
    (let [graph (h/graph ctx)]
      (is (nil? (category (import! ctx graph [(h/concept "urn:ok")] :on-existing :replace :on-deleted :recreate)))
          "the options themselves are supported")
      (is (= :cognitect.anomalies/incorrect (category (import! ctx graph [(h/concept "urn:z")] :on-existing :maybe))))
      (is (= :cognitect.anomalies/incorrect (category (import! ctx graph [(h/concept "urn:z")] :on-deleted :maybe))))
      (is (nil? (o/get-concept-by-uri ctx graph "urn:z"))))))

(deftest redirects-follow-the-survivor-never-a-later-holder-of-a-passed-uri
  (h/with-context [ctx]
    (let [graph (h/graph ctx)
          id (fn [uri] (:concept-id (o/get-concept-by-uri ctx graph uri)))]
      (h/add! ctx graph "urn:a")
      (h/ok! (o/rename-concept! ctx graph (id "urn:a") {:new-uri "urn:b"}))
      (h/ok! (o/rename-concept! ctx graph (id "urn:b") {:new-uri "urn:c"}))
      (h/ok! (o/create-concept! ctx graph (assoc (h/concept "urn:b") :label "Later holder")))
      (let [result (h/ok! (import! ctx graph [(assoc (h/concept "urn:a") :label "A again")]))]
        (is (nil? (o/get-concept-by-uri ctx graph "urn:a")))
        (is (= "A again" (label ctx graph "urn:c")) "the way follows the survivor's own renames")
        (is (= "Later holder" (label ctx graph "urn:b")) "a later concept at a passed URI is untouched")
        (is (some #{{:uri "urn:a" :survivor "urn:c"}} (:redirected result)))))))

(deftest a-uri-whose-survivor-was-deleted-counts-as-deleted
  (h/with-context [ctx]
    (let [graph (h/graph ctx)
          id (fn [uri] (:concept-id (o/get-concept-by-uri ctx graph uri)))]
      (h/add! ctx graph "urn:m1")
      (h/add! ctx graph "urn:m2")
      (let [m1 (id "urn:m1") m2 (id "urn:m2")]
        (h/ok! (o/merge-concepts! ctx graph m1 {:target-concept-id m2}))
        (h/ok! (o/delete-concept! ctx graph m2 {}))
        (testing "skip"
          (let [result (h/ok! (import! ctx graph [(h/concept "urn:m1")] :on-deleted :skip))]
            (is (nil? (o/get-concept-by-uri ctx graph "urn:m1")))
            (is (some #{{:uri "urn:m1" :deleted-by (deletion-of ctx m2)}} (:deleted result)))
            (is (empty? (:redirected result)))))
        (testing "recreate"
          (let [result (h/ok! (import! ctx graph [(h/concept "urn:m1")]))]
            (is (not (#{m1 m2} (id "urn:m1"))) "the recreated URI has a fresh identity")
            (is (some #{{:uri "urn:m1" :deleted-by (deletion-of ctx m2)}} (:deleted result)))))))))

(deftest redirects-and-skips-apply-wherever-the-import-names-a-uri
  (h/with-context [ctx]
    (let [graph (h/graph ctx)
          id (fn [uri] (:concept-id (o/get-concept-by-uri ctx graph uri)))
          linked? (fn [a b] (some #(and (= a (:source-uri %)) (= b (:target-uri %))) (o/get-relationships ctx graph)))]
      (h/add! ctx graph "urn:old")
      (h/add! ctx graph "urn:gone")
      (h/ok! (o/rename-concept! ctx graph (id "urn:old") {:new-uri "urn:new"}))
      (h/ok! (o/delete-concept! ctx graph (id "urn:gone") {}))
      (h/ok! (o/import-contribution!
               ctx graph
               (assoc (dissoc (h/request ctx graph [(assoc (h/concept "urn:child") :broader ["urn:old" "urn:gone"])
                                                    (h/concept "urn:gone")])
                              :expected-revision)
                      :on-deleted :skip
                      :relationships [{:subject "urn:old" :predicate "skos:related" :object "urn:child"}
                                      {:subject "urn:child" :predicate "skos:related" :object "urn:gone"}])))
      (is (nil? (o/get-concept-by-uri ctx graph "urn:old")))
      (is (nil? (o/get-concept-by-uri ctx graph "urn:gone")))
      (is (= ["urn:new"] (vec (:broader (o/get-concept-by-uri ctx graph "urn:child"))))
          "a parent link to a renamed URI leads to the survivor; one to a skipped URI is skipped")
      (is (linked? "urn:new" "urn:child") "a relationship naming a renamed URI leads to the survivor")
      (is (not-any? #(some #{"urn:gone"} ((juxt :source-uri :target-uri) %)) (o/get-relationships ctx graph))
          "a relationship naming a skipped URI is skipped"))))
