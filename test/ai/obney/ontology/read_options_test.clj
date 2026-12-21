(ns ai.obney.ontology.read-options-test
  "Read options a host of a graph library needs: named concepts across several graphs in one
   read per graph, concepts ordered by creation and limited, and the relationships of several
   concepts in one read. The named-concept read is checked on the in-memory and SQLite stores
   always, and on Postgres when ONTOLOGY_TEST_POSTGRES names a server as
   host:port:database:user:password.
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
                            :database-file (.getAbsolutePath (doto (java.io.File/createTempFile "read-options" ".db")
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

(defn- anomaly-says? [result & words]
  (and (h/anomaly? result)
       (let [message (str/lower-case (str (:cognitect.anomalies/message result)))]
         (every? #(str/includes? message %) words))))

(defn- uris [concepts] (mapv :uri concepts))

;; =============================================================================
;; named concepts across several graphs
;; =============================================================================

(defn- two-graphs!
  "Graphs one and two. One holds shared, a and its child b; two holds shared and c."
  [ctx]
  (let [one (h/graph ctx) two (h/graph ctx)]
    (doseq [u ["urn:fixture:shared" "urn:fixture:a" "urn:fixture:b"]] (h/add! ctx one u))
    (doseq [u ["urn:fixture:shared" "urn:fixture:c"]] (h/add! ctx two u))
    (h/ok! (o/create-relationship! ctx {:source-ontology-id one :target-ontology-id one
                                        :source-uri "urn:fixture:b" :target-uri "urn:fixture:a"
                                        :predicate "skos:broader"}))
    [one two]))

(deftest uris-are-read-across-several-graphs
  (h/with-context [ctx]
    (let [[one two] (two-graphs! ctx)
          named ["urn:fixture:c" "urn:fixture:shared" "urn:fixture:b" "urn:fixture:missing"]
          got (o/get-concepts ctx {:ontology-ids [one two] :uris named})
          expected (->> (for [oid [one two] u named] [oid u])
                        (keep (fn [[oid u]] (o/get-concept-by-uri ctx oid u)))
                        (sort-by (juxt :ontology-id :uri)))]
      (is (not (h/anomaly? got)) (str got))
      (is (= 4 (count got)) "shared is held by both graphs, so it gives two records")
      (is (= expected got) "each record is what a point read returns, in get-concepts order")
      (is (= (into {} (map (fn [c] [[(:ontology-id c) (:uri c)] c])) expected)
             (o/get-concept-map ctx {:ontology-ids [one two] :uris named}))
          "get-concept-map takes the same options")
      (is (= [] (o/get-concepts ctx {:ontology-ids [one two] :uris []})) "no URIs select nothing")
      (is (= [] (o/get-concepts ctx {:ontology-ids [] :uris named})) "no graphs select nothing")
      (is (= ["urn:fixture:b"]
             (uris (o/get-concepts ctx {:ontology-ids [one two] :uris named :broader-uri "urn:fixture:a"})))
          "the other filters narrow the named concepts"))))

(deftest uris-still-need-a-graph-and-a-missing-graph-is-not-found
  (h/with-context [ctx]
    (let [[one _] (two-graphs! ctx)]
      (is (h/anomaly? (o/get-concepts ctx {:uris ["urn:fixture:a"]})) "uris with no graph selector")
      (is (h/anomaly? (o/get-concepts ctx {:ontology-id one :ontology-ids [one] :uris ["urn:fixture:a"]}))
          "both selectors")
      (is (= :cognitect.anomalies/not-found
             (:cognitect.anomalies/category
              (o/get-concepts ctx {:ontology-ids [one (random-uuid)] :uris ["urn:fixture:a"]})))
          "a missing graph among :ontology-ids is not found, as without :uris")
      (is (= (:cognitect.anomalies/category (o/get-concepts ctx {:ontology-ids [one (random-uuid)]}))
             (:cognitect.anomalies/category (o/get-concepts ctx {:ontology-ids [one (random-uuid)] :uris ["urn:fixture:a"]})))))))

(deftest named-concepts-across-graphs-check-the-store-a-fixed-number-of-times-per-graph-on-every-store
  (doseq [[backend conn] (backends)]
    (testing (name backend)
      (let [calls (atom 0)
            raw (es/start {:conn (conn) :event-pubsub nil :logger nil})
            ctx {:event-store (counting-store raw calls) :tenant-id (random-uuid)
                 :cache (memory-cache) :ontology/store-id (random-uuid)}]
        (try
          (let [one (h/graph ctx) two (h/graph ctx)
                names (mapv #(str "urn:fixture:c" %) (range 30))
                read-after-adding! (fn [k]
                                     (h/add! ctx one (nth names (dec k)))
                                     (h/add! ctx two (nth names (dec k)))
                                     (reset! calls 0)
                                     (let [got (o/get-concepts ctx {:ontology-ids [one two] :uris (subvec names 0 k)})]
                                       {:calls @calls :count (count got)}))
                reads (mapv read-after-adding! (range 1 31))
                late (map :calls (drop 10 reads))]
            (is (= (map #(* 2 %) (range 1 31)) (map :count reads))
                "every read returns every named concept of both graphs")
            (is (apply = late)
                (str "each read makes the same number of store calls however many concepts it names: "
                     (vec (map :calls reads))))
            (is (<= (apply max late) 8)
                (str "a read checks the store for changes a fixed, small number of times per graph: " (vec late))))
          (finally (es/stop raw)))))))

;; =============================================================================
;; ordering and a limit
;; =============================================================================

(deftest concepts-order-by-uri-by-default-and-by-creation-on-request
  (h/with-context [ctx]
    (let [oid (h/graph ctx)]
      (doseq [u ["urn:fixture:c" "urn:fixture:a" "urn:fixture:b"]] (h/add! ctx oid u))
      (is (= ["urn:fixture:a" "urn:fixture:b" "urn:fixture:c"] (uris (o/get-concepts ctx {:ontology-id oid})))
          "ordering by URI is today's order")
      (is (= (o/get-concepts ctx {:ontology-id oid}) (o/get-concepts ctx {:ontology-id oid :order :uri})))
      (is (= ["urn:fixture:c" "urn:fixture:a" "urn:fixture:b"]
             (uris (o/get-concepts ctx {:ontology-id oid :order :oldest}))))
      (is (= ["urn:fixture:b" "urn:fixture:a" "urn:fixture:c"]
             (uris (o/get-concepts ctx {:ontology-id oid :order :newest}))))
      (is (= ["urn:fixture:a" "urn:fixture:b" "urn:fixture:c"]
             (uris (o/get-concepts ctx {:ontology-id oid :order :uri})))))))

(deftest creation-order-ties-break-by-graph-and-uri-in-both-directions
  (h/with-context [ctx]
    (let [oid (h/graph ctx)]
      (h/add! ctx oid "urn:fixture:first")
      (h/ok! (o/import-contribution! ctx oid
                                     (h/request ctx oid [(h/concept "urn:fixture:z") (h/concept "urn:fixture:y")
                                                         (h/concept "urn:fixture:x")])))
      (h/add! ctx oid "urn:fixture:last")
      (is (= ["urn:fixture:first" "urn:fixture:x" "urn:fixture:y" "urn:fixture:z" "urn:fixture:last"]
             (uris (o/get-concepts ctx {:ontology-id oid :order :oldest})))
          "the three concepts one event created tie, and the tie breaks by URI")
      (is (= ["urn:fixture:last" "urn:fixture:x" "urn:fixture:y" "urn:fixture:z" "urn:fixture:first"]
             (uris (o/get-concepts ctx {:ontology-id oid :order :newest})))
          "newest first reverses the positions, not the tie rule"))))

(deftest creation-order-spans-graphs-and-follows-the-concept-through-a-rename-and-a-recreation
  (h/with-context [ctx]
    (let [one (h/graph ctx) two (h/graph ctx)
          early (h/add! ctx one "urn:fixture:early")]
      (h/add! ctx two "urn:fixture:middle")
      (h/add! ctx one "urn:fixture:late")
      (is (= [["urn:fixture:early" one] ["urn:fixture:middle" two] ["urn:fixture:late" one]]
             (mapv (juxt :uri :ontology-id) (o/get-concepts ctx {:ontology-ids [one two] :order :oldest}))))
      (h/ok! (o/rename-concept! ctx one (:concept-id early) {:new-uri "urn:fixture:renamed"}))
      (is (= ["urn:fixture:renamed" "urn:fixture:middle" "urn:fixture:late"]
             (uris (o/get-concepts ctx {:ontology-ids [one two] :order :oldest})))
          "a renamed concept keeps the position of the event that created it")
      (h/ok! (o/delete-concept! ctx one (:concept-id early) {}))
      (h/add! ctx one "urn:fixture:renamed")
      (is (= "urn:fixture:renamed"
             (:uri (first (o/get-concepts ctx {:ontology-ids [one two] :order :newest}))))
          "a concept created again is a new creation"))))

(deftest a-limit-applies-after-every-filter-and-the-ordering
  (h/with-context [ctx]
    (let [oid (h/graph ctx)]
      (h/ok! (o/declare-class! ctx oid {:class "fixture:Thing"}))
      (h/ok! (o/declare-class! ctx oid {:class "fixture:Other"}))
      (h/add! ctx oid "urn:fixture:parent")
      (doseq [[u c] [["urn:fixture:t1" "fixture:Thing"] ["urn:fixture:o1" "fixture:Other"]
                     ["urn:fixture:t2" "fixture:Thing"] ["urn:fixture:t3" "fixture:Thing"]
                     ["urn:fixture:o2" "fixture:Other"] ["urn:fixture:t4" "fixture:Thing"]]]
        (h/ok! (o/create-concept! ctx oid (assoc (h/concept u) :entity-type c :broader ["urn:fixture:parent"]))))
      (testing "with no filter"
        (is (= ["urn:fixture:t4" "urn:fixture:o2"] (uris (o/get-concepts ctx {:ontology-id oid :order :newest :limit 2})))
            "the limit takes the first of the ordering")
        (is (= ["urn:fixture:o1" "urn:fixture:o2"] (uris (o/get-concepts ctx {:ontology-id oid :limit 2})))
            "the default ordering is by URI")
        (is (= 7 (count (o/get-concepts ctx {:ontology-id oid :limit 100}))) "a limit above the count returns all"))
      (testing ":class filters first"
        (is (= ["urn:fixture:t4" "urn:fixture:t3"]
               (uris (o/get-concepts ctx {:ontology-id oid :class "fixture:Thing" :order :newest :limit 2})))
            "the two newest of the class, not the class members among the two newest"))
      (testing ":broader-uri filters first"
        (is (= ["urn:fixture:t1" "urn:fixture:o1"]
               (uris (o/get-concepts ctx {:ontology-id oid :broader-uri "urn:fixture:parent" :order :oldest :limit 2})))))
      (testing ":uris filters first"
        (is (= ["urn:fixture:t3" "urn:fixture:t1"]
               (uris (o/get-concepts ctx {:ontology-id oid :order :newest :limit 2
                                          :uris ["urn:fixture:t1" "urn:fixture:t3" "urn:fixture:o1" "urn:fixture:parent"
                                                 "urn:fixture:missing"]
                                          :class "fixture:Thing"})))))
      (testing "a concept map takes the options too"
        (is (= #{[oid "urn:fixture:t4"]}
               (set (keys (o/get-concept-map ctx {:ontology-id oid :order :newest :limit 1 :class "fixture:Thing"})))))))))

(deftest a-bad-ordering-or-limit-is-rejected-naming-it
  (h/with-context [ctx]
    (let [oid (h/graph ctx)]
      (h/add! ctx oid "urn:fixture:a")
      (doseq [bad [0 -1 "5" 1.5]]
        (is (anomaly-says? (o/get-concepts ctx {:ontology-id oid :limit bad}) "limit") (str "limit " (pr-str bad))))
      (doseq [bad [:bogus "oldest" 1]]
        (is (anomaly-says? (o/get-concepts ctx {:ontology-id oid :order bad}) "order") (str "order " (pr-str bad))))
      (is (anomaly-says? (o/get-concept-map ctx {:ontology-id oid :limit 0}) "limit")))))

;; =============================================================================
;; the relationships of several concepts
;; =============================================================================

(defn- relationship-key [r] ((juxt :source-ontology-id :source-uri :predicate :target-ontology-id :target-uri) r))

(defn- linked-graph!
  "Concepts a to e. a feeds b, b feeds c, d feeds a, c feeds a (a cycle a, b, c), a is related
   to e and d is broader than e."
  [ctx]
  (let [oid (h/graph ctx)
        link! (fn [s p t] (h/ok! (o/create-relationship! ctx {:source-ontology-id oid :target-ontology-id oid
                                                              :source-uri (str "urn:fixture:" s) :target-uri (str "urn:fixture:" t)
                                                              :predicate p})))]
    (doseq [u ["a" "b" "c" "d" "e"]] (h/add! ctx oid (str "urn:fixture:" u)))
    (h/ok! (o/register-predicate! ctx oid {:predicate "fixture:feeds" :policy {:symmetric? false}}))
    (link! "a" "fixture:feeds" "b") (link! "b" "fixture:feeds" "c") (link! "d" "fixture:feeds" "a")
    (link! "c" "fixture:feeds" "a") (link! "a" "skos:related" "e") (link! "e" "skos:broader" "d")
    oid))

(deftest concepts-read-the-relationships-of-each-of-them-once-and-in-sorted-order
  (h/with-context [ctx]
    (let [oid (linked-graph! ctx)
          named ["urn:fixture:a" "urn:fixture:c" "urn:fixture:e" "urn:fixture:missing"]
          union (fn [selection]
                  (->> named
                       (mapcat #(o/get-relationships ctx oid (assoc selection :concept %)))
                       distinct (sort-by relationship-key) vec))]
      (doseq [direction [nil :outgoing :incoming :both]
              property [nil "fixture:feeds"]
              :let [selection (cond-> {} direction (assoc :direction direction) property (assoc :property property))
                    got (o/get-relationships ctx oid (assoc selection :concepts named))]]
        (testing (pr-str selection)
          (is (not (h/anomaly? got)) (str got))
          (is (seq got))
          (is (= (union selection) got) "the union of the single-concept reads, each relationship once, sorted")))
      (is (= [] (o/get-relationships ctx oid {:concepts []})) "no concepts select nothing")
      (is (= (o/get-relationships ctx oid {:concept "urn:fixture:a" :direction :both})
             (o/get-relationships ctx oid {:concepts ["urn:fixture:a"] :direction :both}))
          "one concept reads as :concept does"))))

(deftest concepts-and-concept-together-or-with-a-closure-are-rejected
  (h/with-context [ctx]
    (let [oid (linked-graph! ctx)]
      (is (anomaly-says? (o/get-relationships ctx oid {:concept "urn:fixture:a" :concepts ["urn:fixture:b"]}) "concept"))
      (is (anomaly-says? (o/get-relationships ctx oid {:concepts ["urn:fixture:a"] :property "fixture:feeds" :transitive? true})
                         "transitive"))
      (doseq [bad ["urn:fixture:a" 5 [""] [nil] [5] {:a 1}]]
        (is (anomaly-says? (o/get-relationships ctx oid {:concepts bad}) "concepts") (str "concepts " (pr-str bad))))
      (is (anomaly-says? (o/get-relationships ctx oid {:direction :both}) "direction")
          "a direction still needs a concept or concepts")
      (is (= :cognitect.anomalies/not-found
             (:cognitect.anomalies/category (o/get-relationships ctx (random-uuid) {:concepts ["urn:fixture:a"]})))))))
