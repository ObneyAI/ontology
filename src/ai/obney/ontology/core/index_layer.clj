(ns ai.obney.ontology.core.index-layer
  "Derived indexes: vectors built from concept text by a host's embedder, or token rows built by
   a host's late-interaction model, kept fresh by checkpointed catch-up. The kinds differ only in
   what is computed from a text and how an entry is ranked; everything else is shared. An index is never a fact about a concept, so nothing here writes a
   graph event or changes a revision."
  (:require [ai.obney.ontology.core.constraints :as constraints]
            [ai.obney.ontology.core.errors :as errors]
            [ai.obney.ontology.core.footprint :as footprint]
            [ai.obney.ontology.core.state :as state]
            [ai.obney.ontology.core.max-sim :as max-sim]
            [ai.obney.ontology.embedder :as embedder]
            [ai.obney.ontology.index-store :as store]
            [ai.obney.ontology.indexer :as indexer]
            [ai.obney.ontology.late-interaction :as li]
            [clojure.string :as str]))

(defn- batch-vectors [embedder texts]
  (if (empty? texts)
    {}
    (let [vectors (embedder/embed-texts embedder (vec texts))]
      (when-not (and (sequential? vectors) (= (count vectors) (count texts)))
        (throw (ex-info "An embedder returns one vector per text"
                        {:cognitect.anomalies/category :cognitect.anomalies/fault :texts (count texts)})))
      (zipmap texts (map vec vectors)))))

(defn- batch-passages [model texts]
  (if (empty? texts)
    {}
    (let [encoded (li/encode-documents model (vec texts))]
      (when-not (and (sequential? encoded) (= (count encoded) (count texts)))
        (throw (ex-info "A late-interaction model returns one vector of passages per text"
                        {:cognitect.anomalies/category :cognitect.anomalies/fault :texts (count texts)})))
      (zipmap texts (map (fn [passages]
                           (when-not (sequential? passages)
                             (throw (ex-info "A late-interaction model returns a vector of passages per text"
                                             {:cognitect.anomalies/category :cognitect.anomalies/fault})))
                           (mapv max-sim/pack-passage passages))
                         encoded)))))

(defn- batch-values [indexer texts]
  (if (empty? texts)
    {}
    (let [values (indexer/index-texts indexer (vec texts))]
      (when-not (and (sequential? values) (= (count values) (count texts)))
        (throw (ex-info "An indexer returns one value per text"
                        {:cognitect.anomalies/category :cognitect.anomalies/fault :texts (count texts)})))
      (zipmap texts values))))

(def ^:private kinds
  "What differs between index kinds; everything else in this namespace is shared. :provider is
   the definition key holding the host's model, :payload the entry key holding what the model
   made of the text, :compute a function from the definition and the texts to a map from each
   text to its payload."
  {:vector {:provider :embedder
            :payload :vector
            :provider? #(satisfies? embedder/Embedder %)
            :needs "an :embedder"
            :model-id embedder/model-id
            :compute (fn [definition texts] (batch-vectors (:embedder definition) texts))}
   :late-interaction {:provider :model
                      :payload :passages
                      :provider? #(satisfies? li/LateInteractionModel %)
                      :needs "a :model"
                      :model-id li/model-id
                      :compute (fn [definition texts] (batch-passages (:model definition) texts))}
   :host {:provider :indexer
          :payload :value
          :provider? #(satisfies? indexer/Indexer %)
          :needs "an :indexer"
          :model-id indexer/indexer-id
          :compute (fn [definition texts] (batch-values (:indexer definition) texts))}})

(defn- kind-of [definition] (get kinds (:kind definition)))

