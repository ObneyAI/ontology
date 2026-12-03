(ns ai.obney.ontology.core.api-schemas
  "Public schema keys and maps registered by the central ontology schema namespace."
  (:require [ai.obney.ontology.core.schemas :as schemas]))

(def common schemas/common)
(def fields schemas/fields)
(def requests schemas/requests)
(def records schemas/records)
(def search schemas/search)
(def traversal schemas/traversal)
(def functions schemas/functions)
(def entries schemas/entries)
