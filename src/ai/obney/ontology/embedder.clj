(ns ai.obney.ontology.embedder
  "The host's text embedder. An index turns concept text into vectors through this protocol; the
   library has no implementation of its own.")

(defprotocol Embedder
  (model-id [this]
    "A string naming the embedding model. Two embedders with the same model id must produce
     comparable vectors, because the id is part of an index's key.")
  (embed-texts [this texts]
    "One vector of numbers per text, in the order of texts. May throw; a catch-up or search that
     embeds through it then fails as a whole."))
