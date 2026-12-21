(ns ai.obney.ontology.point-reads-one-model-test
  "Point reads, by URI and by id, are served from the ontology's one read model: a process that
   reads many of an ontology's concepts keeps a fixed number of in-process cache entries for it,
   so a point read costs about the same however many concepts were read before. Runs on the
   in-memory and SQLite stores always, and on Postgres when ONTOLOGY_TEST_POSTGRES names a server
   as host:port:database:user:password. Derived from BoundedReads."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [ai.obney.grain.event-store-v3.interface :as es]
            [ai.obney.grain.event-store-postgres-v3.interface]
            [ai.obney.grain.event-store-sqlite-v3.interface]
            [ai.obney.grain.kv-store.interface.protocol :as kv]
            [ai.obney.grain.read-model-processor-v2.interface :as rmp]
            [ai.obney.ontology.interface :as o]
            [ai.obney.ontology.support :as h]))

(defn- backends []
  (cond-> [[:in-memory (fn [] {:type :in-memory})]
           [:sqlite (fn [] {:type :sqlite
                            :database-file (.getAbsolutePath (doto (java.io.File/createTempFile "point-reads" ".db")
                                                               (.deleteOnExit)))})]]
    (not-empty (System/getenv "ONTOLOGY_TEST_POSTGRES"))
    (conj [:postgres (fn []
                       (let [[host port database user password] (str/split (System/getenv "ONTOLOGY_TEST_POSTGRES") #":")]
                         {:type :postgres :server-name host :port-number (parse-long port) :database-name database
                          :username user :password password}))])))

(defn- memory-cache []
  (let [data (atom {})
        k* (fn [k] (if (bytes? k) (String. ^bytes k "UTF-8") k))]
    (reify kv/KVStore
      (start [this] this)
      (stop [this] this)
      (get! [_ {:keys [k]}] (get @data (k* k)))
      (read-snapshot [_ f] (let [view @data] (f (fn [{:keys [k]}] (get view (k* k))))))
      (put! [_ {:keys [k v]}] (swap! data assoc (k* k) v) nil)
      (put-batch! [_ {:keys [entries]}] (doseq [{:keys [k v]} entries] (swap! data assoc (k* k) v)) nil))))

(deftest reading-many-concepts-keeps-a-fixed-number-of-cache-entries-on-every-store
  (doseq [[backend conn] (backends)]
    (testing (name backend)
      (let [raw (es/start {:conn (conn) :event-pubsub nil :logger nil})
            ctx {:event-store raw :tenant-id (random-uuid) :cache (memory-cache) :ontology/store-id (random-uuid)}]
        (try
          (let [oid (h/graph ctx)
                uris (mapv #(str "urn:fixture:c" %) (range 300))
                created (mapv #(h/add! ctx oid %) uris)
                _ (rmp/l1-clear!)
                _ (o/get-concept-by-uri ctx oid (first uris))
                before (:entries (rmp/l1-stats))
                by-uri (mapv #(o/get-concept-by-uri ctx oid %) uris)
                by-id (mapv #(o/get-concept ctx oid (:concept-id %)) created)
                grown (- (:entries (rmp/l1-stats)) before)]
            (is (= uris (mapv :uri by-uri)) "every point read by URI returns its concept")
            (is (= uris (mapv :uri by-id)) "every point read by id returns its concept")
            (is (<= grown 4)
                (str "reading 300 concepts by URI and by id adds a fixed number of cache entries: " grown)))
          (finally (es/stop raw)))))))
