(ns ai.obney.ontology.reranker
  "The host's reranker. A search that names one hands it the top fused candidates and takes its
   order back; the library has no implementation of its own.")

(defprotocol Reranker
  (reranker-id [this]
    "A string naming the reranker, used in the messages of a failed rerank.")
  (rerank [this query candidates]
    "Rank candidates for query. candidates is a vector of the search's records, in fused order.
     Returns {:status :ok :ranked [{:uri u :score s} ...]} in the reranker's order, or
     {:status :failed :message string}. A ranked entry may carry :annotations, a map the search
     returns on that result as :rerank-annotations. The answer may carry :excluded, a collection
     of URIs whose candidates leave the results; a URI both ranked and excluded, annotations that
     are not a map, or :excluded that is not a collection of strings is a failed rerank. May
     throw; a throw is a failed rerank. A candidate it neither ranks nor excludes keeps its
     fused order after the ones it ranked."))