(defn- well-formed-field?
  "A field is a keyword (a concept field), or a non-empty vector: a concept field keyword followed
   by keys, each a keyword or a string."
  [field]
  (or (keyword? field)
      (and (vector? field)
           (seq field)
           (keyword? (first field))
           (every? #(or (keyword? %) (string? %)) (rest field)))))

(defn- definition
  "The validated definition of an index in ctx. A kind, when given, is the one the caller reads."
  [ctx index-id expected-kind]
  (let [indexes (:ontology/indexes ctx)]
    (errors/require! (and (map? indexes) (contains? indexes index-id))
                     (str "Index " (pr-str index-id) " is not defined in the context"))
    (let [d (get indexes index-id)
          kind (kind-of d)]
      (errors/require! (and kind (seq (:fields d)) ((:provider? kind) (get d (:provider kind))))
                       (if kind
                         (str "Index " (pr-str index-id) " needs :kind " (pr-str (:kind d)) ", :fields and " (:needs kind))
                         (str "Index " (pr-str index-id) " needs :kind :vector, :late-interaction or :host, :fields and a model")))
      (doseq [field (:fields d)]
        (errors/require! (well-formed-field? field)
                         (str "Index " (pr-str index-id) " has an ill-formed field " (pr-str field)
                              ": a field is a concept field keyword, or a vector of a concept field keyword and keys (keywords or strings)")))
      (errors/require! (or (nil? expected-kind) (= expected-kind (:kind d)))
                       (str "Index " (pr-str index-id) " is a " (pr-str (:kind d)) " index, not a " (pr-str expected-kind) " one"))
      d)))

(defn- resolve-index
  "The validated parts of an index in ctx: its definition, store and key. A missing stable store
   identity or index store is incorrect: the projection cache's process-local identity is never
   used."
  ([ctx ontology-id index-id] (resolve-index ctx ontology-id index-id nil))
  ([ctx ontology-id index-id expected-kind]
  (let [d (definition ctx index-id expected-kind)]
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
           :model (str ((:model-id (kind-of d)) (get d (:provider (kind-of d)))))}})))

(defn- sole-index-of-kind [ctx kind]
  (let [ids (keep (fn [[id d]] (when (= kind (:kind d)) id)) (:ontology/indexes ctx))]
    (when (= 1 (count ids)) (first ids))))

(defn servable-index
  "The index id a search should read, or nil when it uses none. A named index must be defined;
   with none named, exactly one defined vector index is used, and several make the signal
   unservable."
  [ctx {:keys [index]}]
  (if (some? index) index (sole-index-of-kind ctx :vector)))

(defn servable-late-interaction-index
  "The index id the late-interaction signal should read, or nil when it has none: the named
   :late-interaction-index, else the only late-interaction index the context defines."
  [ctx {:keys [late-interaction-index]}]
  (if (some? late-interaction-index) late-interaction-index (sole-index-of-kind ctx :late-interaction)))

(defn- covered-text
  "The text an index holds for a concept, or nil when the concept is not covered."
  [{:keys [fields classes]} classes-by-name concept]
  (let [wanted (some->> classes (map constraints/class-name) set)]
    (when (or (nil? wanted)
              (seq (filter wanted (constraints/closure classes-by-name (constraints/concept-class concept)))))
      (let [text (str/join " " (mapcat (fn [field]
                                         (let [v (if (vector? field) (get-in concept field) (get concept field))]
                                           (cond (nil? v) []
                                                 (coll? v) (map str (sort-by str v))
                                                 :else [(str v)])))
                                       fields))]
        (when-not (str/blank? text) text)))))

(def ^:private relationship-fields
  "Concept fields that are views of its relationships rather than stored on the concept."
  #{:broader :narrower :related :relations})

(defn- relationship-view?
  "Whether any field of the definition is, or is a path rooted at, a relationship view."
  [definition]
  (boolean (some (fn [field] (contains? relationship-fields (if (vector? field) (first field) field)))
                 (:fields definition))))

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
  (let [views? (relationship-view? definition)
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

(defn- payloads-for
  "A function from text to its payload (vector or passages): the one an entry already holds, or
   a fresh one computed in a single batch for the texts none holds."
  [definition known texts]
  (let [fresh ((:compute (kind-of definition)) definition (into (sorted-set) (remove known) texts))]
    (fn [text] (or (known text) (get fresh text)))))

(defn- entry-of [definition text payload]
  {:text text (:payload (kind-of definition)) payload})

(defn- rebuild!
  "Recompute the coverage of the whole ontology; write a new generation when it differs."
  [store key definition s oid snapshot head]
  (let [classes (constraints/classes-of s oid)
        held (:entries snapshot {})
        wanted (into {} (keep (fn [c] (when-let [text (covered-text definition classes c)]
                                        [[oid (:uri c)] text])))
                     (state/concepts s {:ids #{oid}}))
        payload-of (payloads-for definition (store/vector-lookup snapshot) (vals wanted))
        entries (into {} (map (fn [[k text]] [k (entry-of definition text (payload-of text))])) wanted)]
    (when (or (not= entries held) (not= head (:checkpoint snapshot)))
      (store/write-generation! store key {:checkpoint head :entries entries}))))

(defn- append!
  "Recompute the covered text of the touched concepts only, all read in one read; record what
   differs, and the checkpoint, even when nothing does."
  [ctx store key definition oid snapshot head touched]
  (let [classes (constraints/classes-of (state/schema-state ctx oid) oid)
        held (:entries snapshot {})
        views? (relationship-view? definition)
        s (when (seq touched) (state/concepts-state ctx #{oid} (map second touched)))
        concept-of (fn [k] (if views? (state/concept-view s k) (get-in s [:concepts k])))
        wanted (into {} (keep (fn [k] (when-let [c (concept-of k)]
                                        (when-let [text (covered-text definition classes c)] [k text]))))
                     touched)
        changed (into {} (filter (fn [[k text]] (not= text (:text (get held k))))) wanted)
        payload-of (payloads-for definition (store/vector-lookup snapshot) (vals changed))]
    (store/append-changes!
      store key
      {:checkpoint head
       :upserts (into {} (map (fn [[k text]] [k (entry-of definition text (payload-of text))])) changed)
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

(defn entries
  "Every entry of the index, {:uri :text :value} by URI: the concept's covered text and what the
   index's provider made of it (a vector, the passages, or the host's value). :freshness :latest
   (the default) catches the index up first; :available reads it as it stands."
  [ctx ontology-id index-id freshness]
  (let [{:keys [definition store key]} (resolve-index ctx ontology-id index-id)
        payload (:payload (kind-of definition))]
    (when-not (= :available freshness) (catch-up! ctx ontology-id index-id))
    (->> (:entries (store/read-snapshot store key))
         (map (fn [[[_ uri] entry]] {:uri uri :text (:text entry) :value (get entry payload)}))
         (sort-by :uri)
         vec)))

(defn- ranked [snapshot query-vector cosine-similarity]
  (->> (:entries snapshot)
       (keep (fn [[[_ uri] {:keys [vector]}]]
               (when-let [score (cosine-similarity query-vector vector)] {:uri uri :score score})))
       (sort-by (juxt (comp - :score) :uri))))

(defn- ranked-by-max-sim [snapshot query]
  (->> (:entries snapshot)
       (map (fn [[[_ uri] {:keys [passages]}]]
              (let [{:keys [score index]} (max-sim/entry-best query passages)
                    text (:text (when index (nth passages index)))]
                (cond-> {:uri uri :score score}
                  index (assoc :best-passage (cond-> {:index index} text (assoc :text text)))))))
       (sort-by (juxt (comp - :score) :uri))))

(defn search-items
  "The ranked items of the embedding signal read from a vector index. :freshness :latest (the
   default) catches the index up first; :available reads it as it stands."
  [ctx ontology-id index-id query-text freshness cosine-similarity]
  (let [{:keys [definition store key]} (resolve-index ctx ontology-id index-id :vector)]
    (when-not (= :available freshness) (catch-up! ctx ontology-id index-id))
    (let [query-vector (first (embedder/embed-texts (:embedder definition) [query-text]))
          snapshot (store/read-snapshot store key)]
      (when (and query-vector snapshot) (ranked snapshot query-vector cosine-similarity)))))

(defn search-late-interaction-items
  "The ranked items of the late-interaction signal read from a late-interaction index: each
   concept scored by exact MaxSim of the query's rows against its best passage, ties by URI.
   :freshness is as for search-items."
  [ctx ontology-id index-id query-text freshness]
  (let [{:keys [definition store key]} (resolve-index ctx ontology-id index-id :late-interaction)]
    (when-not (= :available freshness) (catch-up! ctx ontology-id index-id))
    (let [encoded (li/encode-query (:model definition) query-text)
          _ (when-not (and (map? encoded) (sequential? (:rows encoded)))
              (throw (ex-info "A late-interaction model's query encoding is {:rows [float-array ...]}"
                              {:cognitect.anomalies/category :cognitect.anomalies/fault})))
          query (max-sim/pack-rows (:rows encoded))
          snapshot (store/read-snapshot store key)]
      (when snapshot (ranked-by-max-sim snapshot query)))))

(defn- resolution-index
  "The vector index an import's similarity matching reads: the policy's :index, else the only
   vector index the context defines. Several with none named, or none at all, are incorrect."
  [ctx policy]
  (let [named (:index policy)
        vector-ids (sort-by str (keep (fn [[id d]] (when (= :vector (:kind d)) id)) (:ontology/indexes ctx)))]
    (cond
      (some? named) named
      (= 1 (count vector-ids)) (first vector-ids)
      (empty? vector-ids)
      (errors/fail! :cognitect.anomalies/incorrect
                    "A resolution :similarity-threshold compares meaning through a vector index, and the context defines none; define one in :ontology/indexes, or drop the threshold to match labels alone")
      :else
      (errors/fail! :cognitect.anomalies/incorrect
                    (str "A resolution :similarity-threshold compares meaning through one vector index; name it with the policy's :index, one of "
                         (str/join ", " (map pr-str vector-ids)))))))

(defn semantic-resolution
  "What an import's similarity matching needs, or nil when the policy asks for none (no
   :similarity-threshold). A threshold needs a vector index, so a missing or ambiguous one is
   rejected here, before anything is read. When the policy matches (:match-labels?), the index
   is caught up to the graph's current head first. The result holds the held entries, the index's
   model and two functions: :text-of, the text the index would hold for a concept, and :embed, a
   map from texts to the vectors the index's embedder gives them. Vectors it makes are for the
   comparison only; nothing here is stored."
  [ctx ontology-id policy]
  (when (contains? policy :similarity-threshold)
    (let [index-id (resolution-index ctx policy)
          {:keys [definition store key]} (resolve-index ctx ontology-id index-id :vector)]
      (when (:match-labels? policy)
        (catch-up! ctx ontology-id index-id)
        {:model (:model key)
         :entries (:entries (store/read-snapshot store key) {})
         :text-of (fn [classes concept] (covered-text definition classes concept))
         :embed (fn [texts] (batch-vectors (:embedder definition) texts))}))))

(defn validate!
  "Reject an index request the context cannot serve, naming why. A kind names the kind of index
   the request reads."
  ([ctx ontology-id index-id] (validate! ctx ontology-id index-id nil))
  ([ctx ontology-id index-id kind]
   (resolve-index ctx ontology-id index-id kind)
   nil))
