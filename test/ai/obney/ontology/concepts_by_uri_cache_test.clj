(ns ai.obney.ontology.concepts-by-uri-cache-test
  "A host that reads a growing set of named concepts, one more each time, reuses what earlier
   reads stored for them: the events a read replays and the cache it writes follow the concepts
   not read before, not the size of the set. Derived from BoundedReads."
  (:require [clojure.test :refer [deftest is]]
            [ai.obney.grain.event-store-v3.interface :as es]
            [ai.obney.grain.event-store-v3.interface.protocol :as event-protocol]
            [ai.obney.grain.kv-store.interface.protocol :as kv]
            [ai.obney.ontology.interface :as o]
            [ai.obney.ontology.support :as h]))

(defn- key-name [k] (if (bytes? k) (String. ^bytes k "UTF-8") k))

(defn- size [v] (cond (bytes? v) (alength ^bytes v) (string? v) (count v) :else (count (pr-str v))))

(defn- measuring-cache
  "A key-value store over an atom that adds up the bytes written to it."
  [written]
  (let [data (atom {})]
    (reify kv/KVStore
      (start [this] this)
      (stop [this] this)
      (get! [_ {:keys [k]}] (get @data (key-name k)))
      (read-snapshot [_ f] (let [view @data] (f (fn [{:keys [k]}] (get view (key-name k))))))
      (put! [_ {:keys [k v]}] (swap! data assoc (key-name k) v) (swap! written + (size v)) nil)
      (put-batch! [_ {:keys [entries]}]
        (doseq [{:keys [k v]} entries] (swap! data assoc (key-name k) v) (swap! written + (size v)))
        nil))))

(defn- counting-store
  "An event store that adds up the events its reads return."
  [store returned]
  (reify event-protocol/EventStore
    (start [this] this)
    (stop [this] this)
    (tenants [_] (es/tenants store))
    (append [_ args] (es/append store args))
    (read [_ query]
      (let [events (es/read store query)]
        (reify clojure.lang.IReduceInit
          (reduce [_ f init] (reduce (fn [acc e] (swap! returned inc) (f acc e)) init events)))))))

(deftest a-growing-set-of-named-concepts-reuses-what-earlier-reads-stored
  (let [written (atom 0)
        returned (atom 0)
        base (h/context)
        ctx (assoc base :cache (measuring-cache written) :ontology/store-id (random-uuid)
                   :event-store (counting-store (:event-store base) returned))]
    (try
      (let [oid (h/graph ctx)
            uris (mapv #(str "urn:fixture:c" %) (range 60))
            _ (doseq [u uris] (h/add! ctx oid u))
            stored-events (count (h/graph-events ctx))
            concept-size (size (pr-str (o/get-concept-by-uri ctx oid (first uris))))
            _ (reset! written 0)
            _ (reset! returned 0)
            reads (mapv (fn [k] (o/get-concepts ctx {:ontology-id oid :uris (subvec uris 0 k)})) (range 1 61))]
        (is (= (sort-by :uri (mapv #(o/get-concept-by-uri ctx oid %) uris)) (peek reads))
            "the last read returns every named concept in get-concepts order, each as a point read returns it")
        (is (<= @written (* 10 (count uris) concept-size))
            (str "sixty reads, each naming one more concept, write a cache that grows with the concepts: "
                 @written " bytes written, for concepts of about " concept-size " bytes each"))
        (is (<= @returned (* 3 stored-events))
            (str "sixty reads, each naming one more concept, replay each concept's events about once: "
                 @returned " events read back, " stored-events " events in the store")))
      (finally (es/stop (:event-store base))))))
