(ns ai.obney.ontology.index-processor-test
  "A Grain todo processor that keeps derived indexes caught up as the graph changes, through the
   same checkpointed catch-up a search uses. Derived from CheckpointedCatchUp."
  (:require [clojure.test :refer [deftest is]]
            [ai.obney.grain.event-store-v3.interface :as es]
            [ai.obney.grain.event-store-sqlite-v3.interface]
            [ai.obney.grain.todo-processor-v2.interface :as tp]
            [ai.obney.ontology.embedder :as embedder]
            [ai.obney.ontology.index-store :as index-store]
            [ai.obney.ontology.interface :as o]
            [ai.obney.ontology.support :as h]))

(defn- counting-embedder
  "Counts embedded texts in `calls`. While `failing` holds true, every call throws and counts an
   attempt instead."
  ([calls] (counting-embedder calls (atom false) (atom 0)))
  ([calls failing attempts]
   (reify embedder/Embedder
     (model-id [_] "counting")
     (embed-texts [_ texts]
       (swap! attempts inc)
       (when @failing (throw (ex-info "the embedder is down" {})))
       (swap! calls + (count texts))
       (mapv (fn [text] [(double (count text)) 1.0]) texts)))))

(defn- temp-root []
  (.toFile (java.nio.file.Files/createTempDirectory "ontology-index-processor-" (make-array java.nio.file.attribute.FileAttribute 0))))

(defn- index-context [ctx root store-id embedder]
  (assoc ctx
         :ontology/store-id store-id
         :ontology/index-store (index-store/directory-index-store root)
         :ontology/indexes {:vectors {:kind :vector :fields [:label :description] :embedder embedder}}))

(defn- host-context [ctx] (select-keys ctx [:ontology/store-id :ontology/index-store :ontology/indexes]))

(defn- graph-events [ctx]
  (into [] (es/read (:event-store ctx) {:tenant-id (:tenant-id ctx) :types o/graph-event-types})))

(defn- settled? [pred]
  (loop [tries 0]
    (cond (pred) true
          (> tries 400) false
          :else (do (Thread/sleep 50) (recur (inc tries))))))

