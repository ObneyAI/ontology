(ns ai.obney.ontology.index-changes-test
  "An index catch-up stores only what changed since its checkpoint, and every process that
   shares the index sees the same entries. Derived from CheckpointedCatchUp and BoundedReads."
  (:require [clojure.set :as set]
            [clojure.test :refer [deftest is testing]]
            [ai.obney.ontology.embedder :as embedder]
            [ai.obney.ontology.index-store :as index-store]
            [ai.obney.ontology.interface :as o]
            [ai.obney.ontology.support :as h]))

(defn- counting-embedder [calls]
  (reify embedder/Embedder
    (model-id [_] "counting")
    (embed-texts [_ texts] (swap! calls + (count texts)) (mapv (fn [t] [(double (count t)) 1.0]) texts))))

(defn- temp-root []
  (.toFile (java.nio.file.Files/createTempDirectory "ontology-index-changes-" (make-array java.nio.file.attribute.FileAttribute 0))))

(defn- recording-store
  "A directory store that records the size of every write handed to it: :generation with its
   entry count, or :changes with its upsert and removal counts."
  [root writes]
  (let [store (index-store/directory-index-store root)]
    (reify index-store/IndexStore
      (read-snapshot [_ key] (index-store/read-snapshot store key))
      (write-generation! [_ key snapshot]
        (swap! writes conj [:generation (count (:entries snapshot))])
        (index-store/write-generation! store key snapshot))
      (append-changes! [_ key changes]
        (swap! writes conj [:changes (count (:upserts changes)) (count (:removals changes))])
        (index-store/append-changes! store key changes))
      (with-key-lock [_ key f] (index-store/with-key-lock store key f)))))

(defn- indexed [ctx store calls store-id]
  (assoc ctx :ontology/store-id store-id :ontology/index-store store
         :ontology/indexes {:vectors {:kind :vector :fields [:label] :embedder (counting-embedder calls)}}))

(defn- add! [ctx graph uri label]
  (h/ok! (o/create-concept! ctx graph {:uri uri :label label :description "d"})))

