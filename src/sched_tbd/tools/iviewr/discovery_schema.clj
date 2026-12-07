(ns sched-tbd.tools.iviewr.discovery-schema
  "So far, this is required by interviewers, and it only brings in more requirements, the EADSs.
   All but data/orm are adapted from sched6 (without DS constraints and post-actions)."
  (:require
   [mount.core :refer [defstate]]
   [sched-tbd.system-db :as sdb]
   ;; These are all for mount
   [sched-tbd.tools.iviewr.domain.data.examples]
   [sched-tbd.tools.iviewr.domain.data.orm]
   [sched-tbd.tools.iviewr.domain.data.warm-up]
   [sched-tbd.tools.iviewr.domain.operations.cadence]
   [sched-tbd.tools.iviewr.domain.operations.gates]
   [sched-tbd.tools.iviewr.domain.operations.inputs]
   [sched-tbd.tools.iviewr.domain.operations.outputs]
   [sched-tbd.tools.iviewr.domain.operations.warm-up]
   [sched-tbd.tools.iviewr.domain.optimality.warm-up]
   [sched-tbd.tools.iviewr.domain.process.flow-shop]
   [sched-tbd.tools.iviewr.domain.process.job-shop]
   [sched-tbd.tools.iviewr.domain.process.job-shop-c]
   [sched-tbd.tools.iviewr.domain.process.job-shop-u]
   [sched-tbd.tools.iviewr.domain.process.scheduling-action-types]
   [sched-tbd.tools.iviewr.domain.process.scheduling-problem-type]
   [sched-tbd.tools.iviewr.domain.process.timetabling]
   [sched-tbd.tools.iviewr.domain.process.warm-up]
   [sched-tbd.tools.iviewr.domain.process.work-patterns]
   [sched-tbd.tools.iviewr.domain.resources.availability-and-maintenance]
   [sched-tbd.tools.iviewr.domain.resources.basic-inventory]
   [sched-tbd.tools.iviewr.domain.resources.capacity-and-capability]
   [sched-tbd.tools.iviewr.domain.resources.challenges]
   [sched-tbd.tools.iviewr.domain.resources.follow-up]
   [sched-tbd.tools.iviewr.domain.resources.organization]
   [sched-tbd.tools.iviewr.domain.resources.warm-up]))

(def obsolete-DS
  "DS of earlier versions, replaced by those adapted from sched6. A system DB made before then still has them."
  [:process/warm-up-with-challenges :process/job-shop--classifiable :process/job-shop--unique])

(defstate obsolete-DS-retracted
  :start (doall (keep sdb/retract-DS! obsolete-DS)))
