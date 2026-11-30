(ns ai.obney.ontology.support
  (:require [ai.obney.ontology.interface :as o]
            [ai.obney.grain.event-store-v3.interface :as es]
            [ai.obney.grain.command-processor-v2.interface :as cp]
            [ai.obney.grain.time.interface :as time]
            [ai.obney.ontology.embedder :as embedder]
            [ai.obney.ontology.index-store :as index-store]
            [clojure.string :as str]))

(defn anomaly? [x] (some? (:cognitect.anomalies/category x)))
(defn ok! [x] (when (anomaly? x) (throw (ex-info "Fixture command failed" x))) x)
(defn context [] {:event-store (es/start {:conn {:type :in-memory} :event-pubsub nil :logger nil})
                  :tenant-id (random-uuid)})
(defmacro with-context [[ctx] & body]
  `(let [~ctx (context)] (try ~@body (finally (es/stop (:event-store ~ctx))))))
(defn graph [ctx] (:ontology-id (ok! (o/create-ontology! ctx {:name "Fixture" :scope :domain :base-uri "urn:fixture:"}))))
(defn concept [uri] {:uri uri :label uri :description (str "Description " uri) :scope :domain})
(defn add! [ctx oid uri] (ok! (o/create-concept! ctx oid (concept uri))))
(defn request [ctx oid concepts]
  {:contribution-id (random-uuid) :expected-revision (o/get-revision ctx oid)
   :source {:source-id (random-uuid) :content-hash "fixture"} :concepts concepts})
(defn graph-events [ctx]
  (into [] (es/read (:event-store ctx) {:tenant-id (:tenant-id ctx) :types o/graph-event-types})))
(defn send! [ctx name params id]
  (let [r (cp/process-command (assoc ctx :command (merge params {:command/name name :command/id id
                                                               :command/timestamp (time/now)})))]
    (if (anomaly? r) r (:command-result/data r))))
(defn capture [ctx oid]
  {:snapshot (o/export-snapshot ctx oid) :sources (o/get-sources ctx oid)
   :contributions (o/get-contributions ctx oid) :events (graph-events ctx)})
(defn stable-export
  "An export's statements without the identifiers a graph draws at random: two graphs built the same
   way export the same statements apart from these."
  [snapshot]
  (into [] (remove #(or (re-find #"urn:ai\.obney\.ontology:conceptId" %)
                        (re-find #"urn:ai\.obney\.ontology:relationship:" %)))
        (str/split-lines (:ttl-output snapshot))))
(defn stable-snapshot
  "An export's stable statements and its statement count, which random identifiers do not change."
  [snapshot]
  {:statements (stable-export snapshot) :triple-count (:triple-count snapshot)})
(defn rejected? [f]
  (try (anomaly? (f)) (catch clojure.lang.ExceptionInfo _ true)))
(defn replay!
  "Replay a store's graph history into another, one append per original append: an
   ontology's revision counts appends, so a faithful replay keeps each boundary."
  [ctx target]
  (let [history (into [] (es/read (:event-store ctx) {:tenant-id (:tenant-id ctx)
                                                      :types (conj o/graph-event-types :grain/tx)}))]
    (loop [pending [] remaining history]
      (when-let [event (first remaining)]
        (if (= :grain/tx (:event/type event))
          (do (when (seq pending)
                (ok! (es/append (:event-store target)
                                {:tenant-id (:tenant-id target)
                                 :events (mapv #(dissoc % :event/id :event/timestamp) pending)})))
              (recur [] (rest remaining)))
          (recur (conj pending event) (rest remaining)))))))

(defn text-embedder
  "An embedder that gives each text of `vectors` its vector, and any other text `fallback`."
  [model vectors fallback]
  (reify embedder/Embedder
    (model-id [_] model)
    (embed-texts [_ texts] (mapv #(get vectors % fallback) texts))))

(defn failing-embedder
  "An embedder whose every call throws `failure`."
  [failure]
  (reify embedder/Embedder
    (model-id [_] "fixture-failing")
    (embed-texts [_ _] (throw failure))))

(defn counting-embedder
  "An embedder that counts the texts it is asked to embed in `calls`, giving each `vector`."
  [calls vector]
  (reify embedder/Embedder
    (model-id [_] "fixture-counting")
    (embed-texts [_ texts] (swap! calls + (count texts)) (mapv (constantly vector) texts))))

(defn with-vector-index
  "ctx with a stable store identity, a directory index store and one vector index (`:meaning`
   unless :index says otherwise) over :fields (`[:label]`), whose embedder gives each text of
   `vectors` its vector and any other text :fallback (`[0.0 0.0 1.0]`). :embedder replaces that
   embedder."
  [ctx vectors & {:keys [index fields model fallback embedder]
                  :or {index :meaning fields [:label] model "fixture-text-vectors" fallback [0.0 0.0 1.0]}}]
  (-> ctx
      (assoc :ontology/store-id (random-uuid)
             :ontology/index-store (index-store/directory-index-store
                                    (.toFile (java.nio.file.Files/createTempDirectory
                                              "ontology-fixture-" (make-array java.nio.file.attribute.FileAttribute 0)))))
      (assoc-in [:ontology/indexes index]
                {:kind :vector :fields fields :embedder (or embedder (text-embedder model vectors fallback))})))
