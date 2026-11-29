(ns ai.obney.ontology.index-layer-more-test
  "Concurrency, generation and coverage behaviour of derived indexes. Derived from
   CheckpointedCatchUp and DerivedIndexes."
  (:require [clojure.test :refer [deftest is]]
            [ai.obney.grain.event-store-v3.interface :as es]
            [ai.obney.ontology.embedder :as embedder]
            [ai.obney.ontology.index-store :as index-store]
            [ai.obney.ontology.interface :as o]
            [ai.obney.ontology.support :as h]))

(defn- counting-embedder [calls]
  (reify embedder/Embedder
    (model-id [_] "counting")
    (embed-texts [_ texts]
      (swap! calls + (count texts))
      (mapv (fn [text] [(double (count text)) 1.0]) texts))))

(defn- temp-root []
  (.toFile (java.nio.file.Files/createTempDirectory "ontology-index-more-" (make-array java.nio.file.attribute.FileAttribute 0))))

(defn- indexed [ctx root store calls store-id]
  (assoc ctx :ontology/store-id store-id :ontology/index-store store
         :ontology/indexes {:vectors {:kind :vector :fields [:label :description] :embedder (counting-embedder calls)}}))

(defn- graph-events [ctx]
  (into [] (es/read (:event-store ctx) {:tenant-id (:tenant-id ctx) :types o/graph-event-types})))

(defn- key-of [ctx graph]
  {:store-id (:ontology/store-id ctx) :tenant-id (:tenant-id ctx) :ontology-id graph :index-id :vectors})

