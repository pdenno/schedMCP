(ns sched-tbd.tools.iviewr.domain.operations.inputs
  "Parametric Discovery Schema: one workbook the deployed scheduler reads, named by a question topic
   from :operations/warm-up's :input-workbooks. What it records is the input contract the adapter
   (:solution/pre-processing-code) must honor: sheet, key column, columns with types."
  (:require
   [clojure.string :as str]
   [mount.core :as mount :refer [defstate]]
   [sched-tbd.tools.orch.ds-util :as dsu :refer [annotated-schema]]
   [sched-tbd.system-db :as sdb]
   [sched-tbd.util :as util :refer [log!]]))

;;; ============================== Malli Schemas ==============================
(def inputs-DS-schema
  "Malli schema for operations/inputs Discovery Schema."
  [:map {:closed true}
   [:workbook (annotated-schema :string)]
   [:source (annotated-schema :string)]
   [:refresh (annotated-schema :string)]
   [:sheet (annotated-schema :string)]
   [:key-column (annotated-schema :string)]
   [:columns
    (annotated-schema
     [:vector
      [:map
       [:column-id (annotated-schema :string)]
       [:type (annotated-schema [:enum :text :int :number :date :bool])]
       [:description (annotated-schema :string)]
       [:optional? {:optional true} (annotated-schema :boolean)]]])]
   [:shared-file {:optional true} (annotated-schema :string)]
   [:one-more-thing {:optional true} (annotated-schema :string)]])

;;; ============================== DS Definition ==============================
(dsu/write-ds-lookup! :operations/inputs)

(def inputs
  {:id :operations/inputs
   :budget-decrement 0.10
   :parametric? true
   :question-topics {:DS-topics/source-ds :operations/warm-up
                     :DS-topics/source-property :input-workbooks
                     :DS-topics/target-ds :operations/inputs}
   :keywords ["spreadsheet" "workbook" "column" "export" "sheet"]
   :interview-objective
   (str "You are interviewing about ONE spreadsheet (workbook) the deployed scheduler will read: the question topic names it\n"
        "(for example 'orders', 'wip', 'resources'). The goal is its input contract: where it comes from, how often it is\n"
        "refreshed, the sheet to read, the column that identifies a row, and every column with its type.\n"
        "\n"
        "FTQ: Begin by asking the expert to SHARE a sample of this workbook as they actually keep it, a dozen or so rows:\n"
        " 'Could you share a sample of your <topic> spreadsheet, the way you keep it today, with a dozen or so rows?\n"
        "  A table of the columns and typical values is what we need.'\n"
        "The expert can hand over a workbook file; when they do, their reply contains a table of its contents and the\n"
        "file name. Record that file name in shared-file.\n"
        "\n"
        "ITR: From the table, fill columns: one entry per column with column-id (the header as they wrote it), its type\n"
        "(text, int, number, date, bool) and a one-line description. Decide the key-column (the one that identifies a row:\n"
        "a job number, a resource name). Then ask, in ONE question, anything the table left unclear: where the workbook\n"
        "comes from (an ERP export, hand-kept), how often it is refreshed, and which columns are sometimes left blank\n"
        "(optional? true).\n"
        "\n"
        "FTQ: Focus only on this workbook. The orchestrator calls you again for each workbook.\n")
   :DS {:workbook
        {:comment "FTQ: This is the question topic, the workbook's short name. Do not ask about it."
         :val "orders"}

        :source
        {:comment "ITR: Where the workbook comes from: an export from a named system, or kept by hand by whom."
         :val "exported from the ERP each morning by the office"}

        :refresh
        {:comment "ITR: How often, or on what event, it is brought up to date."
         :val "every morning before the run; again when a rush order arrives"}

        :sheet
        {:comment "ITR: The sheet (tab) the scheduler reads; the first sheet if they do not say."
         :val "Orders"}

        :key-column
        {:comment "ITR: The column whose value identifies a row (a job number, a resource name). It must be among columns."
         :val "job"}

        :columns
        {:comment (str "ITR: One entry per column, in the order they appear. type is one of text, int, number, date, bool. "
                       "optional? true when the column may be blank. Keep the column-id exactly as the header reads.")
         :val [{:column-id "job" :type :text :description "the job (sales order) number"}
               {:column-id "customer" :type :text :description "who it ships to"}
               {:column-id "qty" :type :int :description "units ordered"}
               {:column-id "promised_ship_date" :type :date :description "the date promised to the customer"}
               {:column-id "expedite" :type :bool :description "yes when the customer is paying for expedite" :optional? true}]}

        :shared-file
        {:comment "ITR: The file name the expert shared (their reply names it), if they shared one."
         :val "orders.xlsx"}

        :one-more-thing
        {:comment "ITR: Anything that will matter when reading this workbook mechanically: merged header rows, a totals row, dates typed as text."
         :val "They keep a totals row at the bottom; it has no job number, so it must be skipped."}}})

;;; Validate at load time
(dsu/validate-DS-instructions inputs inputs-DS-schema)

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

(defn combine
  [ascr scr]
  (if (empty? ascr)
    scr
    (cond-> (merge ascr (dissoc scr :columns))
      (:columns scr) (assoc :columns (merge-by-id (:columns ascr) (:columns scr) :column-id)))))

(defmethod dsu/ds-combine :operations/inputs
  [_tag scr ascr]
  (combine (dsu/strip-annotations ascr) (dsu/strip-annotations scr)))

(defn completeness-test
  [ascr]
  (let [{:keys [workbook source refresh sheet key-column columns]} (dsu/strip-annotations ascr)]
    (and (not (str/blank? workbook))
         (not (str/blank? source))
         (not (str/blank? refresh))
         (not (str/blank? sheet))
         (not (str/blank? key-column))
         (seq columns)
         (boolean (some #(= key-column (:column-id %)) columns)))))

(defmethod dsu/ds-complete? :operations/inputs
  [_tag ascr]
  (completeness-test ascr))

;;; ============================== Initialization ==============================
(defn init-inputs
  []
  (dsu/validate-DS-instructions inputs inputs-DS-schema)
  (let [ds-with-schema (assoc inputs :malli-schema-str (str inputs-DS-schema))]
    (when-not (sdb/same-DS-instructions? ds-with-schema)
      (log! :info "Updating operations/inputs DS in system DB.")
      (sdb/put-DS-instructions! ds-with-schema))))

(defstate ds-mount
  :start (init-inputs))
