(ns ai.obney.ontology.host-index-kinds-test
  "A host defines an index whose per-concept value its own Indexer computes from the concept's
   covered text, and the library keeps it current by checkpointed catch-up: it covers every concept
   of its classes, recomputes only the concepts a change touches, drops deleted concepts, is
   isolated by tenant, store and indexer id, and costs a fixed number of store reads per catch-up
   whatever the number of concepts changed. The entries are readable on the in-memory, SQLite and,
   when ONTOLOGY_TEST_POSTGRES names a server as host:port:database:user:password, Postgres stores.
   Derived from DerivedIndexes."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [ai.obney.grain.event-store-v3.interface :as es]
            [ai.obney.grain.event-store-v3.interface.protocol :as event-protocol]
            [ai.obney.grain.event-store-postgres-v3.interface]
            [ai.obney.grain.event-store-sqlite-v3.interface]
            [ai.obney.grain.kv-store.interface.protocol :as kv]
            [ai.obney.ontology.index-store :as index-store]
            [ai.obney.ontology.indexer :as indexer]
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
                            :database-file (.getAbsolutePath (doto (java.io.File/createTempFile "host-index" ".db")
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

(defn- fingerprint
  "The host's own value for a text: a fingerprint a vector or a token row could not carry."
  [text]
  {:length (count text) :words (vec (sort (str/split text #"\s+")))})

(defn- fake-indexer
  "An Indexer whose id is `id`; `texts-seen` collects every text it is asked for, in order."
  [id texts-seen]
  (reify indexer/Indexer
    (indexer-id [_] id)
    (index-texts [_ texts]
      (swap! texts-seen into texts)
      (mapv fingerprint texts))))

(defn- temp-root []
  (.toFile (java.nio.file.Files/createTempDirectory "ontology-host-index-" (make-array java.nio.file.attribute.FileAttribute 0))))

(defn- hosted
  "A context with a stable store identity, a directory index store and one host index over labels."
  ([ctx indexer] (hosted ctx indexer (random-uuid) (temp-root)))
  ([ctx indexer store-id root]
   (assoc ctx
          :ontology/store-id store-id
          :ontology/index-store (index-store/directory-index-store root)
          :ontology/indexes {:fingerprints {:kind :host :fields [:label] :classes ["Tool"] :indexer indexer}})))

(defn- concept! [ctx graph uri label entity-type]
  (h/ok! (o/create-concept! ctx graph {:uri uri :label label :description (str "About " label) :entity-type entity-type})))

(defn- tool! [ctx graph uri label] (concept! ctx graph uri label "Tool"))

(defn- entries [ctx graph & [options]]
  (let [result (if options
                 (o/index-entries ctx graph :fingerprints options)
                 (o/index-entries ctx graph :fingerprints))]
    (h/ok! result)
    (into (sorted-map) (map (juxt :uri (juxt :text :value))) result)))

(deftest entries-are-the-covered-texts-mapped-through-the-indexer-on-every-store
  (doseq [[backend conn] (backends)]
    (testing (name backend)
      (let [raw (es/start {:conn (conn) :event-pubsub nil :logger nil})
            seen (atom [])
            ctx (hosted {:event-store raw :tenant-id (random-uuid) :cache (memory-cache)} (fake-indexer "fp-1" seen))]
        (try
          (let [graph (h/graph ctx)]
            (tool! ctx graph "urn:hammer" "Hammer")
            (tool! ctx graph "urn:saw" "Hand saw")
            (tool! ctx graph "urn:glue" "Wood glue")
            (concept! ctx graph "urn:oak" "Oak" "Material")
            (is (= {"urn:glue" ["Wood glue" (fingerprint "Wood glue")]
                    "urn:hammer" ["Hammer" (fingerprint "Hammer")]
                    "urn:saw" ["Hand saw" (fingerprint "Hand saw")]}
                   (entries ctx graph))
                "every concept of the index's classes, each text with the indexer's value for it, and no other concept")
            (is (= 3 (:indexed (o/index-status ctx graph :fingerprints))))
            (is (= "fp-1" (:model (o/index-status ctx graph :fingerprints))) "the indexer id is the index's model id"))
          (finally (es/stop raw)))))))

(deftest one-change-recomputes-only-the-touched-concept-and-a-delete-removes-its-entry
  (h/with-context [base]
    (let [seen (atom [])
          ctx (hosted base (fake-indexer "fp-1" seen))
          graph (h/graph ctx)]
      (dotimes [i 5] (tool! ctx graph (str "urn:t" i) (str "Tool " i)))
      (is (= 5 (count (entries ctx graph))))
      (is (= ["Tool 0" "Tool 1" "Tool 2" "Tool 3" "Tool 4"] (sort @seen)) "the first catch-up indexes every covered text once")
      (reset! seen [])
      (h/ok! (o/update-concept! ctx graph (:concept-id (o/get-concept-by-uri ctx graph "urn:t2"))
                                {:changes {:label "Renamed tool"}}))
      (is (= ["Renamed tool"] (do (entries ctx graph) @seen)) "only the touched concept's new text is indexed")
      (is (= (fingerprint "Renamed tool") (second (get (entries ctx graph) "urn:t2"))))
      (reset! seen [])
      (h/ok! (o/delete-concept! ctx graph (:concept-id (o/get-concept-by-uri ctx graph "urn:t4")) {}))
      (is (not (contains? (entries ctx graph) "urn:t4")) "a delete removes its entry")
      (is (= 4 (count (entries ctx graph))))
      (is (empty? @seen) "and indexes nothing")
      (testing "an unrelated concept of another class never reaches the index"
        (concept! ctx graph "urn:oak" "Oak" "Material")
        (is (not (contains? (entries ctx graph) "urn:oak")))))))

(deftest freshness-available-reads-the-index-as-it-stands
  (h/with-context [base]
    (let [seen (atom [])
          ctx (hosted base (fake-indexer "fp-1" seen))
          graph (h/graph ctx)]
      (tool! ctx graph "urn:a" "Alpha")
      (is (= ["urn:a"] (keys (entries ctx graph))))
      (tool! ctx graph "urn:b" "Beta")
      (reset! seen [])
      (is (= ["urn:a"] (keys (entries ctx graph {:freshness :available}))) "available does not catch up")
      (is (empty? @seen))
      (is (= ["urn:a" "urn:b"] (keys (entries ctx graph {:freshness :latest}))))
      (is (= ["urn:a" "urn:b"] (keys (entries ctx graph {:freshness :available}))))
      (is (= :cognitect.anomalies/incorrect
             (:cognitect.anomalies/category (o/index-entries ctx graph :fingerprints {:freshness :stale})))))))

(deftest a-changed-indexer-id-builds-a-new-index
  (h/with-context [base]
    (let [seen-1 (atom []) seen-2 (atom [])
          root (temp-root) store-id (random-uuid)
          one (hosted base (fake-indexer "fp-1" seen-1) store-id root)
          two (hosted base (fake-indexer "fp-2" seen-2) store-id root)
          graph (h/graph one)]
      (tool! one graph "urn:a" "Alpha")
      (tool! one graph "urn:b" "Beta")
      (entries one graph)
      (is (= {:indexed 0 :model "fp-2"} (select-keys (o/index-status two graph :fingerprints) [:indexed :model]))
          "the new id starts empty")
      (is (= 2 (count (entries two graph))))
      (is (= ["Alpha" "Beta"] (sort @seen-2)) "and indexes every text itself, reusing nothing of the old id's")
      (is (= {:indexed 2 :model "fp-1"} (select-keys (o/index-status one graph :fingerprints) [:indexed :model]))
          "while the old id's index is untouched"))))

(deftest tenants-keep-separate-entries
  (let [store-id (random-uuid) root (temp-root)
        ev (es/start {:conn {:type :in-memory} :event-pubsub nil :logger nil})
        make (fn [] (hosted {:event-store ev :tenant-id (random-uuid)} (fake-indexer "fp-1" (atom [])) store-id root))
        a (make) b (make)]
    (try
      (let [ga (h/graph a) gb (h/graph b)]
        (tool! a ga "urn:only-a" "Only in a")
        (tool! b gb "urn:only-b" "Only in b")
        (is (= ["urn:only-a"] (keys (entries a ga))))
        (is (= ["urn:only-b"] (keys (entries b gb)))))
      (finally (es/stop ev)))))

(deftest a-catch-up-makes-a-fixed-number-of-store-calls-whatever-it-touches
  (let [calls (atom 0)
        raw (es/start {:conn {:type :in-memory} :event-pubsub nil :logger nil})
        ctx (hosted {:event-store (counting-store raw calls) :tenant-id (random-uuid) :cache (memory-cache)}
                    (fake-indexer "fp-1" (atom [])))]
    (try
      (let [graph (h/graph ctx)
            uris (mapv #(str "urn:t" %) (range 60))
            cost-of-changing (fn [k]
                               (doseq [uri (take k uris)]
                                 (h/ok! (o/update-concept! ctx graph (:concept-id (o/get-concept-by-uri ctx graph uri))
                                                           {:changes {:label (str "Label " k " " uri)}})))
                               (reset! calls 0)
                               (h/ok! (o/catch-up-index! ctx graph :fingerprints))
                               @calls)]
        (doseq [uri uris] (tool! ctx graph uri (str "Tool " uri)))
        (h/ok! (o/catch-up-index! ctx graph :fingerprints))
        (let [costs (mapv cost-of-changing [1 2 5 10 20 40])]
          (is (apply = costs) (str "the store is read the same number of times for 1, 2, 5, 10, 20 and 40 changed concepts: " costs))
          (is (<= (first costs) 6) (str "and a small number of times: " costs))
          (is (= 60 (count (o/index-entries ctx graph :fingerprints {:freshness :available}))))))
      (finally (es/stop raw)))))
