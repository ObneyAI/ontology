(ns ai.obney.ontology.bounded-reads-more-test
  "Edges of the bounded-write design: tracking what an event touched never changes what the
   reducer produces, the touched keys cover every key an event changed, and the duplicate-
   relationship check still sees a relationship through its inverse and symmetric views."
  (:require [clojure.test :refer [deftest is testing]]
            [ai.obney.grain.event-store-v3.interface :as es]
            [ai.obney.ontology.core.delta :as delta]
            [ai.obney.ontology.core.state :as state]
            [ai.obney.ontology.core.streams :as streams]
            [ai.obney.ontology.interface :as o]
            [ai.obney.ontology.support :as h]))

(defn- rel [oid s p t] {:source-ontology-id oid :source-uri s :predicate p :target-ontology-id oid :target-uri t})

(deftest a-new-relationship-conflicts-with-an-existing-one-seen-through-any-view
  (h/with-context [ctx]
    (let [a (h/graph ctx)]
      (h/ok! (o/register-predicate! ctx a {:predicate "urn:fixture:partOf" :policy {:inverse "urn:fixture:hasPart"}}))
      (h/ok! (o/register-predicate! ctx a {:predicate "urn:fixture:peer" :policy {:symmetric? true}}))
      (doseq [u ["urn:x" "urn:y" "urn:z"]] (h/add! ctx a u))
      (h/ok! (o/create-relationship! ctx (rel a "urn:x" "urn:fixture:partOf" "urn:y")))
      (h/ok! (o/create-relationship! ctx (rel a "urn:x" "urn:fixture:peer" "urn:y")))
      (testing "the same edge"
        (is (h/rejected? #(o/create-relationship! ctx (rel a "urn:x" "urn:fixture:partOf" "urn:y")))))
      (testing "the inverse view of a stored edge"
        (is (h/rejected? #(o/create-relationship! ctx (rel a "urn:y" "urn:fixture:hasPart" "urn:x")))))
      (testing "the symmetric view of a stored edge"
        (is (h/rejected? #(o/create-relationship! ctx (rel a "urn:y" "urn:fixture:peer" "urn:x")))))
      (testing "an edge no stored edge or view has"
        (h/ok! (o/create-relationship! ctx (rel a "urn:x" "urn:fixture:partOf" "urn:z")))
        (h/ok! (o/create-relationship! ctx (rel a "urn:z" "urn:fixture:peer" "urn:y")))))))

(deftest tracking-what-an-event-touched-never-changes-the-reducer-output
  (h/with-context [ctx]
    (let [a (h/graph ctx)
          id #(:concept-id (o/get-concept-by-uri ctx %1 %2))]
      (h/ok! (o/register-predicate! ctx a {:predicate "urn:fixture:partOf" :policy {:inverse "urn:fixture:hasPart"}}))
      (doseq [u ["urn:root" "urn:saw" "urn:blade" "urn:old"]] (h/add! ctx a u))
      (h/ok! (o/create-concept! ctx a (assoc (h/concept "urn:child") :broader ["urn:root"])))
      (h/ok! (o/update-concept! ctx a (id a "urn:child") {:changes {:broader ["urn:saw"]}}))
      (h/ok! (o/create-relationship! ctx (rel a "urn:blade" "urn:fixture:partOf" "urn:saw")))
      (h/ok! (o/rename-concept! ctx a (id a "urn:old") {:new-uri "urn:renamed"}))
      (let [events (into [] (es/read (:event-store ctx) {:tenant-id (:tenant-id ctx) :types o/graph-event-types}))]
        (loop [before {} [event & more] events]
          (when event
            (let [plain (state/apply-event before event)
                  tracked (state/apply-event (delta/track before) event)
                  touched (::delta/touched tracked)]
              (is (= plain (dissoc tracked ::delta/touched)) (pr-str (:event/type event)))
              (is (not (contains? plain ::delta/touched)))
              (doseq [field [:concepts :edges]
                      k (set (concat (keys (get before field)) (keys (get plain field))))
                      :when (and (not (contains? streams/delta-events (:event/type event)))
                                 (not= (get-in before [field k]) (get-in plain [field k])))]
                (is (contains? (get touched field) k) (pr-str (:event/type event) field k))))
            (recur (state/apply-event before event) more)))))))
