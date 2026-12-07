(ns sched-tbd.tools.iviewr.domain.operations.gates
  "Discovery Schema for the human gates of the deployed scheduler: where a person decides something
   the pipeline must wait for (release a job, assign a crew), what they see, and what they hand back."
  (:require
   [clojure.string :as str]
   [mount.core :as mount :refer [defstate]]
   [sched-tbd.tools.orch.ds-util :as dsu :refer [annotated-schema]]
   [sched-tbd.system-db :as sdb]
   [sched-tbd.util :as util :refer [log!]]))

;;; ============================== Malli Schemas ==============================
(def gates-DS-schema
  "Malli schema for operations/gates Discovery Schema."
  [:map {:closed true}
   [:decisions
    (annotated-schema
     [:vector
      [:map
       [:decision-id (annotated-schema :string)]
       [:who (annotated-schema :string)]
       [:when (annotated-schema [:enum :before-run :after-run])]
       [:sees (annotated-schema :string)]
       [:hands-back (annotated-schema :string)]]])]
   [:one-more-thing (annotated-schema :string)]])

;;; ============================== DS Definition ==============================
(dsu/write-ds-lookup! :operations/gates)

(def gates
  {:id :operations/gates
   :budget-decrement 0.15
   :keywords ["decide" "release" "assign" "approve" "sign off" "override"]
   :interview-objective
   (str "This DS finds the human gates: points where the deployed scheduler must stop for a person to decide something\n"
        "it cannot (release a blocked job, assign named people to work, approve overtime), and what that person sees and\n"
        "hands back. A gate before the run is answered in the input workbooks (a readiness column, an assignment column);\n"
        "a gate after the run is a question the report asks and the person answers before the plan is used.\n"
        "\n"
        "FTQ: Ask in plain terms, e.g.\n"
        " 'When the scheduler has produced a plan, is there anything a person must decide before it is used, or before\n"
        "  it runs at all: releasing a job whose material just arrived, choosing who does what, approving overtime?\n"
        "  Who decides, what would they want to see, and what would they tell the scheduler back?'\n"
        "\n"
        "ITR: One entry per decision. It is fine for there to be none: then decisions is an empty list and one-more-thing\n"
        "says why. Do not invent gates; record the ones they describe.\n")
   :DS {:decisions
        {:comment (str "ITR: One entry per decision a person must make. when is before-run (answered in the workbooks) or "
                       "after-run (answered from the report). sees: what they look at; hands-back: what they tell the scheduler.")
         :val [{:decision-id "release-blocked-job"
                :who "the production manager"
                :when :before-run
                :sees "the WIP sheet's blocked jobs with the day each blocker should clear"
                :hands-back "readiness set to ready, or the expected clear date, in the WIP sheet"}
               {:decision-id "assign-wiremen"
                :who "the wiring lead"
                :when :after-run
                :sees "the plan's wiring bars for the day with hours per job"
                :hands-back "which named wiremen take each job, written on the printed plan"}]}

        :one-more-thing
        {:comment "ITR: One or two sentences: what the gates have in common, or why there are none."
         :val "Both gates are the manager's; they would rather edit the WIP sheet than answer prompts."}}})

;;; Validate at load time
(dsu/validate-DS-instructions gates gates-DS-schema)

;;; ============================== DS Util Methods ==============================
(defn- merge-by-id
  [existing new-items id-key]
  (let [existing (or existing [])
        ids (set (map id-key existing))]
    (reduce (fn [items item]
              (if (ids (id-key item))
                (mapv #(if (= (id-key %) (id-key item)) item %) items)
                (conj items item)))
            existing new-items)))

(defmethod dsu/ds-combine :operations/gates
  [_tag scr ascr]
  (let [ascr (dsu/strip-annotations ascr) scr (dsu/strip-annotations scr)]
    (if (empty? ascr)
      scr
      (cond-> (merge ascr (dissoc scr :decisions))
        (:decisions scr) (assoc :decisions (merge-by-id (:decisions ascr) (:decisions scr) :decision-id))))))

(defn completeness-test
  [ascr]
  (let [{:keys [decisions one-more-thing]} (dsu/strip-annotations ascr)]
    (and (vector? decisions)
         (not (str/blank? one-more-thing)))))

(defmethod dsu/ds-complete? :operations/gates
  [_tag ascr]
  (completeness-test ascr))

;;; ============================== Initialization ==============================
(defn init-gates
  []
  (dsu/validate-DS-instructions gates gates-DS-schema)
  (let [ds-with-schema (assoc gates :malli-schema-str (str gates-DS-schema))]
    (when-not (sdb/same-DS-instructions? ds-with-schema)
      (log! :info "Updating operations/gates DS in system DB.")
      (sdb/put-DS-instructions! ds-with-schema))))

(defstate ds-mount
  :start (init-gates))
