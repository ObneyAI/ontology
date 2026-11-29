(ns ai.obney.ontology.late-interaction-passage-more-test
  "A result names a best passage only when the late-interaction signal ranked it."
  (:require [clojure.test :refer [deftest is]]
            [ai.obney.ontology.index-store :as index-store]
            [ai.obney.ontology.interface :as o]
            [ai.obney.ontology.late-interaction :as li]
            [ai.obney.ontology.support :as h]))

(def ^:private model
  (reify li/LateInteractionModel
    (model-id [_] "one-row")
    (encode-documents [_ texts]
      (mapv (fn [t] [{:rows [(float-array [1 0])] :skip (boolean-array 1) :text t}]) texts))
    (encode-query [_ _] {:rows [(float-array [1 0])]})))

(deftest results-of-other-signals-never-carry-a-best-passage
  (h/with-context [base]
    (let [root (.toFile (java.nio.file.Files/createTempDirectory "ontology-passage-more-" (make-array java.nio.file.attribute.FileAttribute 0)))
          ctx (assoc base
                     :ontology/store-id (random-uuid)
                     :ontology/index-store (index-store/directory-index-store root)
                     :ontology/indexes {:passages {:kind :late-interaction :fields [:description] :model model}})
          graph (h/graph ctx)]
      (h/ok! (o/create-concept! ctx graph {:uri "urn:a" :label "saw" :description "saw"}))
      (let [lexical (o/search ctx graph {:query-text "saw" :signals #{:lexical}})
            both (o/search ctx graph {:query-text "saw" :signals #{:lexical :late-interaction}})]
        (is (seq lexical))
        (is (every? #(not (contains? % :best-passage)) lexical))
        (is (= {:index 0 :text "saw"} (:best-passage (first both))))))))
