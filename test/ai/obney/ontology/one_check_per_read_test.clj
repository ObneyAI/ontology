(ns ai.obney.ontology.one-check-per-read-test
  "A read of named concepts checks the event store for changes a fixed number of times, whatever
   the number of concepts it names, on every supported store: the in-memory and SQLite stores
   always, and Postgres when ONTOLOGY_TEST_POSTGRES names a server as host:port:database:user:password.
   Derived from BoundedReads."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [ai.obney.grain.event-store-v3.interface :as es]
            [ai.obney.grain.event-store-v3.interface.protocol :as event-protocol]
            [ai.obney.grain.event-store-postgres-v3.interface]
            [ai.obney.grain.event-store-sqlite-v3.interface]
            [ai.obney.grain.kv-store.interface.protocol :as kv]
            [ai.obney.ontology.interface :as o]
            [ai.obney.ontology.support :as h]))

(defn- postgres-conn []
  (when-let [spec (not-empty (System/getenv "ONTOLOGY_TEST_POSTGRES"))]
    (let [[host port database user password] (str/split spec #":")]
      {:type :postgres :server-name host :port-number (parse-long port) :database-name database
       :username user :password password})))

(defn- backends []
  (cond-> [[:in-memory (fn [] {:type :in-memory})]
           [:sqlite (fn [] {:type :sqlite
                            :database-file (.getAbsolutePath (doto (java.io.File/createTempFile "one-check" ".db")
                                                               (.deleteOnExit)))})]]
    (postgres-conn) (conj [:postgres postgres-conn])))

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

(defn- counting-store
  "An event store that counts the reads made of it."
  [store calls]
  (reify event-protocol/EventStore
    (start [this] this)
    (stop [this] this)
    (tenants [_] (es/tenants store))
    (append [_ args] (es/append store args))
    (read [_ query] (swap! calls inc) (es/read store query))))

(deftest a-read-of-named-concepts-checks-the-store-a-fixed-number-of-times-on-every-store
  (doseq [[backend conn] (backends)]
    (testing (name backend)
      (let [calls (atom 0)
            raw (es/start {:conn (conn) :event-pubsub nil :logger nil})
            ctx {:event-store (counting-store raw calls) :tenant-id (random-uuid)
                 :cache (memory-cache) :ontology/store-id (random-uuid)}]
        (try
          (let [oid (h/graph ctx)
                uris (mapv #(str "urn:fixture:c" %) (range 40))
                read-after-adding! (fn [k]
                                     (h/add! ctx oid (nth uris (dec k)))
                                     (reset! calls 0)
                                     (let [got (o/get-concepts ctx {:ontology-id oid :uris (subvec uris 0 k)})]
                                       {:calls @calls :count (count got)}))
                reads (mapv read-after-adding! (range 1 41))
                late (map :calls (drop 10 reads))]
            (is (= (range 1 41) (map :count reads)) "every read returns every concept it names")
            (is (apply = late)
                (str "each read makes the same number of store calls however many concepts it names: "
                     (vec (map :calls reads))))
            (is (<= (apply max late) 4)
                (str "a read checks the store for changes a fixed, small number of times: " (vec late))))
          (finally (es/stop raw)))))))
