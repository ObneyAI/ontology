(ns ai.obney.ontology.core.projection
  "Scoped access to Grain's registered reducers and incremental projection engine."
  (:require [ai.obney.grain.read-model-processor-v2.interface :as rmp]
            [ai.obney.grain.event-store-v3.interface :as es]
            [ai.obney.grain.event-store-v3.interface.protocol :as event-protocol]
            [ai.obney.grain.kv-store.interface.protocol :as kv]
            [clj-uuid :as uuid]))

(def projection-generation
  "Raise it whenever any reducer's output changes, so a projection cached by an earlier lib is
   never read by a later one. It is part of every projection's cache scope."
  7)

(def ^:private no-l2
  (reify kv/KVStore
    (start [this] this) (stop [this] this)
    (read-snapshot [_ f] (f (constantly nil)))
    (get! [_ _] nil) (put! [_ _] nil) (put-batch! [_ _] nil)))
(defonce ^:private sources (atom []))
(defonce ^:private locks (vec (repeatedly 128 #(Object.))))

(defn authorize! [ctx]
  (when-not (:tenant-id ctx)
    (throw (ex-info "A tenant-id is required" {:cognitect.anomalies/category :cognitect.anomalies/forbidden}))))

(defn- read-bounded
  "Read a historical suffix without combining Grain's mutually exclusive :after and :as-of."
  [store query]
  (let [queries (if (vector? query) query [query])
        bound (:as-of (first queries)) after (:after (first queries))]
    (cond
      (and bound after (not (uuid/< after bound))) []
      (and bound after)
      (let [q (mapv #(dissoc % :as-of) queries)
            events (es/read store (if (vector? query) q (first q)))]
        (reify clojure.lang.IReduceInit
          (reduce [_ f init]
            (transduce (take-while #(not (uuid/> (:event/id %) bound))) (completing f) init events))))
      :else (es/read store query))))
(defn- marker-query? [query] (= #{:grain/tx} (:types query)))

(defn- by-id [a b] (cond (uuid/< a b) -1 (uuid/> a b) 1 :else 0))

(defn- with-append-markers
  "Add to a read's events the marker of each append they belong to. Grain writes an append's marker
   right after its events and commits both at once, so the first marker after an event is its
   append's, and the marker's event identifiers cover every other event of that append. One
   lookup per append the read touches, never a scan of the tenant's other appends. An event
   whose marker cannot be found stays out of the read until it can."
  [store tenant-id events]
  (loop [remaining events covered #{} markers [] kept []]
    (let [event (first remaining)
          marker (when (and event (not (covered (:event/id event))))
                   (first (into [] (es/read store {:tenant-id tenant-id :types #{:grain/tx}
                                                   :after (:event/id event) :limit 1}))))]
      (cond
        (nil? event) (vec (sort-by :event/id by-id (into kept markers)))
        (covered (:event/id event)) (recur (rest remaining) covered markers (conj kept event))
        marker (recur (rest remaining) (into covered (:event-ids (merge marker (:body marker))))
                      (conj markers marker) (conj kept event))
        :else (vec (sort-by :event/id by-id (into kept markers)))))))

(defn- projection-query
  "Grain adds :after when a projection is warm. Carry the upper bound
   separately to the ontology adapter so each backing read uses only one
   of :after and :as-of. The original queries still identify the projection."
  [queries]
  (let [selection (mapv #(if-let [bound (:as-of %)]
                           (assoc (dissoc % :as-of) ::through bound)
                           %) queries)]
    (if (= 1 (count selection)) (first selection) selection)))

(defn- projection-store [^java.lang.ref.WeakReference source]
  (reify event-protocol/EventStore
    (start [this] this) (stop [this] this)
    (tenants [_] (es/tenants (.get source)))
    (append [_ args] (es/append (.get source) args))
    (read [_ query]
      (let [store (.get source)
            bounded #(if-let [id (::through %)] (assoc (dissoc % ::through) :as-of id) %)]
        (if (and (vector? query) (some marker-query? query))
          (let [queries (mapv bounded (remove marker-query? query))]
            (with-append-markers store (:tenant-id (first queries)) (into [] (read-bounded store queries))))
          (read-bounded store (if (vector? query) (mapv bounded query) (bounded query))))))))

(defn- backing-store [entry]
  (.get ^java.lang.ref.WeakReference (:source entry)))

(defn- projection-source
  "Grain owns a projection by store and cache identity. Reuse one adapter
   per backing store, even when distinct store records compare equal.
   Retire closed stores on the next registration without retaining them."
  [store]
  (let [find-owner #(some (fn [entry] (when (identical? store (backing-store entry)) entry)) @sources)]
    (or (find-owner)
        (locking sources
          (or (find-owner)
              (let [ref (java.lang.ref.WeakReference. store)
                    entry {:source ref :adapter (projection-store ref) :id (random-uuid)}]
                (reset! sources (into [entry] (filter backing-store) @sources))
                entry))))))

(defn project
  "Grain adds tenant identity to the cache scope. Keep the model name
   stable for metrics and isolate progress by store, projection generation,
   query and options."
  ([ctx model queries] (project ctx model queries {}))
  ([ctx model queries options]
   (authorize! ctx)
   (if (empty? queries) {}
       (let [{:keys [reducer-fn version]} (get (rmp/global-read-model-registry) model)
             _ (when-not reducer-fn (throw (ex-info "Unknown ontology projection" {:model model})))
             store (:event-store ctx)
             {:keys [id adapter]} (projection-source store)
             scope [projection-generation (or (:ontology/store-id ctx) id) queries options]
             lock (nth locks (mod (hash [(:tenant-id ctx) model scope]) (count locks)))
             reducer (if (seq options)
                       (fn [s e] (reducer-fn s (assoc e :projection/options options
                                                     :projection/concept-key (:concept-key options))))
                       reducer-fn)]
         (try
           (locking lock
             (rmp/p (assoc ctx :cache (or (:cache ctx) no-l2) :event-store adapter)
                    {:name model :version version :f reducer
                     :query (projection-query queries)
                     :scope scope :l1-ttl-ms 0}))
           (finally (java.lang.ref.Reference/reachabilityFence store)))))))
