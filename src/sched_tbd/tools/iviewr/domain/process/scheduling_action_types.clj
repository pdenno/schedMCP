(ns sched-tbd.tools.iviewr.domain.process.scheduling-action-types
  "Discovery Schema for eliciting the form and intent of scheduling decisions.
   This DS adapts based on the scheduling problem type (flow-shop, timetabling, routing, etc.)
   and captures what entities are being scheduled and what decisions are being made.

   This needs lots of work:
    1) Possibly better to have the expert say the sentences and have the `ITR agent` formalize them.
       Case study for this is an engraver that had different sentences for each department; department should have been parameterized.
    2) The action is 'start' not 'schedule' almost always, right?

   Maybe there is a role for the (envisaged) SAST agent to fix this kind of thing. Just taking the user's text and
   Maybe there is a new kind of DS (or agent) in the making here: one which is executed PERIODICALLY to resolve changes in SASTs."
  (:require
   [malli.core :as m]
   [mount.core :as mount :refer [defstate]]
   [sched-tbd.tools.orch.ds-util :as dsu :refer [annotated-schema]]
   [sched-tbd.project-db :as pdb]
   [sched-tbd.system-db :as sdb]
   [sched-tbd.util :as util :refer [log!]]))

;;; ============================== Malli Schemas ==============================
(def sentence-type-schema
  [:map {:closed true}
   [:sentence-template (annotated-schema :string)]
   [:schedulable-entities (annotated-schema [:vector :string])]
   [:processing-stage (annotated-schema [:enum :pre-processing :processing :post-processing])]
   [:remarks {:optional true} (annotated-schema :string)]])

(def scheduling-action-types-DS-schema
  [:map {:closed true}
   [:sentence-types (annotated-schema [:vector (annotated-schema sentence-type-schema)])] ; I don't use this often, annotating the vector value. Works.
   [:one-more-thing {:optional true} (annotated-schema :string)]])

;;; ============================== DS Definition ==============================
(dsu/write-ds-lookup! :process/scheduling-action-types)

