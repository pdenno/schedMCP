(ns sched-tbd.tools.iviewr.domain.operations.warm-up
  "Discovery Schema that opens the :operations conversation: how the accepted solution will live in
   the shop day to day. Run only after the pilot rehearsal has passed (the (ready-for-pilot n) claim).
   Its :input-workbooks are the question topics of the parametric :operations/inputs DS."
  (:require
   [clojure.string :as str]
   [mount.core :as mount :refer [defstate]]
   [sched-tbd.tools.orch.ds-util :as dsu :refer [annotated-schema]]
   [sched-tbd.system-db :as sdb]
   [sched-tbd.util :as util :refer [log!]]))

;;; ============================== Malli Schemas ==============================
(def warm-up-DS-schema
  "Malli schema for operations/warm-up Discovery Schema."
  [:map {:closed true}
   [:operator (annotated-schema :string)]
   [:computer (annotated-schema :string)]
   [:input-workbooks (annotated-schema [:vector :string])]
   [:run-trigger (annotated-schema :string)]
   [:one-more-thing {:optional true} (annotated-schema :string)]])

;;; ============================== DS Definition ==============================
(dsu/write-ds-lookup! :operations/warm-up)

(def warm-up
  {:id :operations/warm-up
   :budget-decrement 0.15
   :keywords ["spreadsheet" "workbook" "export" "every morning" "who runs it" "computer"]
   :interview-objective
   (str "This is the DS the Orchestrator should choose to begin the :operations conversation, which happens only after the\n"
        "pilot rehearsal has passed: the expert has accepted a solution for pilot and we are now going to put a scheduler\n"
        "built from it on their computer, to be run from spreadsheets they keep current, with no AI in the loop.\n"
        "The objective is to learn who will run it, on what computer, from what spreadsheets, and what prompts a run.\n"
        "\n"
        "Assume the interviewee is the person who will run the scheduler unless they say otherwise.\n"
        "\n"
        "Formulate the Question (FTQ): Start with a version of this, customized to what they agreed to pilot:\n"
        " 'We'd like to put the scheduler we agreed to pilot on a computer at your shop, where it would run from a few\n"
        "  spreadsheets you keep up to date (for example customer orders with promise dates, work in progress, and the\n"
        "  resources available). Who would run it, on what kind of computer, and which spreadsheets would it read?'\n"
        "\n"
        "Interpret the response (ITR): name the workbooks as short kebab-case names (orders, wip, resources); each becomes\n"
        "a question topic for the :operations/inputs DS, where its columns are discussed one workbook at a time.\n"
        "Do not ask about columns here. If they describe the trigger ('every morning before the shift'), record it;\n"
        "otherwise ask one follow-up about when they would run it.\n")
   :DS {:operator
        {:comment (str "ITR: Who runs the scheduler, by role (e.g. 'the production manager', 'the shop scheduler'). "
                       "Assume the interviewee unless they say otherwise.")
         :val "the production manager (the interviewee)"}

        :computer
        {:comment "ITR: The computer it runs on: operating system and anything notable (shared PC on the floor, laptop, no admin rights)."
         :val "a Windows 11 laptop in the production office"}

        :input-workbooks
        {:comment (str "ITR: Short kebab-case names for each spreadsheet (workbook) the scheduler reads, in the expert's terms: "
                       "'orders' for customer orders with promise dates, 'wip' for work in progress and readiness, 'resources' for "
                       "who and what is available. FTQ: Do not ask about columns here; the :operations/inputs DS does that per workbook.")
         :val ["orders" "wip" "resources"]}

        :run-trigger
        {:comment "ITR: What prompts a run, in their words: a time of day, a shift start, an event (new rush order), or on demand."
         :val "every morning at 6:30 before the first shift, and again when a rush order arrives"}

        :one-more-thing
        {:comment (str "FTQ: There is no additional question to formulate. ITR: One or two sentences on anything in their answer "
                       "that bears on deployment: a shared drive, an ERP export they could use, reluctance about a particular step.")
         :val "Their orders list is already an export from their ERP, so the orders workbook could be that export unchanged."}}})

;;; Validate at load time
(dsu/validate-DS-instructions warm-up warm-up-DS-schema)

;;; ============================== DS Util Methods ==============================
(defn completeness-test
  [ascr]
  (let [stripped (dsu/strip-annotations ascr)]
    (and (not (str/blank? (:operator stripped)))
         (not (str/blank? (:computer stripped)))
         (seq (:input-workbooks stripped))
         (not (str/blank? (:run-trigger stripped))))))

(defmethod dsu/ds-combine :operations/warm-up
  [_tag scr ascr]
  (merge ascr scr))

(defmethod dsu/ds-complete? :operations/warm-up
  [_tag ascr]
  (completeness-test ascr))

;;; ============================== Initialization ==============================
(defn init-warm-up
  []
  (dsu/validate-DS-instructions warm-up warm-up-DS-schema)
  (let [ds-with-schema (assoc warm-up :malli-schema-str (str warm-up-DS-schema))]
    (when-not (sdb/same-DS-instructions? ds-with-schema)
      (log! :info "Updating operations/warm-up DS in system DB.")
      (sdb/put-DS-instructions! ds-with-schema))))

(defstate ds-mount
  :start (init-warm-up))
