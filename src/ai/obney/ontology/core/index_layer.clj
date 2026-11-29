(ns ai.obney.ontology.core.index-layer
  "Derived indexes: vectors built from concept text by a host's embedder and kept fresh by
   checkpointed catch-up. An index is never a fact about a concept, so nothing here writes a
   graph event or changes a revision."
  (:require [ai.obney.ontology.core.constraints :as constraints]
            [ai.obney.ontology.core.errors :as errors]
            [ai.obney.ontology.core.footprint :as footprint]
            [ai.obney.ontology.core.state :as state]
            [ai.obney.ontology.embedder :as embedder]
            [ai.obney.ontology.index-store :as store]
            [clojure.string :as str]))

(defn- definition [ctx index-id]
  (let [indexes (:ontology/indexes ctx)]
    (errors/require! (and (map? indexes) (contains? indexes index-id))
                     (str "Index " (pr-str index-id) " is not defined in the context"))
    (let [d (get indexes index-id)]
      (errors/require! (and (= :vector (:kind d)) (seq (:fields d)) (satisfies? embedder/Embedder (:embedder d)))
                       (str "Index " (pr-str index-id) " needs :kind :vector, :fields and an :embedder"))
      d)))

(defn- resolve-index
  "The validated parts of an index in ctx: its definition, store and key. A missing stable store
   identity or index store is incorrect: the projection cache's process-local identity is never
   used."
  [ctx ontology-id index-id]
  (let [d (definition ctx index-id)]
    (errors/require! (some? (:ontology/store-id ctx)) "Index work needs a stable :ontology/store-id")
    (errors/require! (satisfies? store/IndexStore (:ontology/index-store ctx)) "Index work needs an :ontology/index-store")
    (errors/require! (:tenant-id ctx) "Index work needs a tenant")
    {:definition d
     :store (:ontology/index-store ctx)
     :key {:store-id (:ontology/store-id ctx)
           :tenant-id (:tenant-id ctx)
           :ontology-id (state/normalize-id ontology-id)
           :index-id index-id
           :definition (pr-str {:kind (:kind d) :fields (vec (:fields d))
                                :classes (some->> (:classes d) (map constraints/class-name) sort vec)})
           :model (str (embedder/model-id (:embedder d)))}}))

(defn servable-index
  "The index id a search should read, or nil when it uses none. A named index must be defined;
   with none named, exactly one defined vector index is used, and several make the signal
   unservable."
  [ctx {:keys [index embed-query]}]
  (let [vectors (keep (fn [[id d]] (when (= :vector (:kind d)) id)) (:ontology/indexes ctx))]
    (cond (some? index) index
          (some? embed-query) nil
          (= 1 (count vectors)) (first vectors)
          :else nil)))

(defn- covered-text
  "The text an index holds for a concept, or nil when the concept is not covered."
  [{:keys [fields classes]} classes-by-name concept]
  (let [wanted (some->> classes (map constraints/class-name) set)]
    (when (or (nil? wanted)
              (seq (filter wanted (constraints/closure classes-by-name (constraints/concept-class concept)))))
      (let [text (str/join " " (mapcat (fn [field]
                                         (let [v (get concept field)]
                                           (cond (nil? v) []
                                                 (coll? v) (map str (sort-by str v))
                                                 :else [(str v)])))
                                       fields))]
        (when-not (str/blank? text) text)))))

(defn- batch-vectors [embedder texts]
  (if (empty? texts)
    {}
    (let [vectors (embedder/embed-texts embedder (vec texts))]
      (when-not (and (sequential? vectors) (= (count vectors) (count texts)))
        (throw (ex-info "An embedder returns one vector per text"
                        {:cognitect.anomalies/category :cognitect.anomalies/fault :texts (count texts)})))
      (zipmap texts (map vec vectors)))))

(def ^:private relationship-fields
  "Concept fields that are views of its relationships rather than stored on the concept."
  #{:broader :narrower :related :relations})

(def ^:private incremental-floor
  "A catch-up touching at most this many concepts is always incremental, so a tiny index
   still behaves sensibly."
  100)

(def ^:private incremental-fraction
  "A catch-up touching more than this fraction of the index's entries recomputes the whole
   ontology, which then costs about what the change does. Below it, the work follows the
   change, not the size of the graph."
  1/4)

(defn- too-many-to-append? [touched-count held-count]
  (> touched-count (max incremental-floor (* incremental-fraction held-count))))

(defn- touched-keys
  "The [ontology-id uri] of every concept in oid whose covered text the changes may have
   changed, or :whole when they can change coverage itself: a class, predicate or schema change,
   or a change that names no URI, or when they touch more than a quarter of the index's
   entries (and more than the floor)."
  [definition oid held-count changes]
  (let [views? (boolean (some relationship-fields (:fields definition)))
        infos (map footprint/changed changes)]
    (if (some (fn [c] (or (contains? (:whole c) oid)
                          (seq (:claimed-ontologies c))
                          (some (fn [[_ uri]] (nil? uri)) (:concepts c))))
              infos)
      :whole
      (let [ks (into #{} (comp (mapcat (fn [c] (concat (:concepts c) (when views? (:incident c)))))
                               (filter (fn [[o _]] (= oid o))))
                     infos)]
        (if (too-many-to-append? (count ks) held-count) :whole ks)))))

