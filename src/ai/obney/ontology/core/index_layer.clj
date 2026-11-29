(ns ai.obney.ontology.core.index-layer
  "Derived indexes: vectors built from concept text by a host's embedder and kept fresh by
   checkpointed catch-up. An index is never a fact about a concept, so nothing here writes a
   graph event or changes a revision."
  (:require [ai.obney.ontology.core.constraints :as constraints]
            [ai.obney.ontology.core.errors :as errors]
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

(defn catch-up!
  "Apply the graph changes since the index's checkpoint, under the key's lock. Returns
   {:checkpoint event-id :applied n} with n the changes absorbed."
  [ctx ontology-id index-id]
  (let [{:keys [definition store key]} (resolve-index ctx ontology-id index-id)
        oid (state/normalize-id ontology-id)
        embedder (:embedder definition)]
    (store/with-key-lock
      store key
      (fn []
        (let [snapshot (store/read-snapshot store key)
              checkpoint (:checkpoint snapshot)
              changes (state/read-changes-after ctx oid checkpoint)]
          (if (empty? changes)
            {:checkpoint checkpoint :applied 0}
            (let [s (state/read-state (assoc (dissoc ctx :command) :ontology/ids #{oid}))
                  _ (errors/require! (get-in s [:ontologies oid]) "Ontology not found")
                  classes (constraints/classes-of s oid)
                  held (:entries snapshot {})
                  held-vectors (into {} (map (fn [[_ {:keys [text vector]}]] [text vector])) held)
                  wanted (into {} (keep (fn [c] (when-let [text (covered-text definition classes c)]
                                                  [[oid (:uri c)] text])))
                               (state/concepts s {:ids #{oid}}))
                  missing (into (sorted-set) (comp (map val) (remove held-vectors)) wanted)
                  fresh (batch-vectors embedder missing)
                  vectors (merge held-vectors fresh)
                  entries (into {} (map (fn [[k text]] [k {:text text :vector (get vectors text)}])) wanted)
                  head (:event/id (peek changes))]
              (when (or (not= entries held) (not= head checkpoint))
                (store/write-generation! store key {:checkpoint head :entries entries}))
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
