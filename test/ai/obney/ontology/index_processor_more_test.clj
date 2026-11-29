(ns ai.obney.ontology.index-processor-more-test
  "Edges of the index processor beyond the orchestrator's tests: a failed catch-up surfaces as an
   exception carrying the anomaly, a relationship event is absorbed, and the
   options are validated."
  (:require [clojure.test :refer [deftest is]]
            [ai.obney.ontology.embedder :as embedder]
            [ai.obney.ontology.index-store :as index-store]
            [ai.obney.ontology.interface :as o]
            [ai.obney.ontology.support :as h]
            [ai.obney.ontology.api-schemas-test :as api]))

(def ^:private embedder
  (reify embedder/Embedder
    (model-id [_] "fixed")
    (embed-texts [_ texts] (mapv (fn [t] [(double (count t)) 1.0]) texts))))

(defn- root []
  (.toFile (java.nio.file.Files/createTempDirectory "ontology-index-processor-more-" (make-array java.nio.file.attribute.FileAttribute 0))))

(defn- indexed [ctx]
  (assoc ctx :ontology/store-id (random-uuid)
         :ontology/index-store (index-store/directory-index-store (root))
         :ontology/indexes {:vectors {:kind :vector :fields [:label] :embedder embedder}}))

(deftest a-failed-catch-up-throws-the-anomaly-so-grain-logs-it
  (h/with-context [base]
    (let [ctx (dissoc (indexed base) :ontology/store-id)
          graph (h/graph ctx)
          result ((o/index-processor) (assoc ctx :event (last (h/graph-events ctx))))
          thrown (try ((:result/effect result)) nil (catch clojure.lang.ExceptionInfo e e))]
      (is (= :after (:result/checkpoint result)))
      (is (some? thrown) "the effect does not swallow the failure")
      (is (= :cognitect.anomalies/incorrect (:cognitect.anomalies/category (ex-data thrown))))
      (is (nil? (o/get-concept-by-uri ctx graph "urn:none")) "and no concept was touched"))))

(deftest a-relationship-event-is-absorbed
  (h/with-context [base]
    (let [ctx (indexed base)
          graph (h/graph ctx)]
      (h/add! ctx graph "urn:a") (h/add! ctx graph "urn:b")
      (h/ok! (o/create-relationship! ctx {:source-ontology-id graph :source-uri "urn:a" :predicate "skos:related"
                                          :target-ontology-id graph :target-uri "urn:b"}))
      (let [event (last (h/graph-events ctx))
            result ((o/index-processor {:indexes [:vectors]}) (assoc ctx :event event))]
        (is (= :ontology/relationship-created (:event/type event)))
        ((:result/effect result))
        (is (= (:event/id event) (:checkpoint (o/index-status ctx graph :vectors))))
        (is (= 2 (:indexed (o/index-status ctx graph :vectors))))))))

(deftest an-event-for-no-ontology-and-unknown-options
  (is (= {} ((o/index-processor) {:event {:event/id (random-uuid) :event/type :host/other}})))
  (is (thrown? Exception ((api/checked 'index-processor {:indexs [:vectors]}))))
  (is (fn? (api/checked 'index-processor)))
  (is (fn? (api/checked 'index-processor {:indexes [:vectors]}))))
