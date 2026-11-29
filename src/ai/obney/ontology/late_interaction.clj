(ns ai.obney.ontology.late-interaction
  "The host's late-interaction model, such as ColBERT. A late-interaction index turns concept
   text into token-level rows through this protocol; the library has no implementation of its
   own.")

(defprotocol LateInteractionModel
  (model-id [this]
    "A string naming the model. Two models with the same id must produce comparable rows,
     because the id is part of an index's key.")
  (encode-documents [this texts]
    "One value per text, in the order of texts: a vector of passages, the passages the model
     chooses to split that text into. A passage is {:rows [float-array ...] :skip boolean-array}
     with :skip aligned with :rows: a true position is skipped and counts zero in a score. All
     the rows of a model have one dimension. May throw; a catch-up that encodes through it then
     fails as a whole.")
  (encode-query [this text]
    "{:rows [float-array ...]}, the query's token rows. May throw; a search that encodes
     through it then fails that signal."))
