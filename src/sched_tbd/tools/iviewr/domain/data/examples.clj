(ns sched-tbd.tools.iviewr.domain.data.examples
  "Malli-based Discovery Schema for creating example data tables to verify fact types with users.
   This DS creates tables with column headings and sample rows. It is a parametric?=true DS."
  (:require
   [clojure.set :as set]
   [mount.core :as mount :refer [defstate]]
   [sched-tbd.tools.orch.ds-util :as dsu :refer [annotated-schema]]
   [sched-tbd.system-db :as sdb]
   [sched-tbd.util :as util :refer [log!]]))

(def examples-DS-schema
  "Malli schema for examples Discovery Schema."
  [:map {:closed true}
   [:focus-fact-types (annotated-schema [:vector :string])]
   [:examples-map
    (annotated-schema
     [:map-of :string ; keys are strings
      [:map ; vals are maps like these.
       [:column-headings (annotated-schema [:vector :string])]
       [:rows (annotated-schema [:vector [:vector :string]])]]])]])

;;; ============================== DS Definition ==============================
(dsu/write-ds-lookup! :data/examples)

(def examples
  {:id :data/examples
   :budget-decrement 0.10
   :parametric? true
   :question-topics {:DS-topics/source-ds :data/warm-up,
                     :DS-topics/source-property :areas
                     :DS-topics/target-ds :data/examples}
   :interview-objective
   (str "You are creating example data tables to verify fact types with the interviewee.\n"
        "The focus-fact-types property lists which fact-types need example tables.\n"
        "\n"
        "For each fact-type, create a table showing realistic example data.\n"
        "Present the table in HTML format and ask the interviewee to verify and edit if needed.\n"
        "\n"
        "IMPORTANT: You can include HTML tables in questions using this format:\n"
        "\n"
        "#+begin_src HTML\n"
        "<table>\n"
        "  <tr><th>Column 1</th><th>Column 2</th></tr>\n"
        "  <tr><td>Value 1</td><td>Value 2</td></tr>\n"
        "</table>\n"
        "#+end_src\n"
        "\n"
        "The UI can render these tables and allow the interviewee to edit cells and add/remove rows.\n"
        "\n"
        "FTQ: GUIDELINES FOR CREATING TABLES:\n"
        "\n"
        "1) Column headings should match the reference-modes or object names from the fact-type\n"
        "2) Create 5-10 realistic example rows\n"
        "3) Use data that reflects their actual domain (not generic examples)\n"
        "4) Show variety in the data (different values, not all the same)\n"
        "5) Respect the constraints (mandatory, uniqueness) from the fact-type definition\n"
        "\n"
        "ITR: Example question:\n"
        "  'Does the following table capture the employee skill certification information we discussed?\n"
        "   Feel free to edit any cells or add/remove rows.'\n"
        "\n"
        "   #+begin_src HTML\n"
        "   <table>\n"
        "     <tr><th>Employee No.</th><th>Skill</th><th>Certification Date</th></tr>\n"
        "     <tr><td>EN-123</td><td>Milling Centers</td><td>2024-10-05</td></tr>\n"
        "     <tr><td>EN-098</td><td>Milling Centers</td><td>2022-11-13</td></tr>\n"
        "   </table>\n"
        "   #+end_src\n"
        "\n"
        "FTQ: Extract the verified table data (with any edits they made) into the examples-map.\n"
        "The key should be the fact-type-id, the value should be {column-headings: [...], rows: [[...]]}.\n")
   :DS {:focus-fact-types
        {:comment
         (str "This property lists the fact-type-ids that need example tables.\n"
              "The orchestrator will set this based on which fact-types don't yet have examples.")
         :val ["ORDER-has-PROMISE-DATE" "ORDER-has-PRODUCT-QUANTITY"]}

        :examples-map
        {:comment
         (str "Map from fact-type-id to example table.\n"
              "Each table has column-headings (array of strings) and rows (array of arrays of strings).")
         :val {"ORDER-has-PROMISE-DATE"
               {:column-headings ["order-number" "promise-date"]
                :rows [["CO-865204" "2025-11-06"]
                       ["CO-863393" "2025-11-13"]
                       ["CO-865534" "2025-03-28"]
                       ["CO-912847" "2025-11-20"]
                       ["CO-834521" "2025-12-01"]]}

               "ORDER-has-PRODUCT-QUANTITY"
               {:column-headings ["order-number" "product-code" "quantity"]
                :rows [["CO-865204" "PN-38553" "1 unit"]
                       ["CO-863393" "PN-37454" "7 units"]
                       ["CO-865534" "PN-73853" "2 family packs"]
                       ["CO-912847" "PN-38553" "3 units"]
                       ["CO-834521" "PN-91234" "5 units"]]}}}}})

;;; Validate at load time
(dsu/validate-DS-instructions examples examples-DS-schema)

;;; ============================== DS Util Methods ==============================
(defmethod dsu/ds-combine :data/examples
  [_tag scr ascr]
  (log! :info "Examples scr-combine called")
  (log! :info (str "  SCR keys: " (keys scr)))
  (log! :info (str "  ASCR keys before: " (keys ascr)))
  (let [ascr-id (:id ascr)
        result (if (empty? (dissoc ascr :id))
                 (if ascr-id
                   (assoc scr :id ascr-id)
                   scr)
                 (update ascr :examples-map merge (:examples-map scr)))]
    (log! :info (str "  ASCR keys after: " (keys result)))
    (log! :info (str "  Examples count: " (count (:examples-map result))))
    result))

(defn completeness-test
  "Examples are complete when all focus-fact-types have entries in examples-map."
  [ascr]
  (let [focus-types (set (:focus-fact-types ascr))
        examples-keys (set (keys (:examples-map ascr)))]
    (set/subset? focus-types examples-keys)))

(defmethod dsu/ds-complete? :data/examples
  [_tag ascr]
  (let [stripped-ascr (dsu/strip-annotations ascr)]
    (completeness-test stripped-ascr)))

;;; ============================== Initialization ==============================
(defn init-examples
  []
  (dsu/validate-DS-instructions examples examples-DS-schema)
  (let [ds-with-schema (assoc examples :malli-schema-str (str examples-DS-schema))]
    (when-not (sdb/same-DS-instructions? ds-with-schema)
      (log! :info "Updating examples DS in system DB.")
      (sdb/put-DS-instructions! ds-with-schema))))

(defstate ds-mount
  :start (init-examples))