(defn- caught-up? [ctx graph]
  #(= (:event/id (last (graph-events ctx))) (:checkpoint (o/index-status ctx graph :vectors))))

(defn- with-registered-processor
  "Register the index processor under a fresh name for the duration of `f`."
  [handler f]
  (let [processor-name (keyword "ontology-index-processor-test" (str "indexes-" (random-uuid)))]
    (tp/register-processor! processor-name handler {:topics o/graph-event-types})
    (try (f) (finally (swap! tp/processor-registry* dissoc processor-name)))))

(defn- poller [ctx]
  (tp/start-tenant-poller {:event-store (:event-store ctx) :tenant-ids #{(:tenant-id ctx)}
                           :context (host-context ctx) :poll-interval-ms 25}))

(defn- add! [ctx graph uri text]
  (h/ok! (o/create-concept! ctx graph {:uri uri :label uri :description text})))

(deftest a-processor-keeps-an-index-caught-up-as-the-graph-changes
  (h/with-context [base]
    (let [calls (atom 0)
          ctx (index-context base (temp-root) (random-uuid) (counting-embedder calls))
          graph (h/graph ctx)]
      (with-registered-processor (o/index-processor)
        (fn []
          (let [running (poller ctx)]
            (try
              (add! ctx graph "urn:saw" "a saw")
              (add! ctx graph "urn:glue" "some glue")
              (add! ctx graph "urn:nail" "a nail, a nail")
              (is (settled? (caught-up? ctx graph)) "the processor absorbed every change without a search")
              (is (= 3 (:indexed (o/index-status ctx graph :vectors))))
              (is (= 3 @calls) "each text was embedded once")
              (is (some #{"urn:nail"} (map :uri (o/search ctx graph {:query-text "nail" :signals #{:embedding} :freshness :available}))))
              (finally (tp/stop-tenant-poller running)))))))))

(deftest a-change-received-twice-is-absorbed-once
  (h/with-context [base]
    (let [calls (atom 0)
          ctx (index-context base (temp-root) (random-uuid) (counting-embedder calls))
          graph (h/graph ctx)
          handler (o/index-processor)]
      (add! ctx graph "urn:saw" "a saw")
      (let [event (last (graph-events ctx))
            deliver! (fn [] (let [result (handler (assoc ctx :event event))]
                              (is (not (:cognitect.anomalies/category result)))
                              (when-let [effect (:result/effect result)] (effect))))]
        (deliver!)
        (let [embedded @calls checkpoint (:checkpoint (o/index-status ctx graph :vectors))]
          (is (= 1 embedded))
          (is (= (:event/id event) checkpoint))
          (deliver!)
          (is (= embedded @calls) "the second delivery embedded nothing")
          (is (= checkpoint (:checkpoint (o/index-status ctx graph :vectors))) "and left the checkpoint where it was"))))))

(deftest two-processes-keep-one-index-without-double-applying
  (let [file (.toFile (java.nio.file.Files/createTempFile "ontology-index-processor-" ".sqlite" (make-array java.nio.file.attribute.FileAttribute 0)))
        open #(es/start {:conn {:type :sqlite :database-file (.getAbsolutePath file)} :event-pubsub nil :logger nil})
        store-a (open) store-b (open)
        tenant (random-uuid) store-id (random-uuid) root (temp-root)
        calls-a (atom 0) calls-b (atom 0)
        a (index-context {:event-store store-a :tenant-id tenant} root store-id (counting-embedder calls-a))
        b (index-context {:event-store store-b :tenant-id tenant} root store-id (counting-embedder calls-b))]
    (try
      (let [graph (h/graph a)]
        (with-registered-processor (o/index-processor)
          (fn []
            (let [pollers [(poller a) (poller b)]
                  sampling (atom true)
                  samples (future (loop [seen []]
                                    (if @sampling
                                      (recur (conj seen (:checkpoint (o/index-status a graph :vectors))))
                                      seen)))]
              (try
                (dotimes [i 30] (add! a graph (str "urn:c" i) (str "text " i)))
                (h/ok! (o/rename-concept! a graph (:concept-id (o/get-concept-by-uri a graph "urn:c0")) {:new-uri "urn:renamed"}))
                (h/ok! (o/delete-concept! a graph (:concept-id (o/get-concept-by-uri a graph "urn:c1")) {}))
                (is (settled? (caught-up? a graph)) "both processes together caught the index up")
                (reset! sampling false)
                (let [position (into {} (map-indexed (fn [i e] [(:event/id e) i])) (graph-events a))
                      positions (map position (remove nil? @samples))]
                  (is (= 30 (+ @calls-a @calls-b)) "each text was embedded once across both processes")
                  (is (= 29 (:indexed (o/index-status b graph :vectors))) "the deleted concept left the index")
                  (is (some #{"urn:renamed"} (map :uri (o/search b graph {:query-text "text 0" :signals #{:embedding} :freshness :available}))))
                  (is (every? some? positions) "every sampled checkpoint is a graph change")
                  (is (apply <= 0 positions) "the checkpoint never moved backwards"))
                (finally (reset! sampling false)
                         (run! tp/stop-tenant-poller pollers)))))))
      (finally
        (es/stop store-a) (es/stop store-b)
        (doseq [suffix ["" "-wal" "-shm" "-journal"]] (.delete (java.io.File. (str (.getAbsolutePath file) suffix))))))))

(deftest a-failed-catch-up-is-made-up-by-a-later-change
  (h/with-context [base]
    (let [calls (atom 0) failing (atom true) attempts (atom 0)
          ctx (index-context base (temp-root) (random-uuid) (counting-embedder calls failing attempts))
          graph (h/graph ctx)]
      (with-registered-processor (o/index-processor)
        (fn []
          (let [running (poller ctx)]
            (try
              (is (settled? (caught-up? ctx graph)) "the processor absorbed the ontology's creation, which has no text")
              (let [before (count (graph-events ctx))
                    checkpoint (:checkpoint (o/index-status ctx graph :vectors))]
                (add! ctx graph "urn:saw" "a saw")
                (is (settled? #(pos? @attempts)) "the processor tried to catch up")
                (is (= checkpoint (:checkpoint (o/index-status ctx graph :vectors))) "and the failure left the index where it was")
                (is (= (inc before) (count (graph-events ctx))) "with no graph event written for the failure"))
              (reset! failing false)
              (add! ctx graph "urn:glue" "some glue")
              (is (settled? (caught-up? ctx graph)))
              (is (= 2 (:indexed (o/index-status ctx graph :vectors))) "the later catch-up absorbed the missed change")
              (finally (tp/stop-tenant-poller running)))))))))

(deftest a-processor-catches-up-only-the-indexes-it-names
  (h/with-context [base]
    (let [ctx (-> (index-context base (temp-root) (random-uuid) (counting-embedder (atom 0)))
                  (assoc-in [:ontology/indexes :other] {:kind :vector :fields [:label] :embedder (counting-embedder (atom 0))}))
          graph (h/graph ctx)]
      (add! ctx graph "urn:saw" "a saw")
      (let [result ((o/index-processor {:indexes [:vectors]}) (assoc ctx :event (last (graph-events ctx))))]
        ((:result/effect result))
        (is (some? (:checkpoint (o/index-status ctx graph :vectors))))
        (is (nil? (:checkpoint (o/index-status ctx graph :other))))))))

(deftest a-change-outside-any-ontology-is-ignored
  (h/with-context [base]
    (let [ctx (index-context base (temp-root) (random-uuid) (counting-embedder (atom 0)))
          result ((o/index-processor) (assoc ctx :event {:event/id (random-uuid) :event/type :host/something-else}))]
      (is (map? result) "the handler answers Grain with a result, never nil")
      (is (not (:cognitect.anomalies/category result)))
      (is (nil? (:result/effect result)) "and does no index work"))))
