(ns ai.obney.ontology.equivalence-concurrency-test
  "Concurrent writers over equivalent properties, and equivalence in initial policies. Derived from
   SchemaImplicationsAppliedOnRead and SchemaConstraintsCheckedOnWrite."
  (:require [clojure.test :refer [deftest is testing]]
            [ai.obney.grain.event-store-v3.interface :as es]
            ai.obney.grain.event-store-sqlite-v3.interface
            [ai.obney.ontology.grain :as grain]
            [ai.obney.ontology.interface :as o]
            [ai.obney.ontology.support :as h]))

(defn- category [result] (:cognitect.anomalies/category result))
(defn- edge [graph subject predicate object]
  {:source-ontology-id graph :source-uri subject :target-ontology-id graph :target-uri object :predicate predicate})

(defn- start-sqlite []
  {:tenant-id (random-uuid)
   :event-store (es/start {:conn {:type :sqlite
                                  :database-file (.getAbsolutePath
                                                  (.toFile (java.nio.file.Files/createTempFile
                                                            "ontology-equivalence-" ".sqlite"
                                                            (make-array java.nio.file.attribute.FileAttribute 0))))}
                           :event-pubsub nil :logger nil})})

(defn- commit! [ctx prepared]
  (es/append (:event-store ctx) {:tenant-id (:tenant-id ctx) :events (vec (:command-result/events prepared))
                                 :cas (:command-result/cas prepared)}))

(deftest two-writers-of-equivalent-functional-properties-conflict
  (doseq [backend [:memory :sqlite]]
    (testing (name backend)
      (let [ctx (if (= :sqlite backend) (start-sqlite) (h/context))]
        (try
          (let [graph (h/graph ctx)
                write (fn [predicate object] (grain/prepare ctx [[:create-relationship (edge graph "urn:treatise" predicate object)]]))]
            (h/ok! (o/register-predicate! ctx graph {:predicate "lib:writtenBy" :policy {:functional? true}}))
            (h/ok! (o/register-predicate! ctx graph {:predicate "lib:authoredBy" :policy {:equivalent-to ["lib:writtenBy"]}}))
            (doseq [uri ["urn:treatise" "urn:alice" "urn:bob"]] (h/ok! (o/create-concept! ctx graph (h/concept uri))))
            (testing "the equivalent property is written second"
              (let [one (write "lib:writtenBy" "urn:alice") two (write "lib:authoredBy" "urn:bob")]
                (is (nil? (category (commit! ctx one))))
                (is (= :cognitect.anomalies/conflict (category (commit! ctx two)))
                    "exactly one of the two commits")))
            (testing "the functional property is written second"
              (h/ok! (o/create-concept! ctx graph (h/concept "urn:saga")))
              (let [write (fn [predicate object] (grain/prepare ctx [[:create-relationship (edge graph "urn:saga" predicate object)]]))
                    one (write "lib:authoredBy" "urn:alice") two (write "lib:writtenBy" "urn:bob")]
                (is (nil? (category (commit! ctx one))))
                (is (= :cognitect.anomalies/conflict (category (commit! ctx two)))))))
          (finally (es/stop (:event-store ctx))))))))

(deftest initial-policies-may-name-equivalents
  (h/with-context [ctx]
    (let [made (h/ok! (o/create-ontology! ctx {:name "Lib" :predicate-policies {"lib:a" {} "lib:b" {:equivalent-to ["lib:a"]}}}))
          graph (:ontology-id made)]
      (is (= ["lib:a"] (get-in (o/get-ontology ctx graph) [:predicate-policies "lib:b" :equivalent-to])))
      (is (= :cognitect.anomalies/incorrect
             (category (o/create-ontology! ctx {:name "Lib2" :predicate-policies {"lib:b" {:equivalent-to ["lib:missing"]}}})))))))
