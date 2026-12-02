(ns ai.obney.ontology.bounded-reads-test
  "Reads and writes cost what they read, return or change, not the size of the graph. Each
   scaling test counts the work one operation does (store calls, events read back, events the
   projection reducers apply, events appended, texts embedded) on a graph and on one ten times
   larger, and requires the counts to be equal. Counts do not depend on machine load; wall time
   is printed for information and never asserted. Derived from BoundedReads."
  (:require [clojure.set :as set]
            [clojure.test :as test :refer [deftest is testing]]
            [ai.obney.grain.event-store-v3.interface :as es]
            [ai.obney.grain.event-store-v3.interface.protocol :as event-protocol]
            [ai.obney.ontology.core.state :as state]
            [ai.obney.ontology.core.streams :as streams]
            [ai.obney.ontology.embedder :as embedder]
            [ai.obney.ontology.index-store :as index-store]
            [ai.obney.ontology.interface :as o]
            [ai.obney.ontology.support :as h]))

(def ^:private claims-per-target 4)
(def ^:private small 2000)
(def ^:private large 20000)

(defn- build!
  "An ontology of targets, each with four claims linked by hasClaim: `concepts` concepts in all."
  [ctx concepts]
  (let [oid (h/graph ctx)
        targets (quot concepts (inc claims-per-target))]
    (h/ok! (o/register-predicate! ctx oid {:predicate "urn:fixture:hasClaim" :policy {}}))
    (doseq [batch (partition-all 100 (range targets))]
      (h/ok! (o/import-contribution!
              ctx oid
              {:contribution-id (random-uuid) :expected-revision (o/get-revision ctx oid)
               :source {:source-id (random-uuid) :content-hash (str (first batch))}
               :concepts (vec (mapcat (fn [t] (cons {:uri (str "urn:fixture:t" t) :label (str "Target " t) :description "a target"}
                                                    (for [c (range claims-per-target)]
                                                      {:uri (str "urn:fixture:t" t "c" c) :label (str "Claim " c " of " t)
                                                       :description "a claim" :attributes {:support c}})))
                                      batch))
               :relationships (vec (for [t batch c (range claims-per-target)]
                                     {:source-uri (str "urn:fixture:t" t) :predicate "urn:fixture:hasClaim"
                                      :target-uri (str "urn:fixture:t" t "c" c)}))})))
    {:oid oid :target (str "urn:fixture:t" (quot targets 2))}))

(def ^:private work-keys
  [:store-reads :events-read :events-reduced :append-calls :events-appended :texts-embedded])

