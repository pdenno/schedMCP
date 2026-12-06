(ns sched-tbd.tools.iviewr.discovery-schema
  "So far, this is required by interviewers, and it only brings in more requirements, the EADSs."
  (:require
   ;; These are all for mount
   [sched-tbd.tools.iviewr.domain.data.orm]
   [sched-tbd.tools.iviewr.domain.process.flow_shop]
   [sched-tbd.tools.iviewr.domain.process.job_shop_c]
   [sched-tbd.tools.iviewr.domain.process.job_shop]
   [sched-tbd.tools.iviewr.domain.process.job_shop_u]
   [sched-tbd.tools.iviewr.domain.process.scheduling-problem-type]
   [sched-tbd.tools.iviewr.domain.process.timetabling]
   [sched-tbd.tools.iviewr.domain.process.warm-up-with-challenges]))
