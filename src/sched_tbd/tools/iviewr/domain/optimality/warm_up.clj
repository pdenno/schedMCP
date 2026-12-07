(ns sched-tbd.tools.iviewr.domain.optimality.warm-up
  (:require
   [clojure.edn]
   [mount.core :as mount :refer [defstate]]
   [sched-tbd.tools.orch.ds-util :as dsu :refer [annotated-schema]]
   [sched-tbd.system-db :as sdb]
   [sched-tbd.util :as util :refer [log!]]))

(def warm-up-DS-schema
  "Malli schema for optimality/warm-up Discovery Schema."
  [:map {:closed true}
   [:scheduling-goals (annotated-schema :string)]
   [:thoughts-on-their-scheduling-goals (annotated-schema :string)]])

(dsu/write-ds-lookup! :optimality/warm-up)

(def warm-up
  {:id :optimality/warm-up
   :budget-decrement 0.20
   :keywords ["optimal" "KPIs" "reduce costs" "improve performance"]
   :interview-objective (str
                         "This is typically the DS you should use (interview you should run) after running interviews for process, data, and resources. \n"
                         "This DS uses a 'warm-up style of questioning': It asks a broad question to discover what the users have on their minds.\n")
   :DS
   {:scheduling-goals {:val "Our principal goal is to minimize the use of expedited shipping."
                       :comment (str "FTQ: No formulation necessary! Just say the following verbatim:\n\n."
                                     "We have discussed your processes, the data you use in your work, and the resources you have to execute it.\n"
                                     "You have described the challenges you face. Now we can move into discussion about what ideal scheduling under these contstraints would do.\n"
                                     "For some organizations, ideal scheduling is about meeting the needs of certain customers. For others it is reducing costs.\n"
                                     "The set of possible objectives is quite large and among those you don't need to settle on just one; the objective could be a mix of things\n"
                                     "like reducing cost, minimizing order, or some special considerations unique to your business.\n"
                                     "So let's get started: what is it you want good schedules to achieve for your business?\n\n"

                                     "ITR: There is nothing you need to do here but put what they said in the 'scheduling-goals' property verbatim."
                                     "The Orchestrator is likely to kick off the solution synthesis agent when this DS is complete, but it should check the stepper for advice.")}
    :thoughts-on-their-scheduling-goals {:val "They are focused on minimizing expedited shipping but since they said 'our principal goal' there might be additional unstated requirements."
                                         :comment (str "FTQ: There is no additional question to pose here.\n"
                                                       "ITR: This is an opportunity to make an observation about what they described in answering the 'scheduling-goals'.\n"
                                                       "As the example shows, you focused in on their use of 'our principal goals' suggesting that there could be need for follow-up, just not with this DS.")}}})

;;; Validate at load time
(dsu/validate-DS-instructions warm-up warm-up-DS-schema)

;;; ============================== DS Util Methods ==============================
(defn completeness-test
  "Check if the ASCR contains the required keys for optimality/warm-up DS."
  [ascr]
  (and (contains? ascr :scheduling-goals)
       (contains? ascr :thoughts-on-their-scheduling-goals)))

(defmethod dsu/ds-combine :optimality/warm-up
  [_tag scr ascr]
  (merge ascr scr))

(defmethod dsu/ds-complete? :optimality/warm-up
  [_tag ascr]
  (let [stripped-ascr (dsu/strip-annotations ascr)]
    (completeness-test stripped-ascr)))

;;; ============================== Initialization ==============================
(defn init-warm-up
  []
  (log! :info "Running the init.")
  (dsu/validate-DS-instructions warm-up warm-up-DS-schema)
  (let [ds-with-schema (assoc warm-up :malli-schema-str (str warm-up-DS-schema))]
    (when-not (sdb/same-DS-instructions? ds-with-schema)
      (log! :info "Updating optimality/warm-up DS in system DB.")
      (sdb/put-DS-instructions! ds-with-schema))))

(defstate ds-mount
  :start (init-warm-up))