(def scheduling-atypes
  {:id :process/scheduling-action-types
   :budget-decrement 0.05
   :keywords ["production paradigm" "rescheduling interval" "start new job" "introduce new work" "scheduling action" "decision variables" "scheduling imperative sentences"]
   ;; This needs work. I think I'm going to have sentences and constraints that went into the decision.
   ;; This is pretty likely going to be something where FTQ has to work a few cycles before it gets an answer.
   :interview-objective
   (str
    "Use this DS after 'process/scheduling-problem-type' to capture the **scheduling action sentence types** (SAST), imperative sentence templates that the scheduling system is capable of issuing.\n"
    "Think of processing this DS as **fact-finding for a Concept of Operations (CONOPS) exercise** that we'd present to the stakeholders.\n"
    "In the CONOPS, the SAST serve as templates that we use to demonstrate to the interviewees how the scheduling system will operate.\n"
    "Each imperative sentence instance is an atomic action of the scheduling system--enter a new job onto a flow line, pour the foundation after preparing the site, etc.\n"
    "\n"
    "The objective is to explicitly capture:\n"
    "  1) Atomic actions that will be the commands issued by the scheduling system, and\n"
    "  2) The entities or activities that are the subject of the action (product, maintenance, transportation, etc.).\n"
    "\n"
    "EXAMPLES BY PRODUCTION PARADIGM:\n"
    "\n"
    "FLOW-SHOP (two sentence type objects):\n"
    "  [{'sentence-template': 'Start batch $BATCH at time $TIME'\n",
    "    'schedulable-entities': ['$BATCH']},
        {'sentence-template': 'Assign $NUMBER $INSPECTORS to batch $BATCH'\n",
    "    'schedulable-entities': ['$INSPECTORS']}]\n"
    "\n"
    "TIMETABLING (one sentence-types object):\n"
    "  [{'sentence-template': 'Schedule lesson for student $STUDENT_NAME in time slot $SLOT with teacher $TEACHER_NAME in room $ROOM'\n"
    "    'schedulable-entities': ['$STUDENT_NAME', '$SLOT', '$TEACHER_NAME']}]\n"

    "\n"
    "ROUTING: (one sentence-types object)\n"
    "  [{'sentence-template': 'Vehicle $VEHICLE visits customer $CUSTOMER as stop $STOP on Tuesday'\n"
    "    'schedulable-entities': ['$VEHICLE']}]\n"

    "\n"
    "PROJECT SCHEDULING (something like the timetabling example, one sentence-types object):\n"
    "  [{'sentence-template': 'Task $TASK_NAME starts day $DAY with crew $CREW for 3 days'\n"
    "    'schedulable-entities': ['$TASK_NAME', '$CREW']}]\n"
    "\n"
    "Many production systems--even complex ones--may have just one overarching sentence type.\n"
    "However, if they are scheduling many kinds of things: production, maintenance, shipping that isn't part of production flow, then there will be more sentence types.\n"
    "\n"
    "FTQ: Encourage them with examples and discourage them from providing sentences that are about detailed downstream operation of the execution system rather than the quintessential scheduling task.\n"
    "Be willing to push back if it appears that they are not providing quite the right thing. For example, suppose that they offered:\n"
    "\"Schedule work order $WO operation $OPERATION on $RESOURCE starting $START_DATETIME for $DURATION.\" as an action sentence for a flow shop.\n"
    "This is too detailed; it is micro-managing! First, a flowshop typically starts all jobs on the same operation, the first operation / workcenter of the line.\n"
    "Second, the task duration is what it is. It runs until complete. We track the durations elsewhere.\n"
    "Third, it might be the case, depending on their production discipline, that a job starts on the line as soon as the previous job finishes at the first workcenter.\n"
    "These three 'micro-managing' issues take into account, you could counter that the action sentence they need is actually just:\n"
    "\"Start work order $NEXT-WO after $PREVIOUS-WO.\", that is, the scheduling system only needs to determine the order in which jobs (work orders) are started.\n"
    "In summary, if they offer a micro-managing sentence, counter with a simplified one, and explain why you think it should be sufficient.\n"
    "If they disagree on any point, modify your sentence until you and the interviewee have reached agreement\n"
    "If they don't seem to be achieving what we seek, explain what we are looking for in other terms until they 'get it'. (You don't lose budget for this.)\n"
    "Take your time discussing the goal and givin example. We give a big budget for this because it is important to our success. You don't need to settle for their first response.\n"
    "\n"
    "ITR: If the interviewees provided a compound sentence that expresses multiple atomic scheduling action, break it up into the multiple sentence-types objects if they appear to be things that execute independently.\n"
    "If they are actually sequential, pick the first to occur and ignore the other.\n"
    "For example: 'Start a batch and test prior batch'.\n"
    "Produce [{'sentence-template': 'Start batch $BATCH at time $TIME',\n"
    "          'schedulable-entities': ['$BATCH']},\n"
    "         {'sentence-template': 'Test batch $BATCH at time $TIME',\n"
    "          'schedulable-entities': ['$BATCH']}]\n"
    "Explain to the interviewee why you are doing this.\n")
   :DS {:sentence-types {:comment "The DS accommmodates many sentence types but aim for as few types as workable."
                         :val  [{:sentence-template {:comment "a string representing a sentence form that could easily be represented in predicate logic."
                                                     :val "Start batch $BATCH at time $TIME$"}
                                 :schedulable-entities {:comment
                                                        (str "ITR: This is the unit of work or activity that gets scheduled.\n"
                                                             "For manufacturing: 'production batch', 'job', 'order'\n"
                                                             "For services: 'appointment', 'class session', 'service call'\n"
                                                             "For projects: 'task', 'activity', 'work package'\n"
                                                             "\n"
                                                             "FTQ: Ask: 'What is the unit of work that you need to schedule?'\n"
                                                             "Or: 'When you create a schedule, what things are you placing in time?'")
                                                        :val ["$BATCH"]}
                                 :processing-stage {:comment (str "Specify one of three keywords to distinguish three types of actions:\n"
                                                                  "*  :pre-processing - things best done to data  before using it with MiniZinc.\n"
                                                                  "   for example, the action \"Split work order $WO into lots $LOT and schedule lot $LOT.\"\n"
                                                                  "*  :processing - a action made available or easily inferred from execution of the MiniZinc.\n"
                                                                  "   for example, the action \"Start subassembly $SUB for workorder $WO.\"\n"
                                                                  "*  :post-processing, an action that is inferred from the MiniZinc solution\n"
                                                                  "   for example, marking late jobs in reporting code.\n")
                                                    :val :processing}
                                 :remarks {:comment  "ITR: Any thoughts about you might have about this sentence template, its rationale, for example."
                                           :val "Since they are describing flowing batches through a production line, this is justifiable."}}]}
        :one-more-thing {:comment "ITR: An opportunity for you to describe anything that might be useful, that wasn't conveyed by the sentence-type object."
                         :val (str "Examples: \n"
                                   "- \"They are scheduling maintenance on multiple production lines.\"\n"
                                   "- \"They are scheduling workers (apparel sewers) on lines; this is more a line balancing problem than a scheduling problem.\"")}}})

;;; Validate at load time
(dsu/validate-DS-instructions scheduling-atypes scheduling-action-types-DS-schema)

;;; ============================== DS Util Methods ==============================
(defmethod dsu/ds-combine :process/scheduling-action-types
  [_tag scr ascr]
  (merge ascr scr)) ; ToDo: Needs work; should merge sentence-types

(defn completeness-test
  "Check if scheduling-actions ASCR has minimum required information."
  [ascr]
  (-> (and (contains? ascr :sentence-types)
           (-> ascr :sentence-types first map?)
           (every? #(m/validate sentence-type-schema %) (:sentence-types ascr)))
      boolean))

(defmethod dsu/ds-complete? :process/scheduling-action-types
  [_tag ascr]
  (let [stripped-ascr (dsu/strip-annotations ascr)]
    (completeness-test stripped-ascr)))

(defmethod dsu/ascr-post-process! :process/scheduling-action-types
  [_tag info]
  (let [{:keys [pid ascr-id]} info
        {ascr-map :ascr/dstruct} (pdb/get-ASCR pid ascr-id)
        sentence-types (-> ascr-map dsu/strip-annotations :sentence-types)]
    (when (seq sentence-types)
      (doseq [st sentence-types]
        (let [sentence (:sentence-template st)]
          (try
            (let [sast-id (pdb/add-SAST! pid {:sentence sentence
                                              :status :active
                                              :type :primary  ; DS elicits the core scheduling actions; recourse SASTs are harvested later
                                              :remarks (:remarks st)
                                              :processing-stage (or (:processing-stage st) :processing)
                                              :source :scheduling-action-types-DS})]
              (log! :info (str "Created SAST " sast-id ": " sentence)))
            (catch clojure.lang.ExceptionInfo e
              ;; Re-running the DS, or an interviewer that wrote the same sentence twice: the gate in
              ;; add-SAST! refuses it, and that is the right outcome, not an error of ours.
              (log! :warn (str "Did not create SAST for '" sentence "': " (.getMessage e))))))))))

;;; ============================== Initialization ==============================
(defn init-scheduling-action-types
  []
  (dsu/validate-DS-instructions scheduling-atypes scheduling-action-types-DS-schema)
  (let [ds-with-schema (assoc scheduling-atypes :malli-schema-str (str scheduling-action-types-DS-schema))]
    (when-not (sdb/same-DS-instructions? ds-with-schema)
      (log! :info "Updating scheduling-actions DS in system DB.")
      (sdb/put-DS-instructions! ds-with-schema))))

(defstate ds-mount
  :start (init-scheduling-action-types))
