(ns sched-tbd.tools.iviewr.domain.process.job-shop-u
  "(1) Define the a discovery schema for job-shop scheduling problems where each job potentially follows a unique process.
   (2) Define well-formedness constraints for this structure. These can also be used to check the structures produced by the interviewer."
  (:require
   [clojure.pprint :refer [cl-format pprint]]
   [mount.core :as mount :refer [defstate]]
   [sched-tbd.tools.orch.ds-util :as dsu :refer [annotated-schema]]
   [sched-tbd.system-db :as sdb]
   [sched-tbd.util :as util :refer [log!]]))

;;; ============================== Malli Schemas ==============================

(def quantity-schema
  [:map
   [:units (annotated-schema :string)]
   [:value-string (annotated-schema :string)]])

(def thing-with-quantity-schema
  [:map
   [:item-id (annotated-schema :string)]
   [:quantity quantity-schema]])

(def thing-with-origin-schema
  [:map
   [:item-id (annotated-schema :string)]
   [:from (annotated-schema :string)]])

(def thing-schema
  [:or
   :string
   thing-with-quantity-schema
   thing-with-origin-schema])

(def input-with-origin-schema
  [:map
   [:item-id :string]
   [:from :string]])

(def input-schema
  [:or
   thing-schema
   input-with-origin-schema])

(def process-schema
  [:map
   [:process-id (annotated-schema :string)]
   [:inputs {:optional true} (annotated-schema [:vector input-schema])]
   [:outputs {:optional true} (annotated-schema [:vector thing-schema])]
   [:resources {:optional true} (annotated-schema [:vector :string])]
   [:duration {:optional true} (annotated-schema quantity-schema)]])

(def job-shop-u-DS-schema
  [:map {:closed true}
   [:unit-processes [:vector process-schema]]])

;;; ============================== DS Definition ==============================
(dsu/write-ds-lookup! :process/job-shop-unique)

(def job-shop-u
  "A pprinted (JSON?) version of this is what we'll provide to the interviewer at the start of a job-shop-u problem."
  {:id :process/job-shop-unique
   :budget-decrement 0.10
   :keywords ["process sequence" "workcenter" "operation" "task duration" "operation inputs" "operation outputs"]

   :interview-objective (str "These DS-INSTRUCTIONS assumes the interviewees' production operates as a 'true' job shop -- an arrangement where possibly every job has a unique process plan.\n"
                             "The purpose of these DS-INSTRUCTIONS are to describe unit processes of jobs, their inputs, outputs, resources, and (sometimes) typical duration.\n"
                             "A unit process (you might define this term in your interview) is a a fundamental step in the production chain where a specific transformation\n"
                             "or change is applied to a material or component.\n"
                             "The property unit-processes is a list of all processes objects the interviewees deem relevant to production scheduling.\n"
                             "These process objects are similar to those used in other DS, such as process/flow-shop, except that they do not have a subprocesses property.\n"
                             "The process objects will be referenced in the definition of the job's process plan,\n"
                             "but the interview association with this DS does not capture that relation between the job and the processes.\n"
                             "\n"
                             "The examples in the DS are from an automotive machine shop, a quintessential example of a job shop.\n"
                             "We only include two unit processes in the example, but a typical machine shop might have about 50.")
   :DS
   {:unit-processes [{:process-id {:val "hone-cylinder-bores",
                                   :comment (str "ITR: Name processes as you see fit, but make sure there are no duplicate uses of the name as process-id.\n"
                                                 "Though there are subprocesses to honing cylinder bores (e.g. fixturing engine block, selecting honing tools, honing, inspection)\n"
                                                 "the interviewees deemed honing cylinder bores a unit process. This is quite reasonable.")}
                      :inputs {:val ["engine block"]
                               :comment "'inputs' is a list of all the raw materials used to make the product."}
                      :outputs {:val [{:item-id "honed engine block",
                                       :quantity {:units "unit" :value-string "1"}}]
                                :comment (str "ITR: Inputs and outputs can either be simple strings like we used with 'engine block', or objects like this, with an 'item-id' and 'quantity'.\n"
                                              "Use disgression (mindful of the questioning budget) about where you ask for quantities. Start simple and pursue details were the budget allows.")}
                      :resources {:val ["honing machine", "honing tool", "fixture"],
                                  :comment "Resources, unlike inputs, are durable and reusable. Do not ask about quantities of resources; that's a conversation for another interviewer."},
                      :duration {:val {:units "hours", :value-string "2"},
                                 :comment (str "ITR: We use a string for 'value-string' in case interviewees answer it something like 'it varies'.\n"
                                               "You might use a comment to describe the context of this value.\n"
                                               "FTQ: For example, you could ask the interviewees about different durations for honing a straight 4 cylinder block versus a V8 and use their response\n"
                                               "in a comment to elaborate important considerations about the unit process's duration.")}},

                     {:process-id "aluminum-cylinder-head-resurfacing"
                      :inputs ["cylinder head"]
                      :outputs ["flat cylinder head"]
                      :resources {:val ["milling machine"]
                                  :comment "We might have learned in the interview that they use a milling machine for resurfacing aluminum heads and a grinding machine for cast iron heads."}
                      :duration {:val {:units "hours", :value-string "2"},
                                 :comment "The value here does not include leak testing, which is treated as a separate unit process that usually follows resurfacing."}}]}})

;;; Validate at load time
(dsu/validate-DS-instructions job-shop-u job-shop-u-DS-schema)

;;; ============================== DS Util Methods ==============================
(defn completeness-test [_ds] true)

(defmethod dsu/ds-combine :process/job-shop-unique
  [_tag scr ascr]
  (merge ascr scr))

(defmethod dsu/ds-complete? :process/job-shop-unique
  [tag ascr]
  (let [ds (dsu/strip-annotations ascr)
        complete? (completeness-test ds)]
    (log! :info (cl-format nil "{:log-comment \"This is the ASCR for ~A  (complete? =  ~A):~%~S\"}"
                           tag complete? (with-out-str (pprint ds))))
    complete?))

;;; ============================== Initialization ==============================
(defn init-job-shop-u
  []
  (dsu/validate-DS-instructions job-shop-u job-shop-u-DS-schema)
  (let [ds-with-schema (assoc job-shop-u :malli-schema-str (str job-shop-u-DS-schema))]
    (when-not (sdb/same-DS-instructions? ds-with-schema)
      (log! :info "Updating job-shop-unique DS in system DB.")
      (sdb/put-DS-instructions! ds-with-schema))))

(defstate ds-mount
  :start (init-job-shop-u))
