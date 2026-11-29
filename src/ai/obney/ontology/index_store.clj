(ns ai.obney.ontology.index-store
  "Where a derived index lives. A snapshot holds an index's entries and the checkpoint it has
   absorbed, in one value, so the two change together. A new generation becomes current
   atomically."
  (:require [clj-uuid :as uuid]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.nio.channels FileChannel]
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
  (with-key-lock [this key f]
    "Run the function f holding the key's lock against every thread and process sharing the
     store, and return its result."))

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

(defn- atomic-write!
  "Write text to target through a temporary file and an atomic move."
  [^Path target text]
  (let [tmp (Files/createTempFile (.getParent target) ".tmp-" "" no-attributes)]
    (try (Files/writeString tmp ^CharSequence text no-options)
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

(defn- read-current
  "The current snapshot, retrying when a generation is collected between reading the pointer and
   reading its file."
  [^Path dir]
  (loop [attempt 0]
    (let [pointer (path dir "current")
          generation (when (Files/exists pointer (make-array java.nio.file.LinkOption 0))
                       (try (str/trim (Files/readString pointer)) (catch java.nio.file.NoSuchFileException _ nil)))
          snapshot (when generation
                     (try (edn/read-string (Files/readString (path dir generation "snapshot.edn")))
                          (catch java.nio.file.NoSuchFileException _ ::collected)))]
      (cond (nil? generation) nil
            (and (= ::collected snapshot) (< attempt 20)) (recur (inc attempt))
            (= ::collected snapshot) (throw (ex-info "Index generation vanished while being read" {:dir (str dir)}))
            :else snapshot))))

(defn- uuid-behind? [a b] (and a b (uuid/< a b)))

(defn directory-index-store
  "An IndexStore backed by a directory shared by every process that uses the same index. Each
   key gets its own subdirectory holding generation directories, a current pointer file and a
   lock file. A key's lock is an in-process ReentrantLock taken first, then a file lock, because
   a Java file lock belongs to the whole process. Only the newest two generations are kept."
  [root]
  (let [root (.toAbsolutePath (.toPath (io/file root)))
        key-dir (fn [key] (path root (digest (canonical key))))]
    (reify IndexStore
      (read-snapshot [_ key] (read-current (key-dir key)))
      (write-generation! [_ key snapshot]
        (let [dir (key-dir key)
              current (read-current dir)]
          (when (uuid-behind? (:checkpoint snapshot) (:checkpoint current))
            (throw (ex-info "An index checkpoint never moves backwards"
                            {:cognitect.anomalies/category :cognitect.anomalies/conflict
                             :current (:checkpoint current) :attempted (:checkpoint snapshot)})))
          (let [existing (generations dir)
                n (inc (or (peek existing) 0))
                generation (path dir (generation-name n))]
            (Files/createDirectories generation no-attributes)
            (atomic-write! (path generation "snapshot.edn") (pr-str snapshot))
            (atomic-write! (path dir "current") (generation-name n))
            (doseq [old (drop-last 2 (conj existing n))]
              (let [old-dir (path dir (generation-name old))]
                (with-open [stream (Files/newDirectoryStream old-dir)]
                  (doseq [^Path f (iterator-seq (.iterator stream))] (Files/deleteIfExists f)))
                (Files/deleteIfExists old-dir)))
            (generation-name n))))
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
            (finally (.unlock in-process))))))))
