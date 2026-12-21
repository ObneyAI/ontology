(ns ai.obney.ontology.projection-generation-test
  "A persistent projection cache never serves a projection cached under an earlier generation."
  (:require [clojure.set :as set]
            [clojure.test :refer [deftest is]]
            [ai.obney.grain.event-store-v3.interface :as es]
            [ai.obney.grain.kv-store.interface.protocol :as kv]
            [ai.obney.grain.read-model-processor-v2.interface :as rmp]
            [ai.obney.ontology.core.projection :as projection]
            [ai.obney.ontology.interface :as o]
            [ai.obney.ontology.support :as h]))

(defn- fresh-process-read!
  "Read as a new process would: no in-memory projection, only the cache."
  [f]
  (rmp/l1-clear!)
  (f))

(defn- key-name [k] (if (bytes? k) (String. ^bytes k "UTF-8") k))

(defn- fake-cache
  "A key-value store over an atom that remembers every key written and every key read back."
  []
  (let [data (atom {}) written (atom #{}) hits (atom #{})]
    {:written written :hits hits
     :store (reify kv/KVStore
              (start [this] this) (stop [this] this)
              (get! [_ {:keys [k]}] (let [k (key-name k) v (get @data k)] (when v (swap! hits conj k)) v))
              (read-snapshot [_ f] (let [view @data] (f (fn [{:keys [k]}] (let [k (key-name k) v (get view k)] (when v (swap! hits conj k)) v)))))
              (put! [_ {:keys [k v]}] (let [k (key-name k)] (swap! data assoc k v) (swap! written conj k)) nil)
              (put-batch! [_ {:keys [entries]}]
                (doseq [{:keys [k v]} entries] (let [k (key-name k)] (swap! data assoc k v) (swap! written conj k))) nil))}))

(deftest a-raised-generation-never-reads-the-earlier-generations-cache
  (let [{:keys [store written hits]} (fake-cache)
        ctx (-> (h/context) (assoc :cache store :ontology/store-id (random-uuid)))]
    (try
      (let [graph (h/graph ctx)
            read! #(fresh-process-read! (fn [] (o/get-concept-by-uri ctx graph "urn:a")))]
        (h/add! ctx graph "urn:a")
        (read!)
        (let [first-generation @written]
          (is (seq first-generation) "the projection was cached")
          (reset! hits #{})
          (read!)
          (is (seq @hits) "within one generation a read is served from the cache")
          (is (set/subset? @hits first-generation))
          (reset! hits #{})
          (with-redefs [projection/projection-generation (inc projection/projection-generation)]
            (is (= "urn:a" (:label (read!))))
            (is (empty? (set/intersection @hits first-generation))
                "a read under a raised generation never gets a key written under the earlier one")
            (is (seq (set/difference @written first-generation)) "it caches under its own keys")))) 
      (finally (es/stop (:event-store ctx))))))
