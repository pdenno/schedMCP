(ns sched-tbd.tools.iviewr.domain.operations.outputs
  "Discovery Schema for what the deployed scheduler produces: the reports and charts, who reads each,
   and what each must contain."
  (:require
   [clojure.string :as str]
   [mount.core :as mount :refer [defstate]]
   [sched-tbd.tools.orch.ds-util :as dsu :refer [annotated-schema]]
   [sched-tbd.system-db :as sdb]
   [sched-tbd.util :as util :refer [log!]]))

;;; ============================== Malli Schemas ==============================
(def outputs-DS-schema
  "Malli schema for operations/outputs Discovery Schema."
  [:map {:closed true}
   [:reports
    (annotated-schema
     [:vector
      [:map
       [:report-id (annotated-schema :string)]
       [:audience (annotated-schema :string)]
       [:form (annotated-schema [:enum :table :gantt :load-chart :text])]
       [:content (annotated-schema :string)]]])]
   [:one-more-thing (annotated-schema :string)]])

;;; ============================== DS Definition ==============================
(dsu/write-ds-lookup! :operations/outputs)

(def outputs
  {:id :operations/outputs
   :budget-decrement 0.15
   :keywords ["report" "chart" "Gantt" "print" "whiteboard" "who reads"]
   :interview-objective
   (str "This DS finds what the deployed scheduler must put out and for whom. The pipeline can produce a text report\n"
        "(the post-processor's), a Gantt chart of the plan, and stacked bars of load against capacity, as a web page they\n"
        "open in a browser. Learn which of these they would use, who reads each, and what each must show.\n"
        "\n"
        "FTQ: Ask once, in plain terms, e.g.\n"
        " 'When the scheduler has run, what would you want to look at, and who else needs to see something? For example a\n"
        "  printed list for the floor, a chart of the next two weeks for the office, a note of which orders are at risk.'\n"
        "\n"
        "ITR: One entry per report with its form: table (rows), gantt (bars over time), load-chart (hours against capacity\n"
        "per day), or text (prose or a list). Record content in their words: 'each wireman's jobs for the day with hours'.\n")
   :DS {:reports
        {:comment "ITR: One entry per report. form is table, gantt, load-chart or text. audience: who reads it."
         :val [{:report-id "floor-list"
                :audience "the wiring lead and the test technicians"
                :form :table
                :content "today's jobs per bay and crew, start and finish hours, with the ones that must ship today marked"}
               {:report-id "two-week-gantt"
                :audience "the production manager"
                :form :gantt
                :content "every job's wiring, test and closeout bars over the horizon, late ones in red"}
               {:report-id "at-risk-note"
                :audience "the production manager and sales"
                :form :text
                :content "which orders will miss their promise date and the recourse suggested for each"}]}

        :one-more-thing
        {:comment "ITR: Anything about how the outputs are used: printed and posted, emailed, looked at on a shared screen."
         :val "The floor list is printed and posted at the start of each shift; nobody on the floor opens a browser."}}})

;;; Validate at load time
(dsu/validate-DS-instructions outputs outputs-DS-schema)

;;; ============================== DS Util Methods ==============================
(defn- merge-by-id
  [existing new-items id-key]
  (let [existing (or existing [])
        ids (set (map id-key existing))]
    (reduce (fn [items item]
              (if (ids (id-key item))
                (mapv #(if (= (id-key %) (id-key item)) item %) items)
                (conj items item)))
            existing new-items)))

(defmethod dsu/ds-combine :operations/outputs
  [_tag scr ascr]
  (let [ascr (dsu/strip-annotations ascr) scr (dsu/strip-annotations scr)]
    (if (empty? ascr)
      scr
      (cond-> (merge ascr (dissoc scr :reports))
        (:reports scr) (assoc :reports (merge-by-id (:reports ascr) (:reports scr) :report-id))))))

(defn completeness-test
  [ascr]
  (let [{:keys [reports one-more-thing]} (dsu/strip-annotations ascr)]
    (and (seq reports)
         (not (str/blank? one-more-thing)))))

(defmethod dsu/ds-complete? :operations/outputs
  [_tag ascr]
  (completeness-test ascr))

;;; ============================== Initialization ==============================
(defn init-outputs
  []
  (dsu/validate-DS-instructions outputs outputs-DS-schema)
  (let [ds-with-schema (assoc outputs :malli-schema-str (str outputs-DS-schema))]
    (when-not (sdb/same-DS-instructions? ds-with-schema)
      (log! :info "Updating operations/outputs DS in system DB.")
      (sdb/put-DS-instructions! ds-with-schema))))

(defstate ds-mount
  :start (init-outputs))
