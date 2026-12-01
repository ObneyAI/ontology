(ns ai.obney.ontology.read-bench
  "Store calls and time of a read of named concepts and of a point read, on the in-memory, SQLite and
   Postgres stores. Postgres takes its connection from ONTOLOGY_TEST_POSTGRES=host:port:database:user:password.
   Usage: clojure -A:test -M -m ai.obney.ontology.read-bench <backend> <batch|point|memory> <extra-concepts>"
  (:require [ai.obney.grain.event-store-v3.interface :as es]
            [ai.obney.grain.event-store-v3.interface.protocol :as event-protocol]
            [ai.obney.grain.event-store-postgres-v3.interface]
            [ai.obney.grain.event-store-sqlite-v3.interface]
            [ai.obney.grain.kv-store.interface.protocol :as kv]
            [ai.obney.grain.read-model-processor-v2.interface :as rmp]
            [ai.obney.ontology.benchmark :as b]
            [ai.obney.ontology.interface :as o]
            [clojure.pprint :as pp]
            [clojure.string :as str]))

(defn- conn [backend]
  (case backend
    :in-memory {:type :in-memory}
    :sqlite {:type :sqlite :database-file (.getAbsolutePath (doto (java.io.File/createTempFile "read-bench" ".db") (.deleteOnExit)))}
    :postgres (let [[host port database user password] (str/split (System/getenv "ONTOLOGY_TEST_POSTGRES") #":")]
                {:type :postgres :server-name host :port-number (parse-long port) :database-name database
                 :username user :password password})))

(defn- memory-cache []
  (let [data (atom {}) k* (fn [k] (if (bytes? k) (String. ^bytes k "UTF-8") k))]
    (reify kv/KVStore
      (start [this] this) (stop [this] this)
      (get! [_ {:keys [k]}] (get @data (k* k)))
      (put! [_ {:keys [k v]}] (swap! data assoc (k* k) v) nil)
      (put-batch! [_ {:keys [entries]}] (doseq [{:keys [k v]} entries] (swap! data assoc (k* k) v)) nil))))

(defn- counting-store [store calls]
  (reify event-protocol/EventStore
    (start [this] this) (stop [this] this)
    (tenants [_] (es/tenants store))
    (append [_ args] (es/append store args))
    (read [_ query] (swap! calls inc) (es/read store query))))

(defn- used-after-gc []
  (dotimes [_ 4] (System/gc) (Thread/sleep 200))
  (let [r (Runtime/getRuntime)] (- (.totalMemory r) (.freeMemory r))))

(defn- fixture [backend n]
  (let [calls (atom 0) raw (es/start {:conn (conn backend) :event-pubsub nil :logger nil})
        ctx {:event-store (counting-store raw calls) :tenant-id (random-uuid)
             :cache (memory-cache) :ontology/store-id (random-uuid)}
        loaded (b/populate! (assoc ctx :event-store raw) n {:batch-size 1000 :history 0})]
    {:raw raw :ctx ctx :calls calls :oid (:oid loaded) :target (:uri (last (:records loaded)))}))

(defn- stats [xs] {:median-ms (/ (Math/round (* 1000 (b/median (map :ms xs)))) 1000.0)
                   :median-calls (b/median (map :calls xs))})

(defn- timed-read [calls f]
  (reset! calls 0)
  (let [t (System/nanoTime) r (f)] {:ms (/ (- (System/nanoTime) t) 1e6) :calls @calls :result r}))

(defn batch [backend n]
  (let [{:keys [raw ctx calls oid target]} (fixture backend n)]
    (try
      (o/get-concepts ctx {:ontology-id oid :uris [target]})
      (let [reads (loop [k 1 added [] out []]
                    (if (> k 160) out
                        (let [uri (str "urn:added:" k)]
                          (b/ok! (o/create-concept! ctx oid {:uri uri :label uri :description uri :scope :benchmark}))
                          (let [uris (conj added uri)
                                r (timed-read calls #(o/get-concepts ctx {:ontology-id oid :uris (into [target] uris)}))]
                            (b/verify! (= (inc k) (count (:result r))) {:read k})
                            (recur (inc k) uris (conj out (dissoc r :result)))))))]
        {:backend backend :extra n :reads-1-80 (stats (take 80 reads)) :reads-81-160 (stats (drop 80 reads))})
      (finally (es/stop raw)))))

(defn point [backend n]
  (let [{:keys [raw ctx calls oid target]} (fixture backend n)]
    (try
      (o/get-concept-by-uri ctx oid target)
      (let [reads (mapv (fn [k]
                          (let [uri (str "urn:added:" k)]
                            (b/ok! (o/create-concept! ctx oid {:uri uri :label uri :description uri :scope :benchmark}))
                            (dissoc (timed-read calls #(o/get-concept-by-uri ctx oid target)) :result)))
                        (range 1 81))]
        {:backend backend :extra n :point-read (stats reads)})
      (finally (es/stop raw)))))

(defn after-write
  "A point read after a write, once every concept has been read: the median time and store calls."
  [backend n]
  (let [{:keys [raw ctx calls oid target]} (fixture backend n)]
    (try
      (let [uris (mapv #(:uri (b/concept %)) (range n))]
        (rmp/l1-clear!)
        (doseq [u uris] (o/get-concept-by-uri ctx oid u))
        (let [l1 (:entries (rmp/l1-stats))
              write! (fn [k] (let [uri (str "urn:added:" k)]
                               (b/ok! (o/create-concept! ctx oid {:uri uri :label uri :description uri :scope :benchmark}))))
              same (mapv (fn [k] (write! k) (dissoc (timed-read calls #(o/get-concept-by-uri ctx oid target)) :result))
                         (range 1 81))
              varied (mapv (fn [k]
                             (write! (+ 1000 k))
                             (let [uri (nth uris (mod (* k 7919) n))]
                               (dissoc (timed-read calls #(o/get-concept-by-uri ctx oid uri)) :result)))
                           (range 1 81))]
          {:backend backend :concepts n :l1-entries-after-reading-all l1 :point-read-after-write-same-concept (stats same)
           :point-read-after-write-varied-concept (stats varied)}))
      (finally (es/stop raw)))))

(defn first-read
  "The first get-concept-by-uri in a new process: a cold L1 with an empty L2 (replay), and a cold L1 with
   a warm L2 (restore)."
  [backend n]
  (let [{:keys [raw ctx oid target]} (fixture backend n)
        read1 (fn [c] (let [t (System/nanoTime) r (o/get-concept-by-uri c oid target)]
                        (b/verify! (= target (:uri r)) {})
                        (/ (Math/round (/ (- (System/nanoTime) t) 1e3)) 1000.0)))]
    (try
      (let [replay-ctx (assoc ctx :cache (memory-cache))
            _ (rmp/l1-clear!)
            replay (read1 replay-ctx)
            _ (rmp/l1-clear!)
            restore (read1 replay-ctx)]
        {:backend backend :concepts n :cold-l1-empty-l2-ms replay :cold-l1-warm-l2-ms restore})
      (finally (es/stop raw)))))

(defn memory [n]
  (let [raw (es/start {:conn {:type :in-memory} :event-pubsub nil :logger nil})
        ctx {:event-store raw :tenant-id (random-uuid) :ontology/store-id (random-uuid)}
        {:keys [oid records]} (b/populate! ctx n {:batch-size 1000 :history 0})
        before (used-after-gc)
        reader (assoc ctx :ontology/store-id (random-uuid))
        got (o/get-concepts reader {:ontology-id oid :uris [(:uri (last records))]})
        after (used-after-gc)]
    (b/verify! (= 1 (count got)) {})
    (es/stop raw)
    {:concepts n :heap-before-mb (/ before 1048576.0) :heap-after-first-read-mb (/ after 1048576.0)
     :read-model-mb (/ (- after before) 1048576.0)}))

(defn -main [backend what n]
  (let [backend (keyword backend) n (parse-long n)]
    (pp/pprint (case what "batch" (batch backend n) "point" (point backend n) "memory" (memory n)
                      "after-write" (after-write backend n) "first-read" (first-read backend n)))
    (shutdown-agents) (System/exit 0)))
