(ns sched-tbd.tools.iviewr.domain.data.warm-up
  "Malli-based Discovery Schema for identifying areas of inquiry (kinds of data) the interviewees use.
   This is a simple warm-up DS that extracts area names from the expert's response."
  (:require
   [mount.core :as mount :refer [defstate]]
   [sched-tbd.tools.orch.ds-util :as dsu :refer [annotated-schema]]
   [sched-tbd.system-db :as sdb]
   [sched-tbd.util :as util :refer [log!]]))

;;; ============================== Malli Schemas ==============================
(def warm-up-DS-schema
  "Malli schema for areas of inquiry Discovery Schema."
  [:map {:closed true}
   [:areas (annotated-schema [:vector :string])]])

;;; ============================== DS Definition ==============================
(dsu/write-ds-lookup! :data/warm-up)

(def warm-up
  "Areas of inquiry become 'focus-areas' in orm modeling."
  {:id :data/warm-up
   :budget-decrement 0.05
   :keywords ["spreadsheet" "customer orders" "customer demand" "schedules"]
   :interview-objective
   (str "You are discovering what kinds of data the interviewees use in their work.\n"
        "This is a warm-up question to enumerate high-level areas of inquiry.\n"
        "\n"
        "FTQ: Ask this question verbatim:\n"
        "\n"
        "  'To get started, could you list the kinds of data that you use to schedule production?\n"
        "   For example, do you have spreadsheets containing customer orders, raw material delivery,\n"
        "   process plans, materials on hand, task durations, worker skills, etc.?'\n"
        "\n"
        "ITR: Extract area names directly from their response. Use their terminology, not predefined categories.\n"
        "For example, if they mention 'tank availability', use 'tank-availability' not 'equipment'.\n"
        "Create area names that are descriptive and match what they actually said.\n"
        "\n"
        "ITR: If they provide a bulleted list with labels, use those labels.\n"
        "ITR: If they provide narrative text, extract the key data categories they mention.\n")
   :DS {:areas
        {:comment
         (str "ITR: This property contains the names of areas of inquiry extracted from the interviewee's response.\n"
              "These should be descriptive names based on what the interviewee actually said.\n"
              "\n"
              "For example, if the interviewee says:\n"
              "  'We track customer orders, raw materials on hand, equipment schedules, and worker certifications'\n"
              "Then a good value would be:\n"
              "  [\"customer-orders\" \"raw-materials-on-hand\" \"equipment-schedules\" \"worker-certifications\"]\n"
              "\n"
              "DO NOT use generic categories like 'data' or 'information'.\n"
              "DO use hyphenated lowercase names (e.g., 'tank-availability' not 'Tank Availability').\n"
              "DO preserve the interviewee's terminology (e.g., if they say 'reorder points', use 'reorder-points').\n")
         :val ["customer-orders" "materials-on-hand" "equipment-schedules"]}}})

;;; Validate at load time
(dsu/validate-DS-instructions warm-up warm-up-DS-schema)

;;; ============================== DS Util Methods ==============================
(defn completeness-test
  "Check if the ASCR contains the areas property with at least one area."
  [ascr]
  (and (contains? ascr :areas)
       (seq (:areas ascr))))

(defmethod dsu/ds-combine :data/warm-up
  [_tag scr ascr]
  (if (empty? ascr)
    scr
    (update ascr :areas
            (fn [existing-areas]
              (vec (distinct (concat existing-areas (:areas scr))))))))

(defmethod dsu/ds-complete? :data/warm-up
  [_tag ascr]
  (let [stripped-ascr (dsu/strip-annotations ascr)]
    (completeness-test stripped-ascr)))

;;; ============================== Initialization ==============================

(defn init-warm-up
  []
  (dsu/validate-DS-instructions warm-up warm-up-DS-schema)
  (let [ds-with-schema (assoc warm-up :malli-schema-str (str warm-up-DS-schema))]
    (when-not (sdb/same-DS-instructions? ds-with-schema)
      (log! :info "Updating data/warm-up DS in system DB.")
      (sdb/put-DS-instructions! ds-with-schema))))

(defstate ds-mount
  :start (init-warm-up))