(defn- vectors-for
  "A function from text to its vector: the one an entry already holds, or a fresh one embedded
   in a single batch for the texts none holds."
  [embedder known texts]
  (let [fresh (batch-vectors embedder (into (sorted-set) (remove known) texts))]
    (fn [text] (or (known text) (get fresh text)))))

(defn- rebuild!
  "Recompute the coverage of the whole ontology; write a new generation when it differs."
  [store key definition s oid snapshot head]
  (let [classes (constraints/classes-of s oid)
        held (:entries snapshot {})
        wanted (into {} (keep (fn [c] (when-let [text (covered-text definition classes c)]
                                        [[oid (:uri c)] text])))
                     (state/concepts s {:ids #{oid}}))
        vector-of (vectors-for (:embedder definition) (store/vector-lookup snapshot) (vals wanted))
        entries (into {} (map (fn [[k text]] [k {:text text :vector (vector-of text)}])) wanted)]
    (when (or (not= entries held) (not= head (:checkpoint snapshot)))
      (store/write-generation! store key {:checkpoint head :entries entries}))))

(defn- append!
  "Recompute the covered text of the touched concepts only, each read on its own; record what
   differs, and the checkpoint, even when nothing does."
  [ctx store key definition oid snapshot head touched]
  (let [classes (constraints/classes-of (state/schema-state ctx oid) oid)
        held (:entries snapshot {})
        views? (boolean (some relationship-fields (:fields definition)))
        concept-of (fn [[_ uri :as k]]
                     (let [s (state/point-state ctx oid uri)]
                       (if views? (state/concept-view s k) (get-in s [:concepts k]))))
        wanted (into {} (keep (fn [k] (when-let [c (concept-of k)]
                                        (when-let [text (covered-text definition classes c)] [k text]))))
                     touched)
        changed (into {} (filter (fn [[k text]] (not= text (:text (get held k))))) wanted)
        vector-of (vectors-for (:embedder definition) (store/vector-lookup snapshot) (vals changed))]
    (store/append-changes!
      store key
      {:checkpoint head
       :upserts (into {} (map (fn [[k text]] [k {:text text :vector (vector-of text)}])) changed)
       :removals (into #{} (filter #(and (contains? held %) (not (contains? wanted %)))) touched)})))

(defn catch-up!
  "Apply the graph changes since the index's checkpoint, under the key's lock. Returns
   {:checkpoint event-id :applied n} with n the changes absorbed. Only the concepts the changes
   touch are recomputed and stored; a change that can alter coverage itself, or the first
   catch-up, recomputes the whole ontology and writes a new generation."
  [ctx ontology-id index-id]
  (let [{:keys [definition store key]} (resolve-index ctx ontology-id index-id)
        oid (state/normalize-id ontology-id)]
    (store/with-key-lock
      store key
      (fn []
        (let [snapshot (store/read-snapshot store key)
              checkpoint (:checkpoint snapshot)
              changes (state/read-changes-after ctx oid checkpoint)]
          (if (empty? changes)
            {:checkpoint checkpoint :applied 0}
            (let [head (:event/id (peek changes))
                  touched (if (nil? snapshot) :whole (touched-keys definition oid (count (:entries snapshot)) changes))]
              (if (= :whole touched)
                (let [s (state/read-state (assoc (dissoc ctx :command) :ontology/ids #{oid}))]
                  (errors/require! (get-in s [:ontologies oid]) "Ontology not found")
                  (rebuild! store key definition s oid snapshot head))
                (do (errors/require! (get-in (state/schema-state ctx oid) [:ontologies oid]) "Ontology not found")
                    (append! ctx store key definition oid snapshot head touched)))
              {:checkpoint head :applied (count changes)})))))))

(defn status
  "{:checkpoint :indexed :model} of the index's current snapshot, without catching up."
  [ctx ontology-id index-id]
  (let [{:keys [store key]} (resolve-index ctx ontology-id index-id)
        snapshot (store/read-snapshot store key)]
    {:checkpoint (:checkpoint snapshot) :indexed (count (:entries snapshot)) :model (:model key)}))

(defn- ranked [snapshot query-vector cosine-similarity]
  (->> (:entries snapshot)
       (keep (fn [[[_ uri] {:keys [vector]}]]
               (when-let [score (cosine-similarity query-vector vector)] {:uri uri :score score})))
       (sort-by (juxt (comp - :score) :uri))))

(defn search-items
  "The ranked items of the embedding signal read from an index. :freshness :latest (the default)
   catches the index up first; :available reads it as it stands."
  [ctx ontology-id index-id query-text freshness cosine-similarity]
  (let [{:keys [definition store key]} (resolve-index ctx ontology-id index-id)]
    (when-not (= :available freshness) (catch-up! ctx ontology-id index-id))
    (let [query-vector (first (embedder/embed-texts (:embedder definition) [query-text]))
          snapshot (store/read-snapshot store key)]
      (when (and query-vector snapshot) (ranked snapshot query-vector cosine-similarity)))))

(defn validate!
  "Reject an index request the context cannot serve, naming why."
  [ctx ontology-id index-id]
  (resolve-index ctx ontology-id index-id)
  nil)
