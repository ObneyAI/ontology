(ns ai.obney.ontology.revision-scope-test
  "Revisions are derived from the ontology's own appends, never from the tenant's
   other appends. Derived from OneRevisionPerAppend and ScopedIncrementalReads."
  (:require [clojure.test :refer [deftest is testing]]
            [ai.obney.grain.event-store-v3.interface :as es]
            [ai.obney.grain.schema-util.interface :refer [defschemas]]
            [ai.obney.ontology.interface :as o]
            [ai.obney.ontology.support :as h]
            [ai.obney.ontology.structural-test :as structural]))

(defschemas unrelated-events
  {:host/unrelated [:map [:n :int]]})

(defn- unrelated-appends! [ctx n]
  (dotimes [i n]
    (es/append (:event-store ctx) {:tenant-id (:tenant-id ctx)
                                   :events [(es/->event {:type :host/unrelated :tags #{} :body {:n i}})]})))

(deftest deriving-revisions-reads-only-the-ontologys-own-appends
  (h/with-context [ctx]
    (let [graph (h/graph ctx)
          request-id (random-uuid)
          original (h/ok! (o/create-concept! ctx graph (assoc (h/concept "urn:a") :request-id request-id)))]
      (h/add! ctx graph "urn:b")
      (unrelated-appends! ctx 300)
      (testing "a cold revision read"
        (let [[cold reads] (structural/observed ctx)]
          (is (= 3 (o/get-revision cold graph)))
          (is (< (count (structural/consumed reads)) 50)
              "work is proportional to the ontology's appends, not the tenant's")))
      (testing "a cold write reports its revision"
        (let [[cold reads] (structural/observed ctx)]
          (is (= 4 (:revision (h/ok! (o/create-concept! cold graph (h/concept "urn:c"))))))
          (is (< (count (structural/consumed reads)) 50))))
      (testing "a cold retry reports its original revision"
        (let [[cold reads] (structural/observed ctx)]
          (is (= (:revision original)
                 (:revision (h/ok! (o/create-concept! cold graph (assoc (h/concept "urn:a") :request-id request-id))))))
          (is (< (count (structural/consumed reads)) 50)))))))
