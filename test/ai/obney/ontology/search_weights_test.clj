(ns ai.obney.ontology.search-weights-test
  "A search's :weights name the signals they weigh. A weight for a name that is no signal is a
   mistake the caller would never see if it were ignored, so it is refused by name, like any
   unknown request key. Derived from UnsupportedFieldsAreRejected and SignalSelection."
  (:require [clojure.test :refer [deftest is]]
            [ai.obney.ontology.interface :as o]
            [ai.obney.ontology.support :as h]))

(deftest a-weight-for-a-name-that-is-no-signal-is-refused-naming-it
  (h/with-context [ctx]
    (let [graph (:ontology-id (h/ok! (o/create-ontology! ctx {:name "Workshop"})))]
      (h/ok! (o/create-concept! ctx graph {:uri "urn:saw" :label "Saw" :description "Cuts timber."}))
      (let [refused (o/search ctx graph {:query-text "timber" :signals #{:lexical} :weights {:lexcial 2.0}})]
        (is (= :cognitect.anomalies/incorrect (:cognitect.anomalies/category refused)))
        (is (re-find #"lexcial" (pr-str refused)) "naming the key"))
      (is (= ["urn:saw"] (mapv :uri (o/search ctx graph {:query-text "timber" :signals #{:lexical}
                                                         :weights {:lexical 2.0 :graph 1.0 :embedding 0.5 :late-interaction 1.0}})))
          "every signal's name is a weight key"))))
