(ns ai.obney.ontology.late-interaction
  "The host's late-interaction model, such as ColBERT. A late-interaction index turns concept
   text into token-level rows through this protocol; the library has no implementation of its
   own."
  (:require [ai.obney.ontology.core.max-sim :as max-sim]))

(defprotocol LateInteractionModel
  (model-id [this]
    "A string naming the model. Two models with the same id must produce comparable rows,
     because the id is part of an index's key.")
  (encode-documents [this texts]
    "One value per text, in the order of texts: a vector of passages, the passages the model
     chooses to split that text into. A passage is {:rows [float-array ...] :skip boolean-array}
     with :skip aligned with :rows: a true position is skipped and counts zero in a score. A
     passage may also carry :text, a string: the passage's own text; a search then names it
     when the passage scores best (an index built without it names the position only). All
     the rows of a model have one dimension. May throw; a catch-up that encodes through it then
     fails as a whole.")
  (encode-query [this text]
    "{:rows [float-array ...]}, the query's token rows. May throw; a search that encodes
     through it then fails that signal. The encoding may also carry :truncation, a report of
     how the model cut the query: {:query-token-count :maximum-query-tokens :truncated?
     :discarded-token-count}. A model with no such report returns only :rows."))

(defn score
  "The MaxSim of a query against one text's passages, offered alone: the arithmetic of a
   late-interaction index, so an application scores texts in memory exactly as the index does.
   query is an encoding as encode-query returns it (only :rows is read); passages is one text's
   vector of {:rows :skip}, as encode-documents gives it. Returns the best passage's score as a
   double, 0.0 with no passages. Rows of another dimension are a fault."
  ^double [query passages]
  (let [packed-query (max-sim/pack-rows (:rows query))]
    (max-sim/entry-score packed-query (mapv max-sim/pack-passage passages))))

(defn score-texts
  "Each of texts scored against query by MaxSim, with any late-interaction model:
   {:scores [double ...] :query-rows n}, aligned with texts. The query is encoded once and the
   texts in one encode-documents call; each text scores as score does. :query-rows is the number
   of rows in the query's encoding, the ceiling of every score when the model's vectors are
   normalised (a MaxSim sums one best dot product per query row); it is present even with no
   texts. When the query's encoding carries a :truncation report, the result carries it as
   :truncation; otherwise the key is absent."
  [model query texts]
  (let [{:keys [truncation] :as encoded} (encode-query model query)
        passages (encode-documents model (vec texts))]
    (cond-> {:scores (mapv #(score encoded %) passages)
             :query-rows (count (:rows encoded))}
      (some? truncation) (assoc :truncation truncation))))