(deftest two-threads-catching-up-one-index-apply-each-change-once
  (h/with-context [base]
    (let [root (temp-root)
          store-id (random-uuid)
          calls (atom 0)
          a (indexed base root (index-store/directory-index-store root) calls store-id)
          b (indexed base root (index-store/directory-index-store root) calls store-id)
          graph (h/graph a)]
      (dotimes [i 25] (h/ok! (o/create-concept! a graph {:uri (str "urn:c" i) :label (str "Concept " i) :description (str "text " i)})))
      (let [events (graph-events a)
            start (java.util.concurrent.CyclicBarrier. 2)
            run (fn [ctx] (future (.await start)
                                  (vec (repeatedly 6 #(h/ok! (o/catch-up-index! ctx graph :vectors))))))
            results (mapcat deref [(run a) (run b)])
            checkpoints (map :checkpoint (sort-by :applied results))]
        (is (= (count events)
               (reduce + (map :applied results)))
            "each change was applied once across both threads")
        (is (= 25 @calls) "each concept's text was embedded once")
        (is (= #{(:event/id (last events))} (set (remove nil? checkpoints))) "every run ended at the last change")
        (is (= (:event/id (last events)) (:checkpoint (h/ok! (o/catch-up-index! a graph :vectors)))))))))

(deftest a-reader-during-a-catch-up-never-sees-a-half-written-generation
  (h/with-context [base]
    (let [root (temp-root)
          store (index-store/directory-index-store root)
          calls (atom 0)
          ctx (indexed base root store calls (random-uuid))
          graph (h/graph ctx)
          concept-events (atom [])
          stop (atom false)
          reader (future (loop [seen []]
                           (let [snapshot (index-store/read-snapshot store (-> (#'ai.obney.ontology.core.index-layer/resolve-index ctx graph :vectors) :key))
                                 seen (cond-> seen snapshot (conj snapshot))]
                             (if @stop seen (recur seen)))))]
      (dotimes [i 30]
        (h/ok! (o/create-concept! ctx graph {:uri (str "urn:c" i) :label (str "Concept " i) :description "d"}))
        (h/ok! (o/catch-up-index! ctx graph :vectors)))
      (reset! stop true)
      (let [snapshots @reader
            order (mapv :event/id (graph-events ctx))
            concepts-up-to (fn [checkpoint]
                             (count (filter #(= :ontology/concept-created (:event/type %))
                                            (take (inc (.indexOf order checkpoint)) (graph-events ctx)))))]
        (is (seq snapshots) "the reader read while the writer worked")
        (is (every? #(= (concepts-up-to (:checkpoint %)) (count (:entries %))) snapshots)
            "every snapshot holds exactly the entries its checkpoint implies")))))

(deftest only-the-newest-two-generations-are-kept
  (h/with-context [base]
    (let [root (temp-root)
          ctx (indexed base root (index-store/directory-index-store root) (atom 0) (random-uuid))
          graph (h/graph ctx)]
      (dotimes [i 6]
        (h/ok! (o/create-concept! ctx graph {:uri (str "urn:c" i) :label (str "C" i) :description "d"}))
        (h/ok! (o/catch-up-index! ctx graph :vectors)))
      (let [generations (->> (file-seq root) (filter #(.isDirectory %)) (filter #(re-matches #"gen-\d+" (.getName %))))]
        (is (= 2 (count generations)))
        (is (= 6 (count (:entries (index-store/read-snapshot (:ontology/index-store ctx)
                                                             (-> (#'ai.obney.ontology.core.index-layer/resolve-index ctx graph :vectors) :key))))))))))

(deftest a-class-redeclaration-changes-coverage
  (h/with-context [base]
    (let [root (temp-root)
          calls (atom 0)
          ctx (-> (indexed base root (index-store/directory-index-store root) calls (random-uuid))
                  (assoc-in [:ontology/indexes :vectors :classes] ["Tool"]))
          graph (h/graph ctx)
          covered #(->> (index-store/read-snapshot (:ontology/index-store ctx)
                                                   (-> (#'ai.obney.ontology.core.index-layer/resolve-index ctx graph :vectors) :key))
                        :entries keys (map second) set)]
      (h/ok! (o/declare-class! ctx graph {:class "Tool"}))
      (h/ok! (o/declare-class! ctx graph {:class "Hammer"}))
      (h/ok! (o/create-concept! ctx graph {:uri "urn:claw" :label "Claw" :description "d" :entity-type "Hammer"}))
      (h/ok! (o/catch-up-index! ctx graph :vectors))
      (is (= #{} (covered)) "a Hammer is not yet a Tool")
      (h/ok! (o/update-class! ctx graph {:class "Hammer" :super-classes ["Tool"]}))
      (h/ok! (o/catch-up-index! ctx graph :vectors))
      (is (= #{"urn:claw"} (covered)) "the redeclaration brought the concept under the index")
      (h/ok! (o/update-class! ctx graph {:class "Hammer" :super-classes []}))
      (h/ok! (o/catch-up-index! ctx graph :vectors))
      (is (= #{} (covered)) "and removing the superclass takes it out again"))))

(deftest tenants-sharing-an-ontology-id-keep-separate-snapshots
  (h/with-context [base]
    (let [root (temp-root)
          store-id (random-uuid)
          shared-id (random-uuid)
          make (fn [ctx]
                 (let [c (indexed ctx root (index-store/directory-index-store root) (atom 0) store-id)]
                   (h/ok! (o/create-ontology! c {:name "Shared" :ontology-id shared-id}))
                   c))
          a (make base)
          b (make (assoc base :tenant-id (random-uuid)))]
      (h/ok! (o/create-concept! a shared-id {:uri "urn:saw" :label "Saw" :description "d"}))
      (h/ok! (o/create-concept! b shared-id {:uri "urn:glue" :label "Glue" :description "d"}))
      (h/ok! (o/create-concept! b shared-id {:uri "urn:nail" :label "Nail" :description "d"}))
      (h/ok! (o/catch-up-index! a shared-id :vectors))
      (h/ok! (o/catch-up-index! b shared-id :vectors))
      (is (= 1 (:indexed (o/index-status a shared-id :vectors))) "a's snapshot was not replaced by b's")
      (is (= 2 (:indexed (o/index-status b shared-id :vectors)))))))
