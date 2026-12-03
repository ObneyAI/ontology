(ns ai.obney.ontology.index-store
  "Where a derived index lives. A snapshot holds an index's entries and the checkpoint it has
   absorbed, in one value, so the two change together. A new generation becomes current
   atomically."
  (:require [clj-uuid :as uuid]
            [clojure.data.fressian :as fressian]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.nio ByteBuffer]
           [java.nio.channels FileChannel]
           [java.nio.file Files Path StandardCopyOption StandardOpenOption OpenOption]
           [java.nio.file.attribute FileAttribute]
           [java.util.concurrent ConcurrentHashMap]
           [java.util.concurrent.locks ReentrantLock]))

(defprotocol IndexStore
  (read-snapshot [this key]
    "The key's current snapshot {:checkpoint event-id :entries {...}}, or nil when none exists.
     Never blocks on a writer and never returns a half-written generation.")
  (write-generation! [this key snapshot]
    "Write snapshot as a new generation of key and make it current in one atomic step. Call it
     under with-key-lock. Rejects a snapshot whose checkpoint is behind the current one.")
  (append-changes! [this key changes]
    "Record changes, {:checkpoint event-id :upserts {entry-key entry} :removals #{entry-key}},
     on top of the current snapshot in one atomic step, so read-snapshot returns the current
     snapshot with them applied. Call it under with-key-lock. Rejects a checkpoint behind the
     current one with a :conflict fault.")
  (with-key-lock [this key f]
    "Run the function f holding the key's lock against every thread and process sharing the
     store, and return its result."))

(def ^:private conflict :cognitect.anomalies/conflict)

(defn- count-text
  "Adjust the count of an entry text in a text to [vector count] map."
  [tv text vector delta]
  (let [[v n] (get tv text)
        n (+ (or n 0) delta)]
    (cond (<= n 0) (dissoc tv text)
          :else (assoc tv text [(or v vector) n]))))

(defn- payload
  "What an entry holds for its text: its vector, or for a late-interaction entry its passages,
   or for a host index entry its value."
  [entry]
  (cond (contains? entry :passages) (:passages entry)
        (contains? entry :value) (:value entry)
        :else (:vector entry)))

(defn- text-vectors-of [entries]
  (reduce-kv (fn [tv _ entry] (count-text tv (:text entry) (payload entry) 1)) {} entries))

(defn- indexed
  "The snapshot carrying, as metadata, the map from each held text to its vector and the number
   of entries holding it."
  [snapshot]
  (let [snapshot (select-keys snapshot [:checkpoint :entries])]
    (vary-meta snapshot assoc ::text-vectors (text-vectors-of (:entries snapshot)))))

(defn- apply-changes
  "The snapshot with changes applied: removals, then upserts, the checkpoint moved to the
   changes'. The text to vector map is maintained, not rebuilt."
  [snapshot {:keys [checkpoint upserts removals]}]
  (let [tv (::text-vectors (meta snapshot))
        step (fn [[entries tv] [k entry]]
               (let [old (get entries k)
                     tv (cond-> tv old (count-text (:text old) (payload old) -1))]
                 (if entry
                   [(assoc entries k entry) (count-text tv (:text entry) (payload entry) 1)]
                   [(dissoc entries k) tv])))
        [entries tv] (reduce step [(:entries snapshot {}) tv] (concat (map (fn [k] [k nil]) removals) upserts))]
    (with-meta {:checkpoint checkpoint :entries entries} {::text-vectors tv})))

(defn vector-lookup
  "A function from a text to the vector (for a late-interaction entry, the passages) an entry
   of the snapshot already holds for it, or nil.
   A snapshot read from a directory store maintains the lookup as changes are applied; any
   other snapshot has it built once."
  [snapshot]
  (let [tv (or (::text-vectors (meta snapshot)) (text-vectors-of (:entries snapshot)))]
    (fn [text] (first (get tv text)))))

(def ^:private in-process-locks (ConcurrentHashMap.))

(defn- digest [x]
  (format "%064x" (java.math.BigInteger. 1 (.digest (java.security.MessageDigest/getInstance "SHA-256")
                                                 (.getBytes (pr-str x) "UTF-8")))))

(defn- canonical [x]
  (cond (map? x) (into (sorted-map-by #(compare (pr-str %1) (pr-str %2))) (map (fn [[k v]] [k (canonical v)]) x))
        (sequential? x) (mapv canonical x)
        :else x))

(def ^:private no-attributes (make-array FileAttribute 0))
(def ^:private no-options (make-array OpenOption 0))

(defn- path ^Path [^Path base & names] (reduce (fn [^Path p n] (.resolve p ^String n)) base names))

(def storage-format
  "The format snapshots and change files are written in. It is part of every key's directory
   digest, so a directory written in another format (the EDN of earlier versions could not hold
   float arrays; fressian-1 entries hold no passage texts, and rows are reused by text, so such
   an index would keep returning passages without text) is never read: the new format builds a
   fresh index, which is derived data."
  "fressian-2")

(defn- encode
  "The Fressian bytes of a snapshot or a change set. Float and boolean arrays are written
   natively, so a row comes back bit for bit."
  ^bytes [x]
  (let [^ByteBuffer buffer (fressian/write x)
        bytes (byte-array (.remaining buffer))]
    (.get buffer bytes)
    bytes))

(defn- entries-of
  "Fressian reads a list as a Java list, which is not equal as a map key to the vector it was
   written from; the entry keys and the sequences inside an entry are made vectors again."
  [entries]
  (into {} (map (fn [[k entry]]
                  [(vec k) (cond-> entry
                             (some? (:vector entry)) (update :vector vec)
                             (some? (:passages entry)) (update :passages vec)
                             (instance? java.util.List (:value entry)) (update :value vec))]))
        entries))

(defn- decode
  "A snapshot {:checkpoint :entries} or a change set {:checkpoint :upserts :removals} read from
   its Fressian bytes."
  [^bytes bytes]
  (let [x (fressian/read bytes)]
    (cond-> x
      (contains? x :entries) (update :entries entries-of)
      (contains? x :upserts) (update :upserts entries-of)
      (contains? x :removals) (update :removals #(into #{} (map vec) %)))))

(defn- atomic-write!
  "Write bytes to target through a temporary file and an atomic move."
  [^Path target content]
  (let [^bytes content (if (string? content) (.getBytes ^String content "UTF-8") content)
        tmp (Files/createTempFile (.getParent target) ".tmp-" "" no-attributes)]
    (try (Files/write tmp content ^"[Ljava.nio.file.OpenOption;" no-options)
         (Files/move tmp target (into-array StandardCopyOption [StandardCopyOption/ATOMIC_MOVE
                                                                StandardCopyOption/REPLACE_EXISTING]))
         (finally (Files/deleteIfExists tmp)))))

(defn- generations
  "The generation numbers present for a key directory, ascending."
  [^Path dir]
  (if (Files/isDirectory dir (make-array java.nio.file.LinkOption 0))
    (with-open [stream (Files/newDirectoryStream dir "gen-*")]
      (->> (iterator-seq (.iterator stream))
           (keep #(re-matches #"gen-(\d+)" (str (.getFileName ^Path %))))
           (map #(Long/parseLong (second %)))
           sort vec))
    []))

(defn- generation-name [n] (format "gen-%010d" n))

(def ^:private no-link (make-array java.nio.file.LinkOption 0))
(def default-max-changes
  "How many change files a generation holds before the next change is folded into a new one."
  50)

(defn- change-name
  "The name of the nth change file, Fressian."
  [n]
  (format "change-%010d.fsn" n))

(defn- read-pointer
  "The current pointer, {:generation name :changes n :changed m :base b}, or nil when there is
   none. A pointer is the generation's name, the number of change files it includes, the number
   of entries those files upsert or remove, and the number of entries the generation's snapshot
   holds."
  [^Path dir]
  (let [pointer (path dir "current")]
    (when (Files/exists pointer no-link)
      (try (let [[generation & numbers] (str/split (str/trim (Files/readString pointer)) #"\s+")
                   [changes changed base] (map #(Long/parseLong %) (concat numbers (repeat "0")))]
             {:generation generation :changes changes :changed changed :base base})
           (catch java.nio.file.NoSuchFileException _ nil)))))

(defn- read-file [^Path file] (decode (Files/readAllBytes file)))

(defn- load-snapshot
  "The snapshot a pointer names, from a cached one when it holds the same generation with no
   more changes, reading only the change files after it. Returns ::collected when a file has
   been collected meanwhile."
  [^Path dir {:keys [generation changes]} cached]
  (try
    (let [reuse? (and cached (= generation (:generation cached)) (<= (:changes cached) changes))
          base (if reuse? (:snapshot cached) (indexed (read-file (path dir generation "snapshot.fsn"))))
          from (if reuse? (:changes cached) 0)]
      (reduce (fn [snapshot n] (apply-changes snapshot (read-file (path dir generation (change-name n)))))
              base (range (inc from) (inc changes))))
    (catch java.nio.file.NoSuchFileException _ ::collected)))

(defn- read-current
  "The current snapshot and its pointer, {:pointer p :snapshot s}, or nil when none exists. The
   cache atom holds the last one read for each key directory. Retries when a generation or a
   change file is collected between reading the pointer and reading what it names."
  [^Path dir cache]
  (loop [attempt 0]
    (let [pointer (read-pointer dir)
          cached (get @cache (str dir))
          snapshot (when pointer (load-snapshot dir pointer cached))]
      (cond (nil? pointer) nil
            (and (= ::collected snapshot) (< attempt 20)) (recur (inc attempt))
            (= ::collected snapshot) (throw (ex-info "Index generation vanished while being read" {:dir (str dir)}))
            :else (do (swap! cache assoc (str dir) (assoc pointer :snapshot snapshot))
                      {:pointer pointer :snapshot snapshot})))))

(defn- uuid-behind? [a b] (and a b (uuid/< a b)))

(defn- reject-backwards! [current attempted]
  (when (uuid-behind? attempted (:checkpoint current))
    (throw (ex-info "An index checkpoint never moves backwards"
                    {:cognitect.anomalies/category conflict
                     :current (:checkpoint current) :attempted attempted}))))

(defn- write-new-generation!
  "Write a snapshot as the next generation, point at it, and keep the newest two generations."
  [^Path dir cache snapshot]
  (let [existing (generations dir)
        n (inc (or (peek existing) 0))
        generation (path dir (generation-name n))
        snapshot (indexed snapshot)]
    (Files/createDirectories generation no-attributes)
    (atomic-write! (path generation "snapshot.fsn") (encode (select-keys snapshot [:checkpoint :entries])))
    (atomic-write! (path dir "current") (str (generation-name n) " 0 0 " (count (:entries snapshot))))
    (swap! cache assoc (str dir) {:generation (generation-name n) :changes 0 :snapshot snapshot})
    (doseq [old (drop-last 2 (conj existing n))]
      (let [old-dir (path dir (generation-name old))]
        (with-open [stream (Files/newDirectoryStream old-dir)]
          (doseq [^Path f (iterator-seq (.iterator stream))] (Files/deleteIfExists f)))
        (Files/deleteIfExists old-dir)))
    (generation-name n)))

(defn directory-index-store
  "An IndexStore backed by a directory shared by every process that uses the same index. Each
   key gets its own subdirectory holding generation directories, a current pointer file and a
   lock file. A key's lock is an in-process ReentrantLock taken first, then a file lock, because
   a Java file lock belongs to the whole process. Only the newest two generations are kept.

   A generation directory holds snapshot.fsn, the full snapshot, and change-NNNNNNNNNN.fsn, one
   file per append-changes! call, both Fressian (see `storage-format`). The current pointer file holds the generation's name and the
   numbers described below, \"gen-0000000003 5 7 2000\", and is replaced by an atomic move:
   a reader sees the old pointer or the new one, and a change file is written before a pointer
   names it. The generation's name, the number of change files, the entries they changed and the
   entries of the snapshot are the four fields of the pointer. The next change is folded, with
   everything before it, into a new generation once the generation holds :max-changes change
   files (default `default-max-changes`) or the entries its change files changed would outnumber
   the entries of its snapshot, so a fold costs no more than the changes it absorbs. The store caches the snapshot it last read for each key: the same generation
   with more changes costs a read of only the new change files, another generation a reload."
  ([root] (directory-index-store root {}))
  ([root {:keys [max-changes] :or {max-changes default-max-changes}}]
   (let [root (.toAbsolutePath (.toPath (io/file root)))
         key-dir (fn [key] (path root (digest (canonical (assoc key ::storage-format storage-format)))))
         cache (atom {})]
     (reify IndexStore
       (read-snapshot [_ key] (:snapshot (read-current (key-dir key) cache)))
       (write-generation! [_ key snapshot]
         (let [dir (key-dir key)]
           (reject-backwards! (:snapshot (read-current dir cache)) (:checkpoint snapshot))
           (write-new-generation! dir cache snapshot)))
       (append-changes! [_ key changes]
         (let [dir (key-dir key)
               {:keys [pointer snapshot]} (read-current dir cache)]
           (reject-backwards! snapshot (:checkpoint changes))
           (let [next-snapshot (apply-changes (or snapshot (indexed {:entries {}})) changes)]
             (if (or (nil? pointer)
                   (>= (:changes pointer) max-changes)
                   (> (+ (:changed pointer) (count (:upserts changes)) (count (:removals changes)))
                      (:base pointer)))
               (write-new-generation! dir cache next-snapshot)
               (let [n (inc (:changes pointer))]
                 (atomic-write! (path dir (:generation pointer) (change-name n))
                                (encode (select-keys changes [:checkpoint :upserts :removals])))
                 (atomic-write! (path dir "current")
                                (str (:generation pointer) " " n " "
                                     (+ (:changed pointer) (count (:upserts changes)) (count (:removals changes)))
                                     " " (:base pointer)))
                 (swap! cache assoc (str dir) {:generation (:generation pointer) :changes n :snapshot next-snapshot})
                 (:generation pointer))))))
       (with-key-lock [_ key f]
         (let [dir (key-dir key)
               _ (Files/createDirectories dir no-attributes)
               lock-file (path dir "lock")
               ^ReentrantLock in-process (.computeIfAbsent in-process-locks (str lock-file)
                                                           (reify java.util.function.Function
                                                             (apply [_ _] (ReentrantLock.))))]
           (.lock in-process)
           (try
             (with-open [channel (FileChannel/open lock-file (into-array OpenOption [StandardOpenOption/CREATE StandardOpenOption/WRITE]))]
               (let [file-lock (.lock channel)]
                 (try (f) (finally (.release file-lock)))))
             (finally (.unlock in-process)))))))))
