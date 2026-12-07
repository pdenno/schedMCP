(ns sched-tbd.tools.iviewr.domain.process.scheduling-problem-type
  "Malli-based Discovery Schema to determine the scheduling problem type."
  (:require
   [mount.core :as mount :refer [defstate]]
   [sched-tbd.tools.orch.ds-util :as dsu :refer [annotated-schema]]
   [sched-tbd.system-db :as sdb]
   [sched-tbd.util :as util :refer [log!]]))

;;; ============================== Malli Schemas ==============================
(def problem-type-enum
  [:enum
   :FLOW-SHOP-SCHEDULING-PROBLEM
   :TIMETABLING-PROBLEM
   :PROJECT-SCHEDULING-PROBLEM
   :JOB-SHOP-SCHEDULING-PROBLEM
   :SINGLE-MACHINE-SCHEDULING-PROBLEM])

(def scheduling-problem-type-DS-schema
  "Malli schema for scheduling-problem-type Discovery Schema."
  [:map {:closed true}
   [:principal-problem-type (annotated-schema problem-type-enum)]
   [:problem-components (annotated-schema [:vector problem-type-enum])]
   [:continuous? (annotated-schema :boolean)]
   [:cyclical? (annotated-schema :boolean)]])

;;; ============================== DS Definition ==============================

(def scheduling-problem-type
  {:id :process/scheduling-problem-type
   :budget-decrement 0.10
   :keywords ["flow shop" "job shop" "timetabling" "project scheduling" "single machine scheduling" "production paradigm"]
   :interview-objective
   (str
    "This is typically the DS to use directly after 'process/warm-up';\n"
    "it continues to discover the basic characteristics of the interviewees' scheduling problem.\n"
    "More specifically, the objective of this interview segment is to \n"
    "   1) classify the principal method of scheduling that is most appropriate for the work they do, and\n"
    "   2) make some basic observations about ancillary aspects of scheduling.\n")
   :DS {:principal-problem-type ; ToDo: This is weirdly conflated with production paradigm. Fix it.
        {:val :FLOW-SHOP-SCHEDULING-PROBLEM
         :comment
         (str "The value here should be the problem-type that best characterizes the problem and production system architecture.\n"
              "If the industrial domain is well-known, use your background knowledge to help make this choice.\n"
              "The  value you provide here must be one of the following:\n"
              "\n"
              "   1) FLOW-SHOP-SCHEDULING-PROBLEM: the problem of scheduling jobs where all jobs execute the same tasks in the same order, excepting possibly skipping some tasks in that order for certain product types.\n"
              "      Choose flow shop whenever the process suggests that production resources are laid out to facilitate movement to the next resource.\n"
              "      This is a very common arrangment in production.\n"
              "   2) TIMETABLING-PROBLEM: the problem of assigning collections of resources to event time slots, ensuring that all the resources required for each event are available in its time slot.\n"
              "   3) PROJECT-SCHEDULING-PROBLEM:  the problem of defining start and finish dates to all activities, deliverables, and milestones within an undertaking.\n" ; <=============== ToDo: No DS yet!
              "   4) JOB-SHOP-SCHEDULING-PROBLEM: the problem of scheduling jobs where the order in which the jobs visit machines or workstations may vary as determined by the job type.\n"
              "   5) SINGLE-MACHINE-SCHEDULING-PROBLEM: the problem of choosing the sequence by which each of several jobs use the same resource or set of resources.")} ; <=============== ToDo: No DS yet!

        :problem-components
        {:val [:FLOW-SHOP-SCHEDULING-PROBLEM :JOB-SHOP-SCHEDULING-PROBLEM]
         :comment
         (str "This should be a list of problem-type values that include all the problem types that seem relevant given your conversation so far.\n"
              "For example, whereas in this example the principal-problem-type is a flow-shop, conversation suggests that work might queue for a task the presents a timetabling problem.")}
        :continuous?
        {:val false,
         :comment
         (str "continuous? refers to whether or not, in the principle-problem-type, product flows continuously from one process to the next, as it does in, for example, production of many petroleum products.\n"
              "This might be apparent from the answers that determined the value of problem-type. If not, then you can ask.")},
        :cyclical?
        {:val false,
         :comment
         (str "cyclical? refers to whether or not they seek a system that creates schedules that can be repeated in a pattern.\n"
              "For example, if the made the same collection of products in the same order each week, cyclical? would be true.")}}})

;;; Validate at load time
(dsu/validate-DS-instructions scheduling-problem-type scheduling-problem-type-DS-schema)

;;; ============================== DS Util Methods ==============================
(defmethod dsu/ds-combine :process/scheduling-problem-type
  [_tag scr ascr]
  (merge ascr scr))

(defn completeness-test
  [ascr]
  (and (contains? ascr :principal-problem-type)
       (contains? ascr :problem-components)))

(defmethod dsu/ds-complete? :process/scheduling-problem-type
  [_tag ascr]
  (let [stripped-ascr (dsu/strip-annotations ascr)]
    (completeness-test stripped-ascr)))

;;; ============================== Initialization ==============================
(defn init-scheduling-problem-type
  []
  (dsu/validate-DS-instructions scheduling-problem-type scheduling-problem-type-DS-schema)
  (let [ds-with-schema (assoc scheduling-problem-type :malli-schema-str (str scheduling-problem-type-DS-schema))]
    (when-not (sdb/same-DS-instructions? ds-with-schema)
      (log! :info "Updating scheduling-problem-type DS in system DB.")
      (sdb/put-DS-instructions! ds-with-schema))))

(defstate ds-mount
  :start (init-scheduling-problem-type))
