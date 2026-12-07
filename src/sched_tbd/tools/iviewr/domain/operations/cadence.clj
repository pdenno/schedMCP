(ns sched-tbd.tools.iviewr.domain.operations.cadence
  "Discovery Schema for the scheduling cadence of the deployed scheduler: horizon, rescheduling
   interval, frozen zone, beyond-horizon rule. The generator reads this ASCR into the repository's
   config.toml. The shift pattern is not asked here: it is the :process/work-patterns ASCR, established
   before the first solution, and the DPO's time base. Terms are defined in docs/glossary.md, 'Deployment'."
  (:require
   [clojure.string :as str]
   [mount.core :as mount :refer [defstate]]
   [sched-tbd.tools.orch.ds-util :as dsu :refer [annotated-schema]]
   [sched-tbd.system-db :as sdb]
   [sched-tbd.util :as util :refer [log!]]))

;;; ============================== Malli Schemas ==============================
(def cadence-DS-schema
  "Malli schema for operations/cadence Discovery Schema."
  [:map {:closed true}
   [:scheduling-horizon-days (annotated-schema [:int {:min 1}])]
   [:rescheduling-interval (annotated-schema [:enum :each-shift :daily :weekly :on-demand])]
   [:frozen-zone-hours (annotated-schema [:int {:min 0}])]
   [:planning-start-rule (annotated-schema :string)]
   [:beyond-horizon-rule (annotated-schema :string)]
   [:one-more-thing {:optional true} (annotated-schema :string)]])

;;; ============================== DS Definition ==============================
(dsu/write-ds-lookup! :operations/cadence)

(def cadence
  {:id :operations/cadence
   :budget-decrement 0.15
   :keywords ["horizon" "how far ahead" "reschedule" "frozen" "beyond the horizon"]
   :interview-objective
   (str "This DS establishes the cadence of the deployed scheduler, which the user decides:\n"
        "  - scheduling horizon: how many working days ahead the plan covers;\n"
        "  - rescheduling interval: how often the plan is redone (each shift, daily, weekly, on demand);\n"
        "  - frozen zone: how far into the plan work is left as already decided when it is redone (0 if none);\n"
        "  - what to do with jobs due far beyond the horizon (leave them out, or keep them in the plan?).\n"
        "The shifts and working days were established earlier (:process/work-patterns); do not ask about them again.\n"
        "\n"
        "FTQ: Ask in at most two questions, in plain terms, e.g.\n"
        " 'When you run the scheduler, how far ahead should the plan reach, and how often would you redo it? When you redo\n"
        "  it, should work already started (or promised to a crew for today) stay where it is?'\n"
        "then, if needed:\n"
        " 'Should orders due well beyond the plan's reach be left out of it?'\n"
        "\n"
        "ITR: Convert their words to numbers: 'two weeks' is 10 working days; 'this shift stays put' is a frozen zone of\n"
        "one shift's hours. Record the plan's start rule in their words ('next working day, start of first shift').\n")
   :DS {:scheduling-horizon-days
        {:comment "ITR: Working days the plan covers. 'Two weeks' is 10."
         :val 10}

        :rescheduling-interval
        {:comment "ITR: One of each-shift, daily, weekly, on-demand."
         :val :daily}

        :frozen-zone-hours
        {:comment "ITR: Hours from the plan's start during which the previous plan's assignments are kept; 0 if they re-plan everything."
         :val 8}

        :planning-start-rule
        {:comment "ITR: When the plan starts, in their words."
         :val "the next working day, at the start of the first shift"}

        :beyond-horizon-rule
        {:comment "ITR: What to do with orders due beyond the horizon: leave them out, or keep them in the plan so capacity is reserved."
         :val "leave out orders due more than 10 working days past the horizon; keep the rest so their work can start early"}

        :one-more-thing
        {:comment "ITR: Anything else about timing: a weekly planning meeting, month-end rushes, a second shift only in season."
         :val "They add a second shift in the last two weeks of each quarter."}}})

;;; Validate at load time
(dsu/validate-DS-instructions cadence cadence-DS-schema)

;;; ============================== DS Util Methods ==============================
(defn completeness-test
  [ascr]
  (let [{:keys [scheduling-horizon-days rescheduling-interval frozen-zone-hours planning-start-rule
                beyond-horizon-rule]} (dsu/strip-annotations ascr)]
    (and (int? scheduling-horizon-days)
         (keyword? rescheduling-interval)
         (int? frozen-zone-hours)
         (not (str/blank? planning-start-rule))
         (not (str/blank? beyond-horizon-rule)))))

(defmethod dsu/ds-combine :operations/cadence
  [_tag scr ascr]
  (merge (dsu/strip-annotations ascr) (dsu/strip-annotations scr)))

(defmethod dsu/ds-complete? :operations/cadence
  [_tag ascr]
  (completeness-test ascr))

;;; ============================== Initialization ==============================
(defn init-cadence
  []
  (dsu/validate-DS-instructions cadence cadence-DS-schema)
  (let [ds-with-schema (assoc cadence :malli-schema-str (str cadence-DS-schema))]
    (when-not (sdb/same-DS-instructions? ds-with-schema)
      (log! :info "Updating operations/cadence DS in system DB.")
      (sdb/put-DS-instructions! ds-with-schema))))

(defstate ds-mount
  :start (init-cadence))
