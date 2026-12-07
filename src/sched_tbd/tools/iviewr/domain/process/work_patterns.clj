(ns sched-tbd.tools.iviewr.domain.process.work-patterns
  "Discovery Schema for the plant-wide work pattern: shifts, working days, overtime policy, shutdowns and
   holidays. It is the fact every capacity-aware solution's time base (:DPO/time-base) must agree with;
   Terms are defined in docs/glossary.md, 'Work patterns'."
  (:require
   [mount.core :as mount :refer [defstate]]
   [sched-tbd.tools.orch.ds-util :as dsu :refer [annotated-schema]]
   [sched-tbd.system-db :as sdb]
   [sched-tbd.util :as util :refer [log!]]))

;;; ============================== Malli Schemas ==============================
(dsu/write-ds-lookup! :process/work-patterns)

(def SimpleWorkWeek
  "Malli schema for one shift: the days it runs and its start and end times."
  [:map {:closed true}
   [:id (annotated-schema :string)]
   [:work-days (annotated-schema [:vector [:enum :sun :mon :tue :wed :thu :fri :sat]])]
   [:work-hours-start (annotated-schema :string)]
   [:work-hours-end (annotated-schema :string)]
   [:productive-hours {:optional true} (annotated-schema 'number?)]])

(def StartEnd
  "Malli schema for a period described by its first and last day."
  [:map {:closed true}
   [:start (annotated-schema :string)]
   [:end (annotated-schema :string)]])

(def work-patterns-DS-schema
  "Malli schema for work-patterns Discovery Schema."
  [:map {:closed true}
   [:weekly-work-hours {:optional true} (annotated-schema [:vector SimpleWorkWeek])]
   [:overtime {:optional true} (annotated-schema [:map {:closed true}
                                                  [:allowed? (annotated-schema :boolean)]
                                                  [:policy (annotated-schema :string)]])]
   [:end-of-shift-rule {:optional true} (annotated-schema :string)]
   [:shutdowns {:optional true} (annotated-schema [:vector StartEnd])]
   [:no-vacation {:optional true} (annotated-schema [:vector StartEnd])]
   [:holidays {:optional true} (annotated-schema [:vector :string])]
   [:one-more-thing {:optional true} (annotated-schema :string)]])

(def work-patterns
  {:id :process/work-patterns
   :budget-decrement 0.10
   :keywords ["shifts", "work patterns", "overtime", "weekend", "second shift", "shutdowns", "plant closure", "no vacation periods", "holidays"]
   :interview-objective
   (str
    "This DS captures the plant-wide work pattern: the shifts and the days they run, the overtime policy, how work is\n"
    "left at the end of a shift, and the calendar exceptions (shutdowns, periods when vacation is not allowed, holidays).\n"
    "Every capacity-aware solution counts time in some unit (working hours of an 8-hour shift, shifts, days); this\n"
    "ASCR is what that choice is checked against, so it is pursued before the first such solution is developed.\n"
    "Per-resource exceptions (a machine down for maintenance, a crew on a different shift) belong to the resources\n"
    "conversation, not here.\n"
    "The minimal usage captures the shifts (days and hours) and the overtime policy; that is sufficient to complete the ASCR.\n"
    "FTQ: Ask it in one question, e.g. 'What days and hours do you run production, and do you plan on overtime, or only\n"
    "use it as a last resort?' Ask about shutdowns and holidays only if their answer, or the season, suggests they matter.\n"
    "ITR: Record shift times as 24-hour 'HH:MM'. When unpaid lunch or breaks make the productive hours fewer than the\n"
    "span (07:00-15:30 but 8 hours of work), record productive-hours; a plan counts those. Record periods as ISO dates\n"
    "('2026-07-06') when they give dates, else in their words.")
   :DS {:weekly-work-hours {:comment "Use this vector form regardless of how many shifts they run."
                            :val [{:id "shift-1"
                                   :work-days [:mon :tue :wed :thu :fri]
                                   :work-hours-start "7:30"
                                   :work-hours-end "16:00"
                                   :productive-hours {:comment "ITR: Only when breaks make it less than end minus start." :val 8}}
                                  {:id "shift-2"
                                   :work-days [:mon :tue :wed :thu :fri]
                                   :work-hours-start "15:45"
                                   :work-hours-end "23:45"}]}
        :overtime {:comment (str "ITR: allowed? is whether the base plan may count on overtime at all. policy says when and how much, in their words: "
                                 "'never; it is a recourse the manager authorizes', or 'up to 2 hours a day for a few days, and a Saturday if a hot job needs it'.")
                   :val {:allowed? false
                         :policy "Never in the base plan; the production manager authorizes it job by job when a promise date is at risk."}}
        :end-of-shift-rule {:comment "ITR: What happens to work in progress at the end of a shift or week: it waits for the same crew, the next shift continues it, or it must finish within the shift."
                            :val "Wiring in progress waits for the same crew the next working day; a test started must finish within the shift."}
        :shutdowns {:comment "Use this to list start and stop of periods of shutdown. ITR: Your choice of format of the string value."
                    :val [{:start "first Monday in July."
                           :end "second Monday in July."}]}
        :no-vacation {:comment "Use this to list start and stop of periods during which vacation is not permitted (peak season, year-end). ITR: Your choice of format of the string value."
                      :val [{:start "first Monday in March."
                             :end "second Monday in March."}]}
        :holidays {:comment "Enumerate holidays either by date or occassion."
                   :val ["New Years Day", "July 4", "Labor Day"]}
        :one-more-thing
        {:comment
         (str "FTQ: If something they said suggests that the other parts of this DS are going to miss important details, ask more questions and describe what is learned here.\n"
              "ITR: This is an opportunity to make one more observation about their work pattern.\n"
              "Your response should be concise, a few sentences at most.")
         :val "They are probably talking about scheduling production on multiple lines."}}})

;;; Validate at load time
(dsu/validate-DS-instructions work-patterns work-patterns-DS-schema)

;;; ============================== DS Util Methods ==============================
(defn completeness-test
  "The ASCR is complete once it has at least one shift with its days and hours, and the overtime policy."
  [ascr]
  (boolean (and (some #(and (vector? (:work-days %)) (:work-hours-start %) (:work-hours-end %))
                      (:weekly-work-hours ascr))
                (boolean? (get-in ascr [:overtime :allowed?])))))

(defmethod dsu/ds-combine :process/work-patterns
  [_tag scr ascr]
  (merge ascr scr))

(defmethod dsu/ds-complete? :process/work-patterns
  [_tag ascr]
  (let [stripped-ascr (dsu/strip-annotations ascr)]
    (completeness-test stripped-ascr)))

(defmethod dsu/ascr-post-process! :process/work-patterns
  [_tag info]
  (log! :info ":process/work-patterns currently requires no significant post-processing."))

;;; ============================== Initialization ==============================
(defn init-work-patterns
  []
  (dsu/validate-DS-instructions work-patterns work-patterns-DS-schema)
  (let [ds-with-schema (assoc work-patterns :malli-schema-str (str work-patterns-DS-schema))]
    (when-not (sdb/same-DS-instructions? ds-with-schema)
      (log! :info "Updating work-patterns DS in system DB.")
      (sdb/put-DS-instructions! ds-with-schema))))

(defstate ds-mount
  :start (init-work-patterns))
