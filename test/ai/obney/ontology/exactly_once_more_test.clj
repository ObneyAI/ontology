(ns ai.obney.ontology.exactly-once-more-test
  "More behaviour of exactly-once restrictions: chained batches, symmetric properties, renames,
   imports and the bound on the work a check does. Derived from SchemaConstraintsCheckedOnWrite."
  (:require [clojure.test :refer [deftest is testing]]
            [ai.obney.grain.event-store-v3.interface :as es]
            ai.obney.grain.event-store-sqlite-v3.interface
            [ai.obney.ontology.core :as core]
            [ai.obney.ontology.core.commands :as commands]
            [ai.obney.ontology.core.constraints :as constraints]
            [ai.obney.ontology.core.operations :as operations]
            [ai.obney.ontology.core.state :as state]
            [ai.obney.ontology.grain :as grain]
            [ai.obney.ontology.interface :as o]
            [ai.obney.ontology.support :as h]))

(defn- category [result] (:cognitect.anomalies/category result))
(defn- thing [uri class] (assoc (h/concept uri) :entity-type class))
(defn- add! [ctx graph uri class] (h/ok! (o/create-concept! ctx graph (thing uri class))))
(defn- edge [graph subject predicate object]
  {:source-ontology-id graph :source-uri subject :target-ontology-id graph :target-uri object :predicate predicate})
(defn- id [ctx graph uri] (:concept-id (o/get-concept-by-uri ctx graph uri)))
(defn- commit! [ctx prepared]
  (es/append (:event-store ctx) {:tenant-id (:tenant-id ctx)
                                 :events (vec (:command-result/events prepared))
                                 :cas (:command-result/cas prepared)}))
(defn- unchanged?
  "Whether f is rejected and records nothing."
  [ctx f]
  (let [before (count (h/graph-events ctx))
        result (f)]
    (and (some? (category result)) (= before (count (h/graph-events ctx))))))

(defn- shelf
  "Books, and chapters that belong to exactly one book."
  [ctx]
  (let [graph (h/graph ctx)]
    (h/ok! (o/declare-class! ctx graph {:class "Book"}))
    (h/ok! (o/register-predicate! ctx graph {:predicate "cat:hasChapter" :policy {:domain "Book"}}))
    (h/ok! (o/declare-class! ctx graph {:class "Chapter"
                                        :exactly-once [{:property "cat:hasChapter" :direction :incoming}]}))
    graph))

(deftest a-chained-batch-is-checked-as-its-own-append
  (h/with-context [ctx]
    (let [graph (shelf ctx)
          chapter [:create-concept (assoc (thing "urn:ch" "Chapter") :ontology-id graph)]
          link [:create-relationship (edge graph "urn:book" "cat:hasChapter" "urn:ch")]]
      (add! ctx graph "urn:book" "Book")
      (let [first-part (grain/prepare ctx [chapter])]
        (is (= :cognitect.anomalies/incorrect (category first-part))
            "a chapter without its book breaks the restriction in the part that creates it"))
      (let [together (grain/prepare ctx [chapter link])]
        (is (nil? (category together)) "the same changes in one batch pass")
        (is (nil? (category (commit! ctx together))))
        (is (some? (o/get-concept-by-uri ctx graph "urn:ch"))))
      (testing "a later part that removes the partner of an earlier part is rejected"
        (let [earlier (grain/prepare ctx [[:create-concept (assoc (thing "urn:ch-2" "Chapter") :ontology-id graph)]
                                          [:create-relationship (edge graph "urn:book" "cat:hasChapter" "urn:ch-2")]])
              later (grain/prepare ctx [[:delete-concept {:ontology-id graph :concept-id (id ctx graph "urn:book")}]] earlier)]
          (is (nil? (category earlier)))
          (is (= :cognitect.anomalies/incorrect (category later))))))))

