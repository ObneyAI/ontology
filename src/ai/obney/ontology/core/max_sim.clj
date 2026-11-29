(ns ai.obney.ontology.core.max-sim
  "Exact MaxSim over rows packed into primitive arrays. A passage's rows are packed once, when
   the entry is built, into one float array with its dimension and a boolean mask; scoring is
   then a loop over primitives with no boxing, destructuring or sequence in it.")

(set! *warn-on-reflection* true)

(defn- fault [message data]
  (ex-info message (assoc data :cognitect.anomalies/category :cognitect.anomalies/fault)))

(defn- row-array ^floats [row]
  (cond (instance? (Class/forName "[F") row) row
        (and (sequential? row) (every? number? row)) (float-array row)
        :else (throw (fault "A late-interaction row is a float array" {:row (str (class row))}))))

(defn pack-rows
  "Pack a sequence of rows into {:n rows :dim width :data float[n*dim]}, copying them. Rows of
   different widths are a fault."
  [rows]
  (let [arrays (mapv row-array rows)
        n (count arrays)
        dim (if (zero? n) 0 (alength ^floats (first arrays)))
        data (float-array (* n dim))]
    (dotimes [i n]
      (let [^floats a (nth arrays i)]
        (when-not (= dim (alength a))
          (throw (fault "The rows of a late-interaction passage have one dimension" {:expected dim :actual (alength a)})))
        (System/arraycopy a 0 data (* i dim) dim)))
    {:n n :dim dim :data data}))

(defn pack-passage
  "Pack {:rows [float-array ...] :skip boolean-array} into {:n :dim :data :skip}. The mask must
   be a boolean array aligned with the rows. A :text, the passage's own text, is kept when
   present and must be a string."
  [{:keys [rows skip text] :as passage}]
  (let [packed (pack-rows rows)]
    (when-not (instance? (Class/forName "[Z") skip)
      (throw (fault "A late-interaction passage has a boolean-array :skip" {:skip (str (class skip))})))
    (when-not (= (:n packed) (alength ^booleans skip))
      (throw (fault "A late-interaction passage's :skip is aligned with its :rows" {:rows (:n packed) :skip (alength ^booleans skip)})))
    (when (and (contains? passage :text) (not (string? text)))
      (throw (fault "A late-interaction passage's :text is a string" {:text (str (class text))})))
    (cond-> (assoc packed :skip (aclone ^booleans skip))
      (contains? passage :text) (assoc :text text))))

(defn passage-score
  "The MaxSim of a packed query against a packed passage: for each query row, the best dot
   product over the passage's rows, a skipped position offering 0.0 instead of its dot, summed
   over the query rows. An empty passage scores 0.0."
  ^double [query passage]
  (let [nq (long (:n query))
        n (long (:n passage))]
    (if (or (zero? nq) (zero? n))
      0.0
      (let [dim (long (:dim query))
            _ (when-not (= dim (long (:dim passage)))
                (throw (fault "The query and the index's rows have one dimension" {:query dim :index (:dim passage)})))
            ^floats q (:data query)
            ^floats d (:data passage)
            ^booleans skip (:skip passage)]
        (loop [i 0 total 0.0]
          (if (< i nq)
            (let [qo (* i dim)
                  best (loop [j 0 best Double/NEGATIVE_INFINITY]
                         (if (< j n)
                           (let [offered (double
                                          (if (aget skip j)
                                            0.0
                                            (let [doff (* j dim)]
                                              (loop [k 0 acc 0.0]
                                                (if (< k dim)
                                                  (recur (inc k) (+ acc (* (double (aget q (+ qo k))) (double (aget d (+ doff k))))))
                                                  acc)))))]
                             (recur (inc j) (if (> offered best) offered best)))
                           best))]
              (recur (inc i) (+ total best)))
            total))))))

(defn entry-best
  "A concept's best passage: {:score s :index i}, the first of equal maxima. A concept with no
   passages scores 0.0 and has no best passage (:index nil)."
  [query passages]
  (let [np (count passages)]
    (loop [p 0 best Double/NEGATIVE_INFINITY best-index nil]
      (if (< p np)
        (let [s (passage-score query (nth passages p))]
          (if (> s best)
            (recur (inc p) s p)
            (recur (inc p) best best-index)))
        (if (zero? np) {:score 0.0 :index nil} {:score best :index best-index})))))

(defn entry-score
  "A concept's score: its best passage's. A concept with no passages scores 0.0."
  ^double [query passages]
  (double (:score (entry-best query passages))))
