(ns ai.obney.ontology.bounded-reads-test
  "Reads and writes cost what they read, return or change, not the size of the graph. Each
   scaling test compares the median cost of one operation on a graph ten times larger. Derived
   from BoundedReads."
  (:require [clojure.set :as set]
            [clojure.test :refer [deftest is testing]]
            [ai.obney.grain.event-store-v3.interface :as es]
            [ai.obney.ontology.core.state :as state]
            [ai.obney.ontology.core.streams :as streams]
            [ai.obney.ontology.embedder :as embedder]
            [ai.obney.ontology.index-store :as index-store]
            [ai.obney.ontology.interface :as o]
            [ai.obney.ontology.support :as h]))

(def ^:private claims-per-target 4)
(def ^:private small 2000)
(def ^:private large 20000)
(def ^:private allowed-ratio
  "A graph ten times larger may cost at most this many times as much per operation."
  2.0)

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

(defn- median-ms
  "The median duration of `measured`, after `prepare` (untimed) before each sample."
  ([measured] (median-ms (fn []) measured))
  ([prepare measured]
   (dotimes [_ 3] (prepare) (measured))
   (let [samples (vec (for [_ (range 9)]
                        (do (prepare)
                            (let [start (System/nanoTime)]
                              (measured)
                              (/ (- (System/nanoTime) start) 1e6)))))]
     (nth (sort samples) 4))))

(defn- scaling
  "Run (operation ctx graph) on a small and a large graph; return {:small ms :large ms :ratio r}."
  [setup operation]
  (let [cost (fn [concepts]
               (h/with-context [base]
                 (let [ctx (setup base)
                       graph (build! ctx concepts)]
                   (operation ctx graph))))
        small-ms (cost small)
        large-ms (cost large)]
    {:small small-ms :large large-ms :ratio (/ large-ms (max small-ms 1e-3))}))

(defn- bounded? [result] (<= (:ratio result) allowed-ratio))

(deftest a-write-costs-about-the-same-on-a-graph-ten-times-larger
  (testing "creating a concept"
    (let [r (scaling identity (fn [ctx {:keys [oid]}]
                                (median-ms #(h/ok! (o/create-concept! ctx oid {:uri (str "urn:fixture:new" (random-uuid)) :label "New" :description "new"})))))]
      (is (bounded? r) (pr-str r))))
  (testing "creating a relationship"
    (let [r (scaling identity (fn [ctx {:keys [oid target]}]
                                (let [claims (atom [])]
                                  (median-ms #(swap! claims conj (:uri (h/ok! (o/create-concept! ctx oid {:uri (str "urn:fixture:claim" (random-uuid)) :label "Claim" :description "claim"}))))
                                             #(h/ok! (o/create-relationship! ctx {:source-ontology-id oid :source-uri target :predicate "urn:fixture:hasClaim"
                                                                                  :target-ontology-id oid :target-uri (peek @claims)}))))))]
      (is (bounded? r) (pr-str r))))
  (testing "updating a concept"
    (let [r (scaling identity (fn [ctx {:keys [oid target]}]
                                (let [id (:concept-id (o/get-concept-by-uri ctx oid target))]
                                  (median-ms #(h/ok! (o/update-concept! ctx oid id {:changes {:attributes {:touched (str (random-uuid))}}}))))))]
      (is (bounded? r) (pr-str r)))))

(deftest point-reads-and-one-hop-traversals-cost-about-the-same-on-a-graph-ten-times-larger
  (doseq [[label read] [["a concept by URI" (fn [ctx {:keys [oid target]}] #(o/get-concept-by-uri ctx oid target))]
                        ["a target and its claims by URI, in one read"
                         (fn [ctx {:keys [oid target]}]
                           #(o/get-concepts ctx {:ontology-id oid
                                                 :uris (into [target] (map (fn [c] (str target "c" c))) (range claims-per-target))}))]
                        ["a concept's relationships" (fn [ctx {:keys [oid target]}] #(o/get-relationships ctx oid {:concept target :property "urn:fixture:hasClaim" :direction :outgoing}))]
                        ["one-hop neighbours" (fn [ctx {:keys [oid target]}] #(o/neighbours ctx oid {:concept target :properties ["urn:fixture:hasClaim"]}))]]]
    (testing label
      (let [r (scaling identity (fn [ctx graph] (median-ms (read ctx graph))))]
        (is (bounded? r) (pr-str r))))))

(defn- counting-embedder []
  (reify embedder/Embedder
    (model-id [_] "counting")
    (embed-texts [_ texts] (mapv (fn [t] [(double (count t)) 1.0]) texts))))

(deftest an-index-catch-up-after-one-change-costs-about-the-same-on-a-graph-ten-times-larger
  (let [setup (fn [base]
                (assoc base :ontology/store-id (random-uuid)
                       :ontology/index-store (index-store/directory-index-store
                                              (.toFile (java.nio.file.Files/createTempDirectory "ontology-bounded-" (make-array java.nio.file.attribute.FileAttribute 0))))
                       :ontology/indexes {:vectors {:kind :vector :fields [:label] :embedder (counting-embedder)}}))
        r (scaling setup (fn [ctx {:keys [oid]}]
                           (h/ok! (o/catch-up-index! ctx oid :vectors))
                           (median-ms #(h/ok! (o/create-concept! ctx oid {:uri (str "urn:fixture:new" (random-uuid)) :label "New" :description "new"}))
                                      #(h/ok! (o/catch-up-index! ctx oid :vectors)))))]
    (is (bounded? r) (pr-str r))))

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
