(ns sched-tbd.tools.iviewr.domain.process.job-shop
  "Malli-based Discovery Schema for a job-shop scheduling problem.
   This structure defines work to be performed in typical job."
  (:require
   [clojure.pprint :refer [cl-format pprint]]
   [mount.core :as mount :refer [defstate]]
   [sched-tbd.tools.orch.ds-util :as dsu :refer [annotated-schema]]
   [sched-tbd.system-db :as sdb]
   [sched-tbd.util :as util :refer [log!]]))

;;; ============================== Malli Schemas ==============================

(def job-shop-DS-schema
  "Malli schema for job-shop Discovery Schema."
  [:map {:closed true}
   [:classifiable-jobs? (annotated-schema :boolean)]])

;;; ============================== DS Definition ==============================
(dsu/write-ds-lookup! :process/job-shop)

(def job-shop
  "A printed (JSON?) version of this is what we'll provide to the interviewer at the start of a job-shop problem."
  {:id :process/job-shop
   :budget-decrement 0.10
   :keywords ["process sequence" "workcenter" "operation" "task duration" "operation inputs" "operation outputs"]
   :interview-objective (str "These DS-INSTRUCTIONS assumes the interviewees' production processes are organized as a job shop.\n"
                             "We have two separate approaches to model job shop scheduling problems: in one of these, the jobs are classified to match a small (less than a dozen or so)\n"
                             "different process plans; in the other, a process plans will need to be specified for each job.\n"
                             "The purpose of these DS-INSTRUCTIONS is only to determine which of these two subclasses of job shop models should be pursued.\n"
                             "Once this is determined, the orchestrator will likely then choose either DS 'process/job-shop-classifiable' or 'process/job-shop-unique' corresponding\n"
                             "respectively to the two separate approaches just described.\n"
                             "The two types are mutually exclusive: if you decide that 'classifiable-jobs?' is true, the orchestator will then pursue DS instructions 'process/job-shop-classifiable'.\n"
                             "This is good, because we don't have good instructions for 'process/job-shop-unique' currently!")
   :DS
   {:classifiable-jobs? {:val true,
                         :comment (str "This property is true only in the case that it seems reasonable to pre-classify jobs as corresponding to a small collection (a dozen or so) process plans.\n"
                                       "If, in contrast, it seems more reasonable for the the firm to define a (possibly unique) production process for each job, classifiable-jobs? should be false.\n"
                                       "FTQ: It is reasonable to ask whether defining a process plan for each job is part of their workflow.")}}})

;;; Validate at load time
(dsu/validate-DS-instructions job-shop job-shop-DS-schema)

;;; ============================== DS Util Methods ==============================
(defn completeness-test [_ds] true)

(defmethod dsu/ds-combine :process/job-shop
  [_tag scr ascr]
  (merge ascr scr))

(defmethod dsu/ds-complete? :process/job-shop
  [tag ascr]
  (let [ds (dsu/strip-annotations ascr)
        complete? (completeness-test ds)]
    (log! :info (cl-format nil "{:log-comment \"This is the ASCR for ~A  (complete? =  ~A):~%~S\"}"
                           tag complete? (with-out-str (pprint ds))))
    complete?))

;;; ============================== Initialization ==============================

(defn init-job-shop
  []
  (dsu/validate-DS-instructions job-shop job-shop-DS-schema)
  (let [ds-with-schema (assoc job-shop :malli-schema-str (str job-shop-DS-schema))]
    (when-not (sdb/same-DS-instructions? ds-with-schema)
      (log! :info "Updating job-shop DS in system DB.")
      (sdb/put-DS-instructions! ds-with-schema))))

(defstate ds-mount
  :start (init-job-shop))
