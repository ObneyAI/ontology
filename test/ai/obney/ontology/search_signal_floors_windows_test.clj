(ns ai.obney.ontology.search-signal-floors-windows-test
  "A search may floor a signal's scores (:min-scores) and window a signal's ranks (:windows)
   before fusion, so a host need not compose search, expand and fuse by hand; score-texts
   reports the rows of the query's encoding. Runs on the in-memory and SQLite stores always, and
   on Postgres when ONTOLOGY_TEST_POSTGRES names a server as host:port:database:user:password.
   Derived from SignalSelection and SearchValidityAndDeterminism."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [ai.obney.grain.event-store-v3.interface :as es]
            [ai.obney.grain.event-store-postgres-v3.interface]
            [ai.obney.grain.event-store-sqlite-v3.interface]
            [ai.obney.ontology.index-store :as index-store]
            [ai.obney.ontology.interface :as o]
            [ai.obney.ontology.late-interaction :as li]
            [ai.obney.ontology.support :as h]))

(defn- postgres-conn []
  (when-let [spec (not-empty (System/getenv "ONTOLOGY_TEST_POSTGRES"))]
    (let [[host port database user password] (str/split spec #":")]
      {:type :postgres :server-name host :port-number (parse-long port) :database-name database
       :username user :password password})))

(defn- backends []
  (cond-> [[:in-memory (fn [] {:type :in-memory})]
           [:sqlite (fn [] {:type :sqlite
                            :database-file (.getAbsolutePath (doto (java.io.File/createTempFile "floors-windows" ".db")
                                                               (.deleteOnExit)))})]]
    (postgres-conn) (conj [:postgres postgres-conn])))

(defmacro ^:private on-every-store [[ctx] & body]
  `(doseq [[backend# conn#] (backends)]
     (testing (name backend#)
       (let [raw# (es/start {:conn (conn#) :event-pubsub nil :logger nil})
             ~ctx {:event-store raw# :tenant-id (random-uuid)}]
         (try ~@body (finally (es/stop raw#)))))))

(defn- uris [results] (mapv :uri results))
(defn- category [result] (:cognitect.anomalies/category result))

(def ^:private li-values
  "The one-dimensional row each concept's label encodes to. The query encodes to [1.0], so a
   concept's MaxSim is its value."
  {"A" 0.9 "B" 0.5 "C" 0.0 "D" -0.3 "E" -0.8})

(defn- fake-model []
  (reify li/LateInteractionModel
    (model-id [_] "floors-windows")
    (encode-documents [_ texts]
      (mapv (fn [t] [{:rows [(float-array [(double (li-values t))])] :skip (boolean-array 1)}]) texts))
    (encode-query [_ _] {:rows [(float-array [1.0])]})))

(defn- late-ctx [base]
  (assoc base :ontology/store-id (random-uuid)
         :ontology/index-store (index-store/directory-index-store
                                 (.toFile (java.nio.file.Files/createTempDirectory
                                            "ontology-floors-" (make-array java.nio.file.attribute.FileAttribute 0))))
         :ontology/indexes {:tokens {:kind :late-interaction :fields [:label] :model (fake-model)}}))

(defn- li-graph
  "Concepts A..E whose late-interaction scores are li-values."
  [ctx]
  (let [graph (h/graph ctx)]
    (doseq [label (sort (keys li-values))]
      (h/ok! (o/create-concept! ctx graph {:uri (str "urn:" (str/lower-case label)) :label label
                                           :description (str "about " label)})))
    graph))

(deftest a-floor-drops-a-signals-candidates-below-it-and-keeps-one-equal-to-it
  (on-every-store [base]
    (let [ctx (late-ctx base)
          graph (li-graph ctx)
          search (fn [request] (o/search ctx graph (merge {:query-text "q" :limit 10} request)))
          li-only {:signals #{:late-interaction}}]
      (is (= ["urn:a" "urn:b" "urn:c" "urn:d" "urn:e"] (uris (search li-only))) "unfloored")
      (is (= ["urn:a" "urn:b" "urn:c"] (uris (search (assoc li-only :min-scores {:late-interaction 0.0}))))
          "below the floor is dropped; equal to it stays")
      (is (= ["urn:a" "urn:b"] (uris (search (assoc li-only :min-scores {:late-interaction 0.0000001}))))
          "a score equal to 0.0 is below a floor above it")
      (testing "fused with another signal, the floor changes no other candidate's contribution"
        (let [fused {:query-text "about E" :signals #{:late-interaction :lexical}}
              rrf (fn [& ranks] (reduce + (map #(/ 1.0 (+ 60 %)) ranks)))
              scores (fn [results] (into {} (map (juxt :uri :score)) results))
              close? (fn [expected actual]
                       (and (= (set (keys expected)) (set (keys actual)))
                            (every? (fn [[k v]] (< (Math/abs (- v (actual k))) 1e-12)) expected)))
              unfloored (search fused)
              floored (search (assoc fused :min-scores {:late-interaction 0.0}))]
          (is (close? {"urn:a" (rrf 1 2) "urn:b" (rrf 2 3) "urn:c" (rrf 3 4) "urn:d" (rrf 4 5) "urn:e" (rrf 5 1)}
                      (scores unfloored)))
          (is (close? {"urn:a" (rrf 1 2) "urn:b" (rrf 2 3) "urn:c" (rrf 3 4) "urn:d" (rrf 5) "urn:e" (rrf 1)}
                      (scores floored))
              "the dropped candidates keep their lexical contribution only; the rest are unchanged")
          (is (= ["urn:a" "urn:b" "urn:c" "urn:e" "urn:d"] (uris floored))))))))

(deftest a-window-keeps-a-signals-top-candidates-and-the-rest-get-no-contribution-from-it
  (on-every-store [base]
    (let [ctx (late-ctx base)
          graph (li-graph ctx)
          search (fn [request] (o/search ctx graph (merge {:query-text "about E" :limit 10} request)))
          rrf (fn [& ranks] (reduce + (map #(/ 1.0 (+ 60 %)) ranks)))
          scores (fn [results] (into {} (map (juxt :uri :score)) results))]
      (is (= ["urn:a" "urn:b"] (uris (search {:signals #{:late-interaction} :windows {:late-interaction 2}}))))
      (testing "fused, the candidate ranked 3rd by the windowed signal has only its lexical contribution"
        (let [windowed (scores (search {:signals #{:late-interaction :lexical} :windows {:late-interaction 2}}))
              expected {"urn:a" (rrf 1 2) "urn:b" (rrf 2 3) "urn:c" (rrf 4) "urn:d" (rrf 5) "urn:e" (rrf 1)}]
          (is (= (set (keys expected)) (set (keys windowed))))
          (is (every? (fn [[uri v]] (< (Math/abs (- v (windowed uri))) 1e-12)) expected))))
      (testing "a window as large as the signal changes nothing"
        (is (= (search {:signals #{:late-interaction :lexical}})
               (search {:signals #{:late-interaction :lexical} :windows {:late-interaction 5 :lexical 50}}))))
      (testing "the floor applies before the window"
        (is (= ["urn:a" "urn:b" "urn:c"]
               (uris (search {:signals #{:late-interaction} :min-scores {:late-interaction 0.0}
                              :windows {:late-interaction 4}}))))))))

(deftest a-search-with-a-floor-and-a-window-agrees-with-composing-expand-late-interaction-and-fuse-by-hand
  (on-every-store [base]
    (let [ctx (late-ctx base)
          graph (li-graph ctx)
          near "urn:fixture:near" other "urn:fixture:other"]
      (h/ok! (o/register-predicate! ctx graph {:predicate near :policy {}}))
      (h/ok! (o/register-predicate! ctx graph {:predicate other :policy {}}))
      (doseq [[from to predicate] [["a" "b" near] ["a" "c" near] ["b" "d" near] ["c" "e" near] ["e" "d" other] ["d" "a" other]]]
        (h/ok! (o/create-relationship! ctx {:source-ontology-id graph :source-uri (str "urn:" from)
                                            :target-ontology-id graph :target-uri (str "urn:" to) :predicate predicate})))
      (doseq [window [1 2 3 4]]
        (let [graph-options {:properties [near] :direction :both :decay 0.6 :max-depth 2 :min-activation 0.01
                             :weights {near 0.8}}
              seeds ["urn:e"]
              by-search (o/search ctx graph {:query-text "q" :seed-uris seeds :signals #{:graph :late-interaction}
                                             :graph-options graph-options
                                             :min-scores {:late-interaction 0.0}
                                             :windows {:graph window :late-interaction window} :limit 10})
              graph-list (->> (h/ok! (o/expand ctx graph (assoc graph-options :seeds seeds :max-results window)))
                              (mapv #(select-keys % [:uri :ontology-id])))
              li-list (->> (o/search ctx graph {:query-text "q" :signals #{:late-interaction} :limit window})
                           (filter #(>= (get-in % [:signal-scores :late-interaction]) 0.0))
                           (mapv #(select-keys % [:uri :ontology-id])))
              by-hand (o/fuse {:graph graph-list :embedding li-list})]
          (testing (str "window " window)
            (is (= (uris by-hand) (uris by-search))
                (str "search: " (pr-str (uris by-search)) " by hand: " (pr-str (uris by-hand))))
            (is (seq by-search))))))))

(deftest every-rejection-names-the-option
  (h/with-context [ctx]
    (let [graph (li-graph (late-ctx ctx))
          ctx (late-ctx ctx)
          refused (fn [request] (o/search ctx graph (merge {:query-text "timber" :signals #{:lexical}} request)))
          names? (fn [result option & fragments]
                   (and (= :cognitect.anomalies/incorrect (category result))
                        (str/includes? (pr-str result) (name option))
                        (every? #(str/includes? (pr-str result) %) fragments)))]
      (doseq [option [:min-scores :windows]]
        (testing (name option)
          (let [good (if (= option :windows) 1 0.5)]
            (is (names? (refused {option {:lexcial good}}) option "lexcial") "an unknown signal is named")
            (is (names? (refused {option [:lexical good]}) option) "not a map")
            (is (names? (refused {option {:lexical "x"}}) option) "non-numeric")
            (is (names? (refused {option {:lexical nil}}) option) "nil"))))
      (doseq [bad [Double/NaN Double/POSITIVE_INFINITY Double/NEGATIVE_INFINITY]]
        (is (names? (refused {:min-scores {:lexical bad}}) :min-scores) (str "non-finite " bad)))
      (doseq [bad [0 -1 1.5 Double/NaN Double/POSITIVE_INFINITY]]
        (is (names? (refused {:windows {:lexical bad}}) :windows) (str "window " bad)))
      (is (not= :cognitect.anomalies/incorrect (category (refused {:min-scores {:lexical -2.5 :graph 0}
                                                                  :windows {:lexical 3}})))
          "valid values, including a negative floor and a floor on a signal the search does not run"))))

(deftest score-texts-reports-the-rows-of-the-querys-encoding
  (let [rows (fn [n] (vec (repeat n (float-array [1.0 0.0]))))
        model (fn [n truncation]
                (reify li/LateInteractionModel
                  (model-id [_] "rows")
                  (encode-documents [_ texts]
                    (mapv (fn [_] [{:rows [(float-array [1.0 0.0])] :skip (boolean-array 1)}]) texts))
                  (encode-query [_ _] (cond-> {:rows (rows n)} truncation (assoc :truncation truncation)))))
        report {:query-token-count 40 :maximum-query-tokens 32 :truncated? true :discarded-token-count 8}]
    (doseq [n [1 3 7]]
      (is (= n (:query-rows (li/score-texts (model n nil) "q" ["a" "b"]))) "without a truncation report")
      (let [result (li/score-texts (model n report) "q" ["a"])]
        (is (= n (:query-rows result)) "with a truncation report")
        (is (= report (:truncation result)))))
    (is (= 3 (:query-rows (li/score-texts (model 3 nil) "q" []))) "with no texts")
    (is (= 3 (count (:rows (li/encode-query (model 3 nil) "q")))))))
