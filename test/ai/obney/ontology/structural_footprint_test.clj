(ns ai.obney.ontology.structural-footprint-test
  "A delete or rename conflicts with a concurrent link to the concept it removes.
   Derived from FootprintConflicts."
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
                                                         "ontology-structural-" ".sqlite"
                                                         (make-array java.nio.file.attribute.FileAttribute 0))))}
                        :event-pubsub nil :logger nil}))})

(defn- commit! [ctx prepared]
  (es/append (:event-store ctx) {:tenant-id (:tenant-id ctx)
                                 :events (vec (:command-result/events prepared))
                                 :cas (:command-result/cas prepared)}))

(defn- link! [ctx graph source target]
  (h/ok! (o/create-relationship! ctx {:source-ontology-id graph :source-uri source :target-ontology-id graph
                                      :target-uri target :predicate "skos:related"})))

(deftest a-concurrent-link-to-a-removed-concept-rejects-the-removal
  (doseq [backend [:memory :sqlite]]
    (testing (name backend)
      (let [ctx (start backend)]
        (try
          (let [graph (h/graph ctx)]
            (testing "delete"
              (let [doomed (h/add! ctx graph "urn:doomed")
                    _ (h/add! ctx graph "urn:linker")
                    deletion (grain/prepare ctx [[:delete-concept {:ontology-id graph :concept-id (:concept-id doomed)}]])]
                (link! ctx graph "urn:linker" "urn:doomed")
                (is (= :cognitect.anomalies/conflict (:cognitect.anomalies/category (commit! ctx deletion))))
                (is (some? (o/get-concept-by-uri ctx graph "urn:doomed")))
                (is (contains? (:related (o/get-concept-by-uri ctx graph "urn:linker")) "urn:doomed"))))
            (testing "rename"
              (let [moving (h/add! ctx graph "urn:moving")
                    _ (h/add! ctx graph "urn:watcher")
                    rename (grain/prepare ctx [[:rename-concept {:ontology-id graph :concept-id (:concept-id moving)
                                                                 :new-uri "urn:moved"}]])]
                (link! ctx graph "urn:watcher" "urn:moving")
                (is (= :cognitect.anomalies/conflict (:cognitect.anomalies/category (commit! ctx rename))))
                (is (some? (o/get-concept-by-uri ctx graph "urn:moving"))))))
          (finally (es/stop (:event-store ctx))))))))
