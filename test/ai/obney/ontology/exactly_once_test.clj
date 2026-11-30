(ns ai.obney.ontology.exactly-once-test
  "Exactly-once restrictions: each instance of a class holds a property exactly once, counted
   across the property's refinements. Derived from SchemaConstraintsCheckedOnWrite and
   DeclareClass."
  (:require [clojure.test :refer [deftest is testing]]
            [ai.obney.grain.event-store-v3.interface :as es]
            ai.obney.grain.event-store-sqlite-v3.interface
            [ai.obney.ontology.grain :as grain]
            [ai.obney.ontology.interface :as o]
            [ai.obney.ontology.support :as h]))

(defn- start [backend]
  {:tenant-id (random-uuid)
   :event-store
   (case backend
     :memory (es/start {:conn {:type :in-memory} :event-pubsub nil :logger nil})
     :sqlite (es/start {:conn {:type :sqlite
                               :database-file (.getAbsolutePath
                                               (.toFile (java.nio.file.Files/createTempFile
                                                         "ontology-exactly-once-" ".sqlite"
                                                         (make-array java.nio.file.attribute.FileAttribute 0))))}
                        :event-pubsub nil :logger nil}))})

(defmacro ^:private on-each-backend [[ctx] & body]
  `(doseq [backend# [:memory :sqlite]]
     (testing (name backend#)
       (let [~ctx (start backend#)]
         (try ~@body (finally (es/stop (:event-store ~ctx))))))))

(defn- category [result] (:cognitect.anomalies/category result))
(defn- rejected? [result] (some? (category result)))
(defn- thing [uri class] (assoc (h/concept uri) :entity-type class))
(defn- add! [ctx graph uri class] (h/ok! (o/create-concept! ctx graph (thing uri class))))
(defn- edge [graph subject predicate object]
  {:source-ontology-id graph :source-uri subject :target-ontology-id graph :target-uri object :predicate predicate})
(defn- link [ctx graph subject predicate object] (o/create-relationship! ctx (edge graph subject predicate object)))
(defn- declare! [ctx graph class & {:as axioms}] (h/ok! (o/declare-class! ctx graph (merge {:class class} axioms))))
(defn- property! [ctx graph predicate policy] (h/ok! (o/register-predicate! ctx graph {:predicate predicate :policy policy})))
(defn- id [ctx graph uri] (:concept-id (o/get-concept-by-uri ctx graph uri)))
(defn- relationship-id [ctx graph subject object]
  (:relationship-id (first (filter #(and (= subject (:source-uri %)) (= object (:target-uri %)))
                                   (o/get-relationships ctx graph)))))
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

(def ^:private chapter-rule [{:property "cat:hasChapter" :direction :incoming}])

(defn- shelf
  "Books, chapters and copies. A chapter belongs to exactly one book, through any chapter
   property; a copy is a copy of exactly one book."
  [ctx]
  (let [graph (h/graph ctx)]
    (declare! ctx graph "Book")
    (property! ctx graph "cat:hasChapter" {:domain "Book"})
    (property! ctx graph "cat:hasOpeningChapter" {:refines ["cat:hasChapter"]})
    (property! ctx graph "cat:copyOf" {:range "Book"})
    (declare! ctx graph "Chapter" :exactly-once chapter-rule)
    (declare! ctx graph "Copy" :exactly-once [{:property "cat:copyOf" :direction :outgoing}])
    graph))

(defn- with-chapter!
  "Add a book and one chapter of it in a single import."
  [ctx graph book chapter]
  (h/ok! (o/import-contribution!
           ctx graph
           (assoc (dissoc (h/request ctx graph [(thing book "Book") (thing chapter "Chapter")]) :expected-revision)
                  :relationships [{:subject book :predicate "cat:hasChapter" :object chapter}]))))

(deftest exactly-once-restrictions-are-declared-and-readable
  (h/with-context [ctx]
    (let [graph (shelf ctx)]
      (is (= {:class "Chapter" :super-classes [] :disjoint-with [] :equivalent-to [] :exactly-once chapter-rule
              :write-once [] :identity-stable? false :uri-stable? false}
             (get-in (o/get-ontology ctx graph) [:classes "Chapter"])))
      (is (= :cognitect.anomalies/incorrect
             (category (o/declare-class! ctx graph {:class "Verse" :exactly-once [{:property "cat:inPoem" :direction :incoming}]})))
          "a restriction names a registered property")
      (is (= :cognitect.anomalies/incorrect
             (category (o/declare-class! ctx graph {:class "Verse" :exactly-once [{:property "cat:hasChapter" :direction :sideways}]}))))
      (is (some? (h/ok! (o/declare-class! ctx graph {:class "Verse" :exactly-once [{:property "cat:hasChapter" :direction :incoming}]})))
          "a well-formed restriction commits"))))

(deftest an-instance-is-created-together-with-its-required-relationship
  (h/with-context [ctx]
    (let [graph (shelf ctx)]
      (add! ctx graph "urn:book" "Book")
      (is (unchanged? ctx #(o/create-concept! ctx graph (thing "urn:lonely" "Chapter")))
          "a chapter without its book is rejected")
      (with-chapter! ctx graph "urn:other-book" "urn:ch-1")
      (is (some? (o/get-concept-by-uri ctx graph "urn:ch-1")) "an import may create both in one append")
      (let [batch (grain/prepare ctx [[:create-concept (assoc (thing "urn:ch-2" "Chapter") :ontology-id graph)]
                                      [:create-relationship (edge graph "urn:book" "cat:hasOpeningChapter" "urn:ch-2")]])]
        (is (nil? (category batch)) "so may a batch, through a refinement of the property")
        (is (nil? (category (commit! ctx batch)))))
      (is (unchanged? ctx #(o/create-concept! ctx graph (thing "urn:copy" "Copy"))) "an outgoing restriction too")
      (is (unchanged? ctx #(o/update-concept! ctx graph (id ctx graph "urn:book") {:changes {:entity-type "Chapter"}}))
          "becoming an instance requires the relationship"))))

(deftest a-second-or-a-missing-relationship-is-rejected
  (h/with-context [ctx]
    (let [graph (shelf ctx)]
      (with-chapter! ctx graph "urn:book-1" "urn:ch")
      (add! ctx graph "urn:book-2" "Book")
      (is (unchanged? ctx #(link ctx graph "urn:book-2" "cat:hasChapter" "urn:ch")))
      (is (unchanged? ctx #(link ctx graph "urn:book-2" "cat:hasOpeningChapter" "urn:ch"))
          "a refinement counts as the same property")
      (is (unchanged? ctx #(o/retract-relationship! ctx graph (relationship-id ctx graph "urn:book-1" "urn:ch") {}))
          "retracting the only relationship")
      (is (unchanged? ctx #(o/delete-concept! ctx graph (id ctx graph "urn:book-1") {}))
          "deleting the book would leave its chapter without one")
      (testing "moving a chapter in one batch"
        (let [batch (grain/prepare ctx [[:retract-relationship {:ontology-id graph
                                                                 :relationship-id (relationship-id ctx graph "urn:book-1" "urn:ch")}]
                                        [:create-relationship (edge graph "urn:book-2" "cat:hasChapter" "urn:ch")]])]
          (is (nil? (category (commit! ctx batch))))
          (is (some? (relationship-id ctx graph "urn:book-2" "urn:ch")))))
      (testing "deleting a book together with its chapters"
        (let [batch (grain/prepare ctx [[:delete-concept {:ontology-id graph :concept-id (id ctx graph "urn:ch")}]
                                        [:delete-concept {:ontology-id graph :concept-id (id ctx graph "urn:book-2")}]])]
          (is (nil? (category (commit! ctx batch))))))
      (testing "a merge carries the relationship to the survivor"
        (with-chapter! ctx graph "urn:book-3" "urn:ch-3")
        (add! ctx graph "urn:book-4" "Book")
        (h/ok! (o/merge-concepts! ctx graph (id ctx graph "urn:book-3") {:target-concept-id (id ctx graph "urn:book-4")}))
        (is (some? (relationship-id ctx graph "urn:book-4" "urn:ch-3")))))))

(deftest declaring-a-restriction-the-graph-breaks-is-rejected
  (h/with-context [ctx]
    (let [graph (shelf ctx)]
      (add! ctx graph "urn:book" "Book")
      (add! ctx graph "urn:s-1" "Section")
      (add! ctx graph "urn:s-2" "Section")
      (h/ok! (link ctx graph "urn:book" "cat:hasChapter" "urn:s-1"))
      (is (unchanged? ctx #(o/declare-class! ctx graph {:class "Section" :exactly-once chapter-rule}))
          "an existing section has no book")
      (h/ok! (link ctx graph "urn:book" "cat:hasChapter" "urn:s-2"))
      (is (some? (h/ok! (o/declare-class! ctx graph {:class "Section" :exactly-once chapter-rule})))
          "the same declaration commits once every section has one")
      (testing "a superclass's restriction reaches the subclass's existing instances"
        (add! ctx graph "urn:p-1" "Prologue")
        (is (unchanged? ctx #(o/declare-class! ctx graph {:class "Prologue" :super-classes ["Chapter"]})))))))

(deftest a-concurrent-relationship-that-breaks-a-restriction-conflicts
  (on-each-backend [ctx]
    (let [graph (shelf ctx)]
      (add! ctx graph "urn:book-1" "Book")
      (add! ctx graph "urn:book-2" "Book")
      (add! ctx graph "urn:x" "Note")
      (h/ok! (link ctx graph "urn:book-1" "cat:hasChapter" "urn:x"))
      (let [extra (grain/prepare ctx [[:create-relationship (edge graph "urn:book-2" "cat:hasChapter" "urn:x")]])
            promotion (grain/prepare ctx [[:update-concept {:ontology-id graph :concept-id (id ctx graph "urn:x")
                                                            :changes {:entity-type "Chapter"}}]])]
        (is (nil? (category extra)) "a note may belong to two books")
        (is (nil? (category promotion)) "a note with one book may become a chapter")
        (is (nil? (category (commit! ctx extra))))
        (is (= :cognitect.anomalies/conflict (category (commit! ctx promotion)))
            "the promotion counted the note's relationships, which changed concurrently")
        (is (= "Note" (:entity-type (o/get-concept-by-uri ctx graph "urn:x"))))))))

(deftest a-subclass-instance-carries-its-superclass-restriction
  (h/with-context [ctx]
    (let [graph (shelf ctx)]
      (declare! ctx graph "Prologue" :super-classes ["Chapter"])
      (add! ctx graph "urn:book" "Book")
      (is (unchanged? ctx #(o/create-concept! ctx graph (thing "urn:prologue" "Prologue")))
          "a prologue is a chapter, so it needs its book")
      (let [batch (grain/prepare ctx [[:create-concept (assoc (thing "urn:prologue" "Prologue") :ontology-id graph)]
                                      [:create-relationship (edge graph "urn:book" "cat:hasChapter" "urn:prologue")]])]
        (is (nil? (category (commit! ctx batch))))))))