(defn- uris [ctx graph query]
  (set (map :uri (o/search ctx graph {:query-text query :signals #{:embedding} :freshness :available :limit 1000}))))

(deftest a-catch-up-stores-only-what-changed
  (h/with-context [base]
    (let [writes (atom [])
          ctx (indexed base (recording-store (temp-root) writes) (atom 0) (random-uuid))
          graph (h/graph ctx)
          id #(:concept-id (o/get-concept-by-uri ctx graph %))]
      (dotimes [i 50] (add! ctx graph (str "urn:c" i) (str "Concept " i)))
      (h/ok! (o/catch-up-index! ctx graph :vectors))
      (testing "a new concept"
        (reset! writes [])
        (add! ctx graph "urn:new" "New concept")
        (h/ok! (o/catch-up-index! ctx graph :vectors))
        (is (= [[:changes 1 0]] @writes)))
      (testing "a rename"
        (reset! writes [])
        (h/ok! (o/rename-concept! ctx graph (id "urn:c1") {:new-uri "urn:renamed"}))
        (h/ok! (o/catch-up-index! ctx graph :vectors))
        (is (= [[:changes 1 1]] @writes)))
      (testing "a deletion"
        (reset! writes [])
        (h/ok! (o/delete-concept! ctx graph (id "urn:c2") {}))
        (h/ok! (o/catch-up-index! ctx graph :vectors))
        (is (= [[:changes 0 1]] @writes)))
      (testing "a change that leaves every covered text as it was still records the checkpoint"
        (reset! writes [])
        (h/ok! (o/update-concept! ctx graph (id "urn:c3") {:changes {:attributes {:k 1}}}))
        (let [{:keys [checkpoint]} (h/ok! (o/catch-up-index! ctx graph :vectors))]
          (is (every? #(= :changes (first %)) @writes))
          (is (= checkpoint (:checkpoint (o/index-status ctx graph :vectors))))))
      (is (= 50 (:indexed (o/index-status ctx graph :vectors))))
      (is (= #{"urn:new" "urn:renamed"} (set/intersection #{"urn:new" "urn:renamed" "urn:c1" "urn:c2"} (uris ctx graph "Concept")))))))

(deftest every-process-sees-the-changes-another-wrote
  (h/with-context [base]
    (let [root (temp-root) store-id (random-uuid)
          a (indexed base (index-store/directory-index-store root) (atom 0) store-id)
          b (indexed base (index-store/directory-index-store root) (atom 0) store-id)
          graph (h/graph a)]
      (dotimes [i 10] (add! a graph (str "urn:c" i) (str "Concept " i)))
      (h/ok! (o/catch-up-index! a graph :vectors))
      (is (= 10 (count (uris b graph "Concept"))) "the other process reads the generation")
      (add! a graph "urn:new" "New concept")
      (h/ok! (o/catch-up-index! a graph :vectors))
      (is (contains? (uris b graph "New") "urn:new") "and the changes written after it")
      (h/ok! (o/delete-concept! a graph (:concept-id (o/get-concept-by-uri a graph "urn:c0")) {}))
      (h/ok! (o/catch-up-index! b graph :vectors))
      (is (not (contains? (uris a graph "Concept") "urn:c0")) "changes written by either process reach the other")
      (is (= (o/index-status a graph :vectors) (o/index-status b graph :vectors))))))

(deftest changes-are-folded-into-a-new-generation
  (h/with-context [base]
    (let [root (temp-root)
          writes (atom [])
          ctx (indexed base (recording-store root writes) (atom 0) (random-uuid))
          graph (h/graph ctx)]
      (add! ctx graph "urn:first" "First")
      (h/ok! (o/catch-up-index! ctx graph :vectors))
      (dotimes [i 200]
        (add! ctx graph (str "urn:c" i) (str "Concept " i))
        (h/ok! (o/catch-up-index! ctx graph :vectors)))
      (is (= 201 (:indexed (o/index-status ctx graph :vectors))))
      (is (= 201 (count (uris ctx graph "Concept First"))))
      (let [generation-dirs (->> (file-seq root) (filter #(and (.isDirectory %) (re-matches #"gen-\d+" (.getName %)))))]
        (is (<= (count generation-dirs) 2) "only the newest two generations are kept")
        (is (every? #(< (count (.listFiles %)) 200) generation-dirs) "a generation holds a bounded number of change files")))))

(deftest a-new-concept-whose-text-is-already-indexed-reuses-its-vector
  (h/with-context [base]
    (let [calls (atom 0)
          ctx (indexed base (index-store/directory-index-store (temp-root)) calls (random-uuid))
          graph (h/graph ctx)]
      (add! ctx graph "urn:a" "Same text")
      (h/ok! (o/catch-up-index! ctx graph :vectors))
      (add! ctx graph "urn:b" "Same text")
      (h/ok! (o/catch-up-index! ctx graph :vectors))
      (is (= 1 @calls) "the second concept's text was embedded already"))))

(deftest a-class-declaration-recomputes-coverage
  (h/with-context [base]
    (let [ctx (-> (indexed base (index-store/directory-index-store (temp-root)) (atom 0) (random-uuid))
                  (assoc-in [:ontology/indexes :vectors :classes] ["Tool"]))
          graph (h/graph ctx)]
      (h/ok! (o/create-concept! ctx graph {:uri "urn:saw" :label "Saw" :description "d" :entity-type "Saw"}))
      (h/ok! (o/catch-up-index! ctx graph :vectors))
      (is (= 0 (:indexed (o/index-status ctx graph :vectors))) "Saw is not yet a kind of Tool")
      (h/ok! (o/declare-class! ctx graph {:class "Tool"}))
      (h/ok! (o/declare-class! ctx graph {:class "Saw" :super-classes ["Tool"]}))
      (h/ok! (o/catch-up-index! ctx graph :vectors))
      (is (= 1 (:indexed (o/index-status ctx graph :vectors))) "declaring Saw a Tool brings the saw into the index"))))
