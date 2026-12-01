(ns ai.obney.ontology.indexer
  "The host's own per-concept index. A host index turns the covered text of each concept into a
   value of the host's choosing, such as a duplicate-detection fingerprint, a feature vector
   from its own model or a sync marker, and the library keeps those values current as the graph
   changes. The library has no implementation of its own.")

(defprotocol Indexer
  (indexer-id [this]
    "A string naming the indexer. Two indexers with the same id must produce comparable values,
     because the id is part of an index's key: a changed id builds a new index.")
  (index-texts [this texts]
    "One value per text, in the order of texts. A value is any data Fressian can store (numbers,
     strings, keywords, vectors, maps, sets). Called once per catch-up, with only the texts the
     index does not already hold. May throw; a catch-up that indexes through it then fails as a
     whole."))
