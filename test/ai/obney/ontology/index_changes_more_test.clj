(ns ai.obney.ontology.index-changes-more-test
  "The edges of the incremental index store: atomic visibility of appended changes, folding,
   a cache that notices another instance's writes, and a checkpoint that never moves backwards.
   Derived from CheckpointedCatchUp and BoundedReads."
  (:require [clojure.test :refer [deftest is testing]]
            [ai.obney.ontology.embedder :as embedder]
            [ai.obney.ontology.index-store :as index-store]
            [ai.obney.ontology.interface :as o]
            [ai.obney.ontology.support :as h]))

(defn- temp-root []
  (.toFile (java.nio.file.Files/createTempDirectory "ontology-index-changes-more-" (make-array java.nio.file.attribute.FileAttribute 0))))

(def ^:private key-a {:store-id "s" :tenant-id "t" :ontology-id "o" :index-id :vectors :definition "d" :model "m"})

(defn- event-id [n] (java.util.UUID/fromString (format "00000000-0000-7000-8000-%012d" n)))

(defn- entry [n] {:text (str "text " n) :vector [(double n) 1.0]})

(defn- append! [store n]
  (index-store/with-key-lock store key-a
    #(index-store/append-changes! store key-a {:checkpoint (event-id n) :upserts {["o" (str "urn:" n)] (entry n)} :removals #{}})))

(deftest appended-changes-are-visible-to-a-new-snapshot-read
  (let [store (index-store/directory-index-store (temp-root))]
    (index-store/with-key-lock store key-a
      #(index-store/write-generation! store key-a {:checkpoint (event-id 0) :entries {["o" "urn:0"] (entry 0)}}))
    (append! store 1)
    (index-store/with-key-lock store key-a
      #(index-store/append-changes! store key-a {:checkpoint (event-id 2) :upserts {} :removals #{["o" "urn:0"]}}))
    (let [snapshot (index-store/read-snapshot store key-a)]
      (is (= (event-id 2) (:checkpoint snapshot)))
      (is (= #{["o" "urn:1"]} (set (keys (:entries snapshot))))))))

(deftest appending-to-a-key-with-no-snapshot-creates-one
  (let [store (index-store/directory-index-store (temp-root))]
    (append! store 1)
    (is (= {:checkpoint (event-id 1) :entries {["o" "urn:1"] (entry 1)}} (index-store/read-snapshot store key-a)))))

(deftest a-checkpoint-behind-the-current-one-is-a-conflict
  (let [store (index-store/directory-index-store (temp-root))]
    (append! store 5)
    (let [fault (try (append! store 3) nil (catch clojure.lang.ExceptionInfo e (ex-data e)))]
      (is (= :cognitect.anomalies/conflict (:cognitect.anomalies/category fault))))
    (is (= (event-id 5) (:checkpoint (index-store/read-snapshot store key-a))) "the rejected change left the index as it was")))

(deftest a-reader-during-appends-sees-a-state-before-or-after-never-between
  (let [store (index-store/directory-index-store (temp-root) {:max-changes 7})
        stop (atom false)
        reader (future (loop [seen []]
                         (let [snapshot (index-store/read-snapshot store key-a)
                               seen (cond-> seen snapshot (conj snapshot))]
                           (if @stop seen (recur seen)))))]
    (dotimes [n 60] (append! store (inc n)))
    (reset! stop true)
    (let [snapshots @reader
          consistent? (fn [{:keys [checkpoint entries]}]
                        (let [n (Long/parseLong (subs (str checkpoint) 24))]
                          (= (set (map #(vector "o" (str "urn:" %)) (range 1 (inc n)))) (set (keys entries)))))]
      (is (seq snapshots))
      (is (every? consistent? snapshots) "every snapshot holds exactly the entries up to its checkpoint"))))

(deftest a-fold-keeps-every-entry-and-only-the-newest-two-generations
  (let [root (temp-root)
        store (index-store/directory-index-store root {:max-changes 3})]
    (dotimes [n 20] (append! store (inc n)))
    (let [snapshot (index-store/read-snapshot store key-a)
          fresh (index-store/read-snapshot (index-store/directory-index-store root {:max-changes 3}) key-a)
          generations (->> (file-seq root) (filter #(and (.isDirectory %) (re-matches #"gen-\d+" (.getName %)))))]
      (is (= 20 (count (:entries snapshot))))
      (is (= snapshot fresh) "a process that never saw the appends reads the same snapshot")
      (is (<= (count generations) 2))
      (is (every? #(<= (count (filter (fn [f] (re-matches #"change-\d+\.edn" (.getName f))) (.listFiles %))) 3) generations)
          "no generation holds more change files than the bound"))))

(deftest the-cache-notices-changes-another-instance-wrote
  (let [root (temp-root)
        a (index-store/directory-index-store root)
        b (index-store/directory-index-store root)]
    (append! a 1)
    (is (= 1 (count (:entries (index-store/read-snapshot b key-a)))) "b caches the state a wrote")
    (append! a 2)
    (is (= 2 (count (:entries (index-store/read-snapshot b key-a)))) "b notices a change file written after it cached")
    (dotimes [n 80] (append! b (+ 3 n)))
    (is (= 82 (count (:entries (index-store/read-snapshot a key-a)))) "a notices b's changes, folded into new generations")))

(deftest a-text-held-by-another-entry-keeps-its-vector-after-a-removal
  (let [store (index-store/directory-index-store (temp-root))
        same {:text "same" :vector [1.0 2.0]}]
    (index-store/with-key-lock store key-a
      #(index-store/append-changes! store key-a {:checkpoint (event-id 1) :upserts {["o" "a"] same ["o" "b"] same} :removals #{}}))
    (index-store/with-key-lock store key-a
      #(index-store/append-changes! store key-a {:checkpoint (event-id 2) :upserts {} :removals #{["o" "a"]}}))
    (is (= [1.0 2.0] ((index-store/vector-lookup (index-store/read-snapshot store key-a)) "same")))
    (index-store/with-key-lock store key-a
      #(index-store/append-changes! store key-a {:checkpoint (event-id 3) :upserts {} :removals #{["o" "b"]}}))
    (is (nil? ((index-store/vector-lookup (index-store/read-snapshot store key-a)) "same")) "no entry holds it any more")))

(defn- counting-embedder [calls]
  (reify embedder/Embedder
    (model-id [_] "counting")
    (embed-texts [_ texts] (swap! calls + (count texts)) (mapv (fn [t] [(double (count t)) 1.0]) texts))))

(deftest a-relationship-change-recomputes-an-index-over-relationship-fields
  (h/with-context [base]
    (let [ctx (assoc base :ontology/store-id (random-uuid)
                     :ontology/index-store (index-store/directory-index-store (temp-root))
                     :ontology/indexes {:vectors {:kind :vector :fields [:label :broader :narrower] :embedder (counting-embedder (atom 0))}})
          graph (h/graph ctx)
          snapshot #(index-store/read-snapshot (:ontology/index-store ctx)
                                               (-> (#'ai.obney.ontology.core.index-layer/resolve-index ctx graph :vectors) :key))]
      (h/ok! (o/create-concept! ctx graph {:uri "urn:parent" :label "Parent" :description "d"}))
      (h/ok! (o/create-concept! ctx graph {:uri "urn:child" :label "Child" :description "d"}))
      (h/ok! (o/catch-up-index! ctx graph :vectors))
      (is (= "Child" (get-in (snapshot) [:entries [(:ontology-id (o/get-concept-by-uri ctx graph "urn:child")) "urn:child"] :text])))
      (h/ok! (o/update-concept! ctx graph (:concept-id (o/get-concept-by-uri ctx graph "urn:child")) {:changes {:broader ["urn:parent"]}}))
      (h/ok! (o/catch-up-index! ctx graph :vectors))
      (is (= "Child urn:parent" (get-in (snapshot) [:entries [(:ontology-id (o/get-concept-by-uri ctx graph "urn:child")) "urn:child"] :text]))
          "the child's text now holds its parent")
      (is (= "Parent urn:child" (get-in (snapshot) [:entries [(:ontology-id (o/get-concept-by-uri ctx graph "urn:parent")) "urn:parent"] :text]))
          "and the parent's, which no event named, holds its child"))))

(defn- recording-store [root writes]
  (let [store (index-store/directory-index-store root)]
    (reify index-store/IndexStore
      (read-snapshot [_ key] (index-store/read-snapshot store key))
      (write-generation! [_ key snapshot]
        (swap! writes conj [:generation (count (:entries snapshot))])
        (index-store/write-generation! store key snapshot))
      (append-changes! [_ key changes]
        (swap! writes conj [:changes (count (:upserts changes)) (count (:removals changes))])
        (index-store/append-changes! store key changes))
      (with-key-lock [_ key f] (index-store/with-key-lock store key f)))))

(defn- import! [ctx graph prefix n]
  (h/ok! (o/import-contribution!
          ctx graph
          {:contribution-id (random-uuid) :expected-revision (o/get-revision ctx graph)
           :source {:source-id (random-uuid) :content-hash prefix}
           :concepts (vec (for [i (range n)] {:uri (str "urn:" prefix i) :label (str prefix " " i) :description "d"}))})))

(deftest a-catch-up-touching-a-small-fraction-of-a-large-index-is-appended-not-rebuilt
  (h/with-context [base]
    (let [writes (atom [])
          ctx (assoc base :ontology/store-id (random-uuid)
                     :ontology/index-store (recording-store (temp-root) writes)
                     :ontology/indexes {:vectors {:kind :vector :fields [:label] :embedder (counting-embedder (atom 0))}})
          graph (h/graph ctx)]
      (import! ctx graph "base" 3000)
      (h/ok! (o/catch-up-index! ctx graph :vectors))
      (reset! writes [])
      (import! ctx graph "more" 150)
      (h/ok! (o/catch-up-index! ctx graph :vectors))
      (is (= [[:changes 150 0]] @writes) "150 of 3000 entries are appended, not rewritten as a generation")
      (is (= 3150 (:indexed (o/index-status ctx graph :vectors)))))))

(deftest a-catch-up-touching-most-of-an-index-is-rebuilt
  (h/with-context [base]
    (let [writes (atom [])
          ctx (assoc base :ontology/store-id (random-uuid)
                     :ontology/index-store (recording-store (temp-root) writes)
                     :ontology/indexes {:vectors {:kind :vector :fields [:label] :embedder (counting-embedder (atom 0))}})
          graph (h/graph ctx)]
      (import! ctx graph "base" 400)
      (h/ok! (o/catch-up-index! ctx graph :vectors))
      (reset! writes [])
      (import! ctx graph "more" 300)
      (h/ok! (o/catch-up-index! ctx graph :vectors))
      (is (= [[:generation 700]] @writes) "300 of 400 entries is more than a quarter: a rebuild"))))