(defn- tally [] (zipmap work-keys (repeatedly #(atom 0))))
(defn- bump! [tally k n] (swap! (get tally k) + n))

(defn- counting-store
  "An event store that counts the reads made of it, the events those reads hand back, and the
   appends made and the events they carry."
  [store tally]
  (reify event-protocol/EventStore
    (start [this] this)
    (stop [this] this)
    (tenants [_] (es/tenants store))
    (append [_ args]
      (bump! tally :append-calls 1)
      (bump! tally :events-appended (count (:events args)))
      (es/append store args))
    (read [_ query]
      (bump! tally :store-reads 1)
      (let [result (es/read store query)]
        (reify clojure.lang.IReduceInit
          (reduce [_ f init]
            (reduce (fn [acc e] (bump! tally :events-read 1) (f acc e)) init result)))))))

(defn- counting-embedder [tally]
  (reify embedder/Embedder
    (model-id [_] "counting")
    (embed-texts [_ texts] (bump! tally :texts-embedded (count texts)) (mapv (fn [t] [(double (count t)) 1.0]) texts))))

(defn- work
  "Run `prepare` (not counted), then `measured`, and return what `measured` did: store reads,
   events read back from the store, events the projection reducers applied, appends and events
   appended, texts embedded; plus the wall time in ms (information only)."
  [tally prepare measured]
  (prepare)
  (doseq [v (vals tally)] (reset! v 0))
  (let [start (System/nanoTime)]
    (measured)
    (assoc (update-vals tally deref) :ms (/ (- (System/nanoTime) start) 1e6))))

(defn- scaling
  "Run (operation ctx graph work) on a small and a large graph, where (work prepare measured)
   counts one execution of `measured` after a warm-up; return {:small counts :large counts}."
  [setup operation]
  (let [cost (fn [concepts]
               (let [tally (tally)
                     reduced-events (:events-reduced tally)
                     apply-event state/apply-event]
                 (with-redefs [state/apply-event (fn [s e] (swap! reduced-events inc) (apply-event s e))]
                   (h/with-context [base]
                     (let [ctx (setup (assoc base :ontology/store-id (random-uuid)
                                             :event-store (counting-store (:event-store base) tally))
                                      tally)
                           graph (build! ctx concepts)
                           measure (fn measure
                                     ([measured] (measure (fn []) measured))
                                     ([prepare measured]
                                      (prepare) (measured)
                                      (work tally prepare measured)))]
                       (operation ctx graph measure))))))]
    {:small (cost small) :large (cost large)}))

(defn- same-work
  "The counts equal on the small and the large graph, and something was counted."
  [{:keys [small large] :as r}]
  (println (str "  " (test/testing-contexts-str) "\n    small graph: " (pr-str small) "\n    large graph: " (pr-str large)))
  (is (= (select-keys small work-keys) (select-keys large work-keys))
      (str "a graph ten times larger costs the same work: " (pr-str r)))
  (is (pos? (reduce + (vals (select-keys small work-keys)))) "the counters saw the operation"))

(deftest a-write-costs-about-the-same-on-a-graph-ten-times-larger
  (testing "creating a concept"
    (same-work (scaling (fn [ctx _] ctx)
                        (fn [ctx {:keys [oid]} measure]
                          (measure #(h/ok! (o/create-concept! ctx oid {:uri (str "urn:fixture:new" (random-uuid)) :label "New" :description "new"})))))))
  (testing "creating a relationship"
    (same-work (scaling (fn [ctx _] ctx)
                        (fn [ctx {:keys [oid target]} measure]
                          (let [claims (atom [])]
                            (measure #(swap! claims conj (:uri (h/ok! (o/create-concept! ctx oid {:uri (str "urn:fixture:claim" (random-uuid)) :label "Claim" :description "claim"}))))
                                     #(h/ok! (o/create-relationship! ctx {:source-ontology-id oid :source-uri target :predicate "urn:fixture:hasClaim"
                                                                          :target-ontology-id oid :target-uri (peek @claims)}))))))))
  (testing "updating a concept"
    (same-work (scaling (fn [ctx _] ctx)
                        (fn [ctx {:keys [oid target]} measure]
                          (let [id (:concept-id (o/get-concept-by-uri ctx oid target))]
                            (measure #(h/ok! (o/update-concept! ctx oid id {:changes {:attributes {:touched (str (random-uuid))}}})))))))))

(deftest point-reads-and-one-hop-traversals-cost-about-the-same-on-a-graph-ten-times-larger
  (doseq [[label read] [["a concept by URI" (fn [ctx {:keys [oid target]}] #(o/get-concept-by-uri ctx oid target))]
                        ["a target and its claims by URI, in one read"
                         (fn [ctx {:keys [oid target]}]
                           #(o/get-concepts ctx {:ontology-id oid
                                                 :uris (into [target] (map (fn [c] (str target "c" c))) (range claims-per-target))}))]
                        ["a concept's relationships" (fn [ctx {:keys [oid target]}] #(o/get-relationships ctx oid {:concept target :property "urn:fixture:hasClaim" :direction :outgoing}))]
                        ["one-hop neighbours" (fn [ctx {:keys [oid target]}] #(o/neighbours ctx oid {:concept target :properties ["urn:fixture:hasClaim"]}))]]]
    (testing label
      (same-work (scaling (fn [ctx _] ctx) (fn [ctx graph measure] (measure (read ctx graph))))))))

(deftest an-index-catch-up-after-one-change-costs-about-the-same-on-a-graph-ten-times-larger
  (let [setup (fn [base tally]
                (assoc base
                       :ontology/index-store (index-store/directory-index-store
                                              (.toFile (java.nio.file.Files/createTempDirectory "ontology-bounded-" (make-array java.nio.file.attribute.FileAttribute 0))))
                       :ontology/indexes {:vectors {:kind :vector :fields [:label] :embedder (counting-embedder tally)}}))]
    (same-work (scaling setup (fn [ctx {:keys [oid]} measure]
                                (h/ok! (o/catch-up-index! ctx oid :vectors))
                                (measure #(h/ok! (o/create-concept! ctx oid {:uri (str "urn:fixture:new" (random-uuid)) :label "New" :description "new"}))
                                         #(h/ok! (o/catch-up-index! ctx oid :vectors))))))))

(defn- changed-keys
  "Every key whose value differs between two maps: the whole-state comparison the tags must
   agree with."
  [a b]
  (filter #(not= (get a %) (get b %)) (set/union (set (keys a)) (set (keys b)))))

(defn- expected-tags
  "The tags an event must carry, computed by comparing the whole state before and after it."
  [before after event]
  (let [oid (:ontology-id event)
        changes (:changes event)
        delta? (contains? streams/delta-events (:event/type event))
        edge-keys (if delta?
                    (concat (keys (get-in changes [:relationships :upserts])) (get-in changes [:relationships :removals]))
                    (changed-keys (:edges before) (:edges after)))
        edges (mapcat #(keep (fn [s] (get-in s [:edges %])) [before after]) edge-keys)
        endpoints (set (mapcat (fn [e] [[(:source-ontology-id e) (:source-uri e)] [(:target-ontology-id e) (:target-uri e)]]) edges))
        concepts (set/union (set (if delta?
                                   (concat (keys (get-in changes [:concepts :upserts])) (get-in changes [:concepts :removals]))
                                   (changed-keys (:concepts before) (:concepts after)))) endpoints)
        affected (set (remove nil? (concat [oid (:source-ontology-id event) (:target-ontology-id event)] (map first endpoints))))]
    (into (cond-> (set (map #(vector :ontology %) affected))
            (:request-id event) (conj (streams/request-tag (streams/request-ontology-id event) (:request-id event)))
            (:contribution-id event) (conj [:contribution (:contribution-id event)])
            (get-in event [:source :source-id]) (conj [:source (get-in event [:source :source-id])]
                                                    [:source-version (streams/identity-id [oid (get-in event [:source :source-id])
                                                                                          (get-in event [:source :content-hash])])]))
          (concat (map (fn [[id uri]] (streams/concept-tag id uri)) concepts)
                  (keep (fn [key] (when-let [id (or (get-in after [:concepts key :concept-id]) (get-in before [:concepts key :concept-id]))]
                                   [:concept-id id])) concepts)
                  (map #(vector :ontology-relationships %) (set (map first endpoints)))))))

(deftest every-event-is-tagged-with-exactly-what-it-changed
  (h/with-context [ctx]
    (let [a (h/graph ctx)
          b (:ontology-id (h/ok! (o/create-ontology! ctx {:name "Other" :scope :domain :base-uri "urn:other:"})))
          id #(:concept-id (o/get-concept-by-uri ctx %1 %2))]
      (h/ok! (o/register-predicate! ctx a {:predicate "urn:fixture:partOf" :policy {:inverse "urn:fixture:hasPart" :transitive? true}}))
      (h/ok! (o/register-predicate! ctx a {:predicate "urn:fixture:near" :policy {:cross-ontology? true}}))
      (h/ok! (o/declare-class! ctx a {:class "Tool"}))
      (doseq [uri ["urn:root" "urn:saw" "urn:blade" "urn:glue" "urn:old" "urn:dupe"]]
        (h/ok! (o/create-concept! ctx a {:uri uri :label uri :description uri :entity-type "Tool"})))
      (h/ok! (o/create-concept! ctx a {:uri "urn:child" :label "Child" :description "child" :broader ["urn:root"]}))
      (h/ok! (o/create-concept! ctx b {:uri "urn:far" :label "Far" :description "far"}))
      (h/ok! (o/update-concept! ctx a (id a "urn:child") {:changes {:broader ["urn:saw"] :attributes {:k 1}}}))
      (let [rel (h/ok! (o/create-relationship! ctx {:source-ontology-id a :source-uri "urn:blade" :predicate "urn:fixture:partOf"
                                                    :target-ontology-id a :target-uri "urn:saw"}))
            cross (h/ok! (o/create-relationship! ctx {:source-ontology-id a :source-uri "urn:glue" :predicate "urn:fixture:near"
                                                      :target-ontology-id b :target-uri "urn:far"}))]
        (h/ok! (o/update-relationship! ctx a (:relationship-id rel) {:metadata {:source "manual"}}))
        (h/ok! (o/retract-relationship! ctx a (:relationship-id cross) {})))
      (h/ok! (o/rename-concept! ctx a (id a "urn:old") {:new-uri "urn:renamed"}))
      (h/ok! (o/merge-concepts! ctx a (id a "urn:dupe") {:target-concept-id (id a "urn:glue")}))
      (h/ok! (o/delete-concept! ctx a (id a "urn:renamed") {}))
      (h/ok! (o/import-contribution! ctx a (h/request ctx a [(h/concept "urn:imported") (assoc (h/concept "urn:imported-child") :broader ["urn:imported"])])))
      (h/ok! (o/update-ontology! ctx a {:description "changed"}))
      (let [events (into [] (es/read (:event-store ctx) {:tenant-id (:tenant-id ctx) :types o/graph-event-types}))]
        (is (< 15 (count events)) "the sequence covers every kind of write")
        (loop [before {} [event & more] events checked 0]
          (if-not event
            (is (= (count events) checked))
            (let [after (state/apply-event before event)
                  data (state/event-data event)]
              (is (= (expected-tags before after data) (set (:event/tags event))) (pr-str (:event/type event)))
              (recur after more (inc checked)))))))))

(deftest a-filtered-search-checks-the-store-the-same-number-of-times-on-a-graph-ten-times-larger
  (let [search (fn [request] (fn [ctx {:keys [oid]} measure]
                               (measure #(is (seq (o/search ctx oid (merge {:query-text "claim" :signals #{:lexical} :limit 10} request)))
                                             "the search found candidates"))))
        reads (fn [{:keys [small large]}] [(:store-reads small) (:store-reads large)])
        filtered {:related [{:property "urn:fixture:hasClaim" :direction :incoming}]
                  :attributes [{:path [:support] :values [1 2]}]}
        cost (fn [request] (reads (scaling (fn [ctx _] ctx) (search request))))]
    (testing "a relationship requirement and an attribute requirement"
      (let [[small large] (cost filtered)]
        (println (str "  " (test/testing-contexts-str) " store reads: small " small ", large " large))
        (is (pos? small))
        (is (= small large) "the store is checked as often on a graph ten times larger")))
    (testing "several relationship requirements, one naming the concepts at the other end"
      (let [[small large] (cost {:related [{:property "urn:fixture:hasClaim" :direction :incoming}
                                           {:property "urn:fixture:hasClaim" :direction :incoming :concepts ["urn:fixture:t0" "urn:fixture:t1"]}]})]
        (is (= small large))))
    (testing "several properties in one requirement cost the checks of one"
      (let [[small large] (cost {:related [{:properties ["urn:fixture:hasClaim" "skos:related" "skos:broader" "skos:narrower"] :direction :incoming}]})
            [one-small _] (cost {:related [{:property "urn:fixture:hasClaim" :direction :incoming}]})]
        (is (= small large))
        (is (= small one-small) "as many store checks as one property")))
    (testing "the checks do not grow with the number of candidates the requirements consider"
      (let [[plain-small plain-large] (cost {})]
        (is (= plain-small plain-large))))))
