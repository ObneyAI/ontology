(ns ai.obney.ontology.core.import-options
  "What an import does with entries that meet stored values or vanished URIs: the options,
   the URIs it names, the values it would replace and the report it returns. Pure over
   graph state, so the same decisions hold on every store."
  (:require [ai.obney.ontology.core.errors :as errors]
            [ai.obney.ontology.core.state :as state]
            [clojure.string :as str]))

(def on-existing-values #{:replace :keep :fail})
(def on-deleted-values #{:recreate :skip})

(defn options!
  "The validated {:on-existing :on-deleted} of an import request, defaults filled."
  [{:keys [on-existing on-deleted]}]
  (let [on-existing (if (nil? on-existing) :replace on-existing)
        on-deleted (if (nil? on-deleted) :recreate on-deleted)]
    (errors/require! (on-existing-values on-existing)
                     (str "Unsupported :on-existing: " (pr-str on-existing) "; use :replace, :keep or :fail"))
    (errors/require! (on-deleted-values on-deleted)
                     (str "Unsupported :on-deleted: " (pr-str on-deleted) "; use :recreate or :skip"))
    {:on-existing on-existing :on-deleted on-deleted}))

(defn- endpoint-names [edge]
  [(or (:subject edge) (:source-uri edge)) (or (:object edge) (:target-uri edge))])

(defn named-uris
  "Every URI an import request names: its entries, their parent links, its relationships'
   endpoints, and the URIs its schema, individuals and triples refer to."
  [{:keys [concepts relationships tbox abox rdf-triples]}]
  (into #{}
        (filter string?)
        (concat (map :uri concepts)
                (mapcat :broader concepts)
                (mapcat endpoint-names relationships)
                (for [records (vals tbox) record records k [:uri :domain :range :datatype]] (get record k))
                (for [individual abox k [:uri :type]] (get individual k))
                (mapcat (comp keys :properties) abox)
                (for [triple rdf-triples k [:subject :predicate :object-uri :datatype]] (get triple k)))))

(defn fates
  "How each named URI resolves against the graph state, only for those that do not simply
   hold a live concept or never held one."
  [s oid uris]
  (into {}
        (keep (fn [uri] (let [fate (state/resolve-uri s oid uri)]
                          (when (#{:redirected :deleted} (:status fate)) [uri fate]))))
        uris))

(defn redirects [fates]
  (into {} (keep (fn [[uri fate]] (when (= :redirected (:status fate)) [uri (:survivor fate)]))) fates))

(defn deleted-uris [fates]
  (into #{} (keep (fn [[uri fate]] (when (= :deleted (:status fate)) uri))) fates))

(defn skip-deleted
  "The request's entries without those naming a deleted URI: the entries themselves, their
   parent links to it, and the relationships that name it."
  [{:keys [concepts relationships] :as request} deleted]
  (cond-> request
    true (assoc :concepts
                (into [] (comp (remove #(deleted (:uri %)))
                               (map #(cond-> % (contains? % :broader)
                                       (update :broader (fn [parents] (into [] (remove deleted) parents))))))
                      concepts))
    (some? relationships)
    (assoc :relationships (into [] (remove #(some deleted (endpoint-names %))) relationships))))

(defn report
  "The three vectors every import result carries, sorted for determinism."
  [conflicts fates]
  {:conflicts (vec (sort-by (juxt #(str (or (:uri %) (:subject %))) #(str (:object %)) #(str (:field %)) pr-str)
                            (distinct conflicts)))
   :deleted (vec (sort-by :uri (for [[uri fate] fates :when (= :deleted (:status fate))]
                                 (cond-> {:uri uri} (:deleted-by fate) (assoc :deleted-by (:deleted-by fate))))))
   :redirected (vec (sort-by :uri (for [[uri fate] fates :when (= :redirected (:status fate))]
                                    {:uri uri :survivor (:survivor fate)})))})

;; =============================================================================
;; Concepts
;; =============================================================================
(def ^:private identity-and-bookkeeping
  #{:concept-id :uri :ontology-id :relationship-id :source-ontology-id :target-ontology-id
    :source-uri :target-uri :predicate :source-id :provenance :created-at :updated-at
    :parent-relationship-ids})

(defn has-none?
  "A field with no value: absent, nil or an empty collection."
  [v]
  (or (nil? v) (and (coll? v) (empty? v))))

(defn- stored-parents [s oid uri]
  (into #{} (map #(nth % 4)) (get-in s [:indexes :parents [oid uri]])))

(defn- stored-value [s oid existing k]
  (if (= :broader k)
    (stored-parents s oid (:uri existing))
    (get existing k)))

(defn- incoming-value [k v]
  (if (= :broader k) (set v) v))

(defn- shown [k v]
  (if (= :broader k) (vec (sort v)) v))

(defn compared-fields
  "The fields of an incoming entry that replacing would store: everything but identity and
   bookkeeping."
  [entry]
  (into {} (remove (comp identity-and-bookkeeping key)) entry))

(defn concept-conflicts
  "Every field where the stored concept has a value and the entry's incoming value differs."
  [s oid existing entry]
  (into []
        (keep (fn [[k v]]
                (let [stored (stored-value s oid existing k) incoming (incoming-value k v)]
                  (when (and (not (has-none? stored)) (not= stored incoming))
                    {:uri (:uri existing) :field k :stored (shown k stored) :incoming (shown k incoming)}))))
        (compared-fields entry)))

(defn keep-entry
  "What an entry adds to the stored concept under :keep: its fields where the concept has
   none, and nothing else. Nil when the concept gains nothing, so no upsert is prepared. The
   stored bookkeeping is kept, apart from :updated-at."
  [s oid existing entry recorded-at]
  (let [filled (into {}
                     (filter (fn [[k v]] (and (not (has-none? v))
                                              (has-none? (stored-value s oid existing k)))))
                     (compared-fields entry))]
    (when (seq filled)
      (assoc filled :uri (:uri existing) :concept-id (:concept-id existing)
             :created-at (:created-at existing) :updated-at recorded-at))))

;; =============================================================================
;; Relationships
;; =============================================================================
(defn relationship-conflicts
  "The metadata conflict of an entry that matches a stored relationship, if any."
  [existing entry]
  (let [stored (:metadata existing) incoming (:metadata entry)]
    (when (and (not (has-none? stored)) (not= stored incoming))
      [{:relationship-id (:relationship-id existing) :subject (:source-uri existing)
        :predicate (:predicate existing) :object (:target-uri existing)
        :field :metadata :stored stored :incoming incoming}])))

(defn conflict-message [conflicts]
  (str "Import conflicts with stored values at "
       (str/join ", " (distinct (map #(or (:uri %) (str (:subject %) " " (:predicate %) " " (:object %)))
                                                conflicts)))))
