(ns ai.obney.ontology.schema-implications-more-test
  "Edges of the implying rules applied on read: selection validation, directions, reads that
   cross ontologies, and the work a concept read does. Derived from SchemaImplicationsAppliedOnRead."
  (:require [clojure.test :refer [deftest is testing]]
            [ai.obney.ontology.interface :as o]
            [ai.obney.ontology.core.state :as state]
            [ai.obney.ontology.support :as h]))

(defn- category [result] (:cognitect.anomalies/category result))
(defn- thing [uri class] (assoc (h/concept uri) :entity-type class))
(defn- add! [ctx graph uri class] (h/ok! (o/create-concept! ctx graph (thing uri class))))
(defn- link! [ctx from subject predicate to object]
  (h/ok! (o/create-relationship! ctx {:source-ontology-id from :source-uri subject :target-ontology-id to
                                      :target-uri object :predicate predicate})))
(defn- ends [records] (into #{} (map (juxt :source-uri :predicate :target-uri)) records))
(defn- uris [concepts] (into #{} (map :uri) concepts))
(defn- graph-named [ctx name] (:ontology-id (h/ok! (o/create-ontology! ctx {:name name :scope :domain}))))
(defn- property! [ctx graph predicate policy] (h/ok! (o/register-predicate! ctx graph {:predicate predicate :policy policy})))

(deftest a-selection-the-read-does-not-know-is-rejected
  (h/with-context [ctx]
    (let [graph (h/graph ctx)]
      (is (= :cognitect.anomalies/incorrect (category (o/get-relationships ctx graph {:propety "cat:partOf"}))))
      (is (= :cognitect.anomalies/incorrect
             (category (o/get-relationships ctx graph {:property "cat:partOf" :depth 2}))))
      (is (= :cognitect.anomalies/incorrect (category (o/get-relationships ctx graph {:property ""}))))
      (is (= :cognitect.anomalies/incorrect
             (category (o/get-relationships ctx graph {:property "cat:partOf" :concept "urn:a" :direction :sideways}))))
      (is (= :cognitect.anomalies/incorrect (category (o/get-relationships ctx graph [:property "cat:partOf"])))))))

(deftest a-transitive-read-needs-a-property-and-a-concept
  (h/with-context [ctx]
    (let [graph (h/graph ctx)]
      (property! ctx graph "cat:partOf" {:transitive? true})
      (doseq [selection [{:transitive? true}
                         {:transitive? true :property "cat:partOf"}
                         {:transitive? true :concept "urn:a"}]]
        (is (= :cognitect.anomalies/incorrect (category (o/get-relationships ctx graph selection))) (pr-str selection)))
      (is (= :cognitect.anomalies/incorrect
             (category (o/get-relationships ctx graph {:property "cat:partOf" :direction :incoming})))
          "a direction applies only with a concept")
      (is (= [] (o/get-relationships ctx graph {:property "cat:partOf" :concept "urn:a" :transitive? false}))
          "no closure asked for, so neither is needed"))))

(deftest a-read-can-follow-both-directions-of-a-concept
  (h/with-context [ctx]
    (let [graph (h/graph ctx)]
      (property! ctx graph "cat:partOf" {:transitive? true})
      (doseq [uri ["urn:a" "urn:b" "urn:c" "urn:d"]] (add! ctx graph uri "Thing"))
      (link! ctx graph "urn:a" "cat:partOf" graph "urn:b")
      (link! ctx graph "urn:b" "cat:partOf" graph "urn:c")
      (link! ctx graph "urn:c" "cat:partOf" graph "urn:d")
      (is (= #{["urn:a" "cat:partOf" "urn:b"] ["urn:b" "cat:partOf" "urn:c"]}
             (ends (o/get-relationships ctx graph {:property "cat:partOf" :concept "urn:b" :direction :both}))))
      (is (= #{["urn:b" "cat:partOf" "urn:c"]}
             (ends (o/get-relationships ctx graph {:property "cat:partOf" :concept "urn:b"}))))
      (let [closure (o/get-relationships ctx graph {:property "cat:partOf" :concept "urn:b" :direction :both :transitive? true})]
        (is (= #{["urn:a" "cat:partOf" "urn:b"] ["urn:b" "cat:partOf" "urn:c"] ["urn:b" "cat:partOf" "urn:d"]} (ends closure))
            "the closure outward and, from the other side, inward")
        (is (= #{"urn:d"} (into #{} (comp (filter :inferred?) (map :target-uri)) closure))))
      (is (= #{["urn:a" "cat:partOf" "urn:c"] ["urn:b" "cat:partOf" "urn:c"]}
             (ends (o/get-relationships ctx graph {:property "cat:partOf" :concept "urn:c" :direction :incoming :transitive? true})))
          "an incoming closure reads who is, however far, part of the concept; the inferred ones end at it"))))

(deftest a-property-read-takes-its-refinements-from-the-ontology-it-reads
  (h/with-context [ctx]
    (let [a (graph-named ctx "a") b (graph-named ctx "b")]
      (property! ctx a "cat:createdBy" {})
      (property! ctx a "cat:writtenBy" {:refines ["cat:createdBy"] :cross-ontology? true})
      (property! ctx b "cat:writtenBy" {:cross-ontology? true})
      (add! ctx a "urn:book" "Book")
      (add! ctx b "urn:author" "Person")
      (link! ctx b "urn:author" "cat:writtenBy" a "urn:book")
      (is (= #{["urn:author" "cat:writtenBy" "urn:book"]}
             (ends (o/get-relationships ctx a {:property "cat:createdBy" :concept "urn:book" :direction :incoming})))
          "a refines createdBy, and the relationship is read there although b stores it")
      (is (= #{} (ends (o/get-relationships ctx b {:property "cat:createdBy" :concept "urn:author"})))
          "b knows nothing of createdBy, so its writtenBy is not a refinement there")
      (is (= #{["urn:author" "cat:writtenBy" "urn:book"]}
             (ends (o/get-relationships ctx b {:property "cat:writtenBy" :concept "urn:author"})))
          "the property itself is read whatever the policies say"))))

(deftest a-class-read-uses-each-ontologys-own-declarations
  (h/with-context [ctx]
    (let [a (graph-named ctx "a") b (graph-named ctx "b")]
      (doseq [graph [a b]] (h/ok! (o/declare-class! ctx graph {:class "Work"})))
      (h/ok! (o/declare-class! ctx a {:class "Book" :super-classes ["Work"]}))
      (h/ok! (o/declare-class! ctx b {:class "Book"}))
      (add! ctx a "urn:a-book" "Book")
      (add! ctx a "urn:a-work" "Work")
      (add! ctx b "urn:b-book" "Book")
      (add! ctx b "urn:b-work" "Work")
      (is (= #{"urn:a-book" "urn:a-work" "urn:b-work"} (uris (o/get-concepts ctx {:ontology-ids [a b] :class "Work"}))))
      (is (= #{"urn:a-book" "urn:b-book"} (uris (o/get-concepts ctx {:ontology-ids [a b] :class "Book"}))))
      (is (= :cognitect.anomalies/incorrect (category (o/get-concepts ctx {:ontology-id a :class ""})))))))

(deftest a-concept-read-looks-at-the-concepts-relationships-only
  (h/with-context [ctx]
    (let [graph (h/graph ctx)
          calls (atom 0)
          real state/edge-views]
      (property! ctx graph "cat:next" {})
      (doseq [i (range 40)] (add! ctx graph (str "urn:n" i) "Thing"))
      (doseq [i (range 39)] (link! ctx graph (str "urn:n" i) "cat:next" graph (str "urn:n" (inc i))))
      (with-redefs [state/edge-views (fn [s e] (swap! calls inc) (real s e))]
        (is (= 2 (count (o/get-relationships ctx graph {:property "cat:next" :concept "urn:n5" :direction :both}))))
        (is (>= 2 @calls) "only the two relationships the concept holds were opened")
        (reset! calls 0)
        (is (= 39 (count (o/get-relationships ctx graph {:property "cat:next"}))))
        (is (<= 39 @calls) "a read with no concept does open every relationship: the control")))))

(deftest a-closure-never-relates-a-concept-to-itself
  (h/with-context [ctx]
    (let [graph (h/graph ctx)]
      (property! ctx graph "cat:partOf" {:transitive? true})
      (doseq [uri ["urn:a" "urn:b" "urn:c"]] (add! ctx graph uri "Thing"))
      (link! ctx graph "urn:a" "cat:partOf" graph "urn:b")
      (link! ctx graph "urn:b" "cat:partOf" graph "urn:c")
      (link! ctx graph "urn:c" "cat:partOf" graph "urn:a")
      (let [outgoing (o/get-relationships ctx graph {:property "cat:partOf" :concept "urn:a" :transitive? true})]
        (is (= #{["urn:a" "cat:partOf" "urn:b"] ["urn:a" "cat:partOf" "urn:c"]} (ends outgoing)))
        (is (= #{"urn:c"} (into #{} (comp (filter :inferred?) (map :target-uri)) outgoing))))
      (let [incoming (o/get-relationships ctx graph {:property "cat:partOf" :concept "urn:a" :direction :incoming :transitive? true})]
        (is (= #{["urn:c" "cat:partOf" "urn:a"] ["urn:b" "cat:partOf" "urn:a"]} (ends incoming)))
        (is (= #{"urn:b"} (into #{} (comp (filter :inferred?) (map :source-uri)) incoming))))
      (is (not-any? #(= (:source-uri %) (:target-uri %))
                    (o/get-relationships ctx graph {:property "cat:partOf" :concept "urn:a" :direction :both :transitive? true}))))))