(deftest an-incoming-restriction-over-a-symmetric-property-counts-both-directions
  (h/with-context [ctx]
    (let [graph (h/graph ctx)
          rule [{:property "cat:knows" :direction :incoming}]
          person (fn [uri] [:create-concept (assoc (thing uri "Person") :ontology-id graph)])
          knows (fn [a b] [:create-relationship (edge graph a "cat:knows" b)])]
      (h/ok! (o/register-predicate! ctx graph {:predicate "cat:knows" :policy {:symmetric? true}}))
      (h/ok! (o/declare-class! ctx graph {:class "Person" :exactly-once rule}))
      (is (nil? (category (commit! ctx (grain/prepare ctx [(person "urn:ann") (person "urn:bob") (knows "urn:ann" "urn:bob")]))))
          "each of two people knows exactly one: ann stores it, bob's view of it is the reverse")
      (testing "a third person who knows ann, stored in either direction, gives ann a second"
        (is (unchanged? ctx #(grain/prepare ctx [(person "urn:cy") (knows "urn:cy" "urn:ann")])))
        (is (unchanged? ctx #(grain/prepare ctx [(person "urn:cy") (knows "urn:ann" "urn:cy")]))))
      (testing "the person who stores nothing still has one"
        (is (nil? (category (commit! ctx (grain/prepare ctx [(person "urn:cy") (person "urn:di") (knows "urn:cy" "urn:di")])))))))))

(deftest renaming-the-only-required-partner-keeps-the-restriction-satisfied
  (h/with-context [ctx]
    (let [graph (shelf ctx)]
      (add! ctx graph "urn:book" "Book")
      (h/ok! (o/import-contribution!
               ctx graph
               (assoc (dissoc (h/request ctx graph [(thing "urn:ch" "Chapter")]) :expected-revision)
                      :relationships [{:subject "urn:book" :predicate "cat:hasChapter" :object "urn:ch"}])))
      (h/ok! (o/rename-concept! ctx graph (id ctx graph "urn:book") {:new-uri "urn:book-renamed"}))
      (is (some #(and (= "urn:book-renamed" (:source-uri %)) (= "urn:ch" (:target-uri %))) (o/get-relationships ctx graph)))
      (testing "and renaming the chapter"
        (h/ok! (o/rename-concept! ctx graph (id ctx graph "urn:ch") {:new-uri "urn:ch-renamed"})))
      (testing "while deleting the renamed book is still rejected"
        (is (unchanged? ctx #(o/delete-concept! ctx graph (id ctx graph "urn:book-renamed") {})))))))

(deftest an-import-that-gives-an-instance-a-second-partner-is-rejected
  (h/with-context [ctx]
    (let [graph (shelf ctx)]
      (add! ctx graph "urn:book-1" "Book")
      (h/ok! (o/import-contribution!
               ctx graph
               (assoc (dissoc (h/request ctx graph [(thing "urn:ch" "Chapter")]) :expected-revision)
                      :relationships [{:subject "urn:book-1" :predicate "cat:hasChapter" :object "urn:ch"}])))
      (is (unchanged? ctx #(o/import-contribution!
                             ctx graph
                             (assoc (dissoc (h/request ctx graph [(thing "urn:book-2" "Book")]) :expected-revision)
                                    :relationships [{:subject "urn:book-2" :predicate "cat:hasChapter" :object "urn:ch"}])))
          "the chapter would have two books"))))

(deftest an-ordinary-write-checks-only-the-concepts-it-affects
  (h/with-context [ctx]
    (let [graph (shelf ctx)
          books (mapv #(thing (str "urn:book-" %) "Book") (range 3000))]
      (h/ok! (o/import-contribution! ctx graph (dissoc (h/request ctx graph books) :expected-revision)))
      (add! ctx graph "urn:book" "Book")
      (let [checked (atom 0)
            real constraints/restriction-violation]
        (with-redefs [constraints/restriction-violation (fn [s k] (swap! checked inc) (real s k))]
          (is (nil? (category (o/create-concept! ctx graph (thing "urn:note" "Note")))))
          (is (nil? (category (o/create-relationship! ctx (edge graph "urn:book" "cat:hasChapter" "urn:note")))))
          (is (<= 1 @checked 3) (str "a note and a book are the only concepts these writes affect, not " @checked))
          (h/ok! (o/import-contribution!
                   ctx graph
                   (assoc (dissoc (h/request ctx graph [(thing "urn:ch" "Chapter")]) :expected-revision)
                          :relationships [{:subject "urn:book" :predicate "cat:hasChapter" :object "urn:ch"}])))
          (is (<= @checked 6) (str "only the concepts the writes affect are checked, not " @checked)))))))

(defn- single
  "A single-operation write prepared exactly as its command prepares it, not yet appended."
  [ctx operation args]
  (let [{:keys [command-name request]} (core/validated-command operation args)
        command (operations/->command command-name request)
        {:keys [oid request-id change]} (commands/operation-plan command-name command)]
    (commands/prepare-change (state/read-state-for ctx #{(:ontology-id request)}) command oid request-id nil change)))

(deftest a-single-write-that-checked-a-restriction-conflicts-with-a-concurrent-relationship
  (doseq [backend [:memory :sqlite]]
    (let [ctx {:tenant-id (random-uuid)
               :event-store (es/start {:conn (case backend
                                               :memory {:type :in-memory}
                                               :sqlite {:type :sqlite
                                                        :database-file (.getAbsolutePath
                                                                        (.toFile (java.nio.file.Files/createTempFile
                                                                                  "ontology-exactly-once-more-" ".sqlite"
                                                                                  (make-array java.nio.file.attribute.FileAttribute 0))))})
                                       :event-pubsub nil :logger nil})}]
      (try
        (testing (name backend)
          (let [graph (shelf ctx)]
            (add! ctx graph "urn:book-1" "Book")
            (add! ctx graph "urn:book-2" "Book")
            (add! ctx graph "urn:x" "Note")
            (h/ok! (o/create-relationship! ctx (edge graph "urn:book-1" "cat:hasChapter" "urn:x")))
            (let [promotion (single ctx :update-concept {:ontology-id graph :concept-id (id ctx graph "urn:x")
                                                         :changes {:entity-type "Chapter"}})]
              (is (nil? (category promotion)))
              (h/ok! (o/create-relationship! ctx (edge graph "urn:book-2" "cat:hasChapter" "urn:x")))
              (is (= :cognitect.anomalies/conflict (category (commit! ctx promotion))))
              (is (= "Note" (:entity-type (o/get-concept-by-uri ctx graph "urn:x")))))))
        (finally (es/stop (:event-store ctx)))))))
