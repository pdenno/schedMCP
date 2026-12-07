(ns sched-tbd.tools.iviewr.domain.resources.availability-and-maintenance
  "Discovery Schema for understanding when resources are available and maintenance patterns.
   Instance-based: adds availability pattern data to existing resource-type instances."
  (:require
   [mount.core :as mount :refer [defstate]]
   [sched-tbd.tools.orch.ds-util :as dsu :refer [annotated-schema]]
   [sched-tbd.system-db :as sdb]
   [sched-tbd.util :as util :refer [log!]]))

;;; ============================== Malli Schemas ==============================

(def type-enum
  [:enum
   :constant
   :task-planned-maintenance
   :calendar-planned-maintenance
   :calendar-planned-availability
   :shift-based-availability
   :seasonal
   :on-demand
   :other])

(def mtbf-schema
  [:map
   [:amount [:or :int :double]]
   [:units :keyword]])

(def pattern-map-schema
  [:map
   [:type {:optional true} type-enum]
   [:details {:optional true} [:or :string :map]]
   [:mtbf {:optional true} mtbf-schema]])

(def av-and-main-DS-schema
  [:map {:closed true}
   [:resource-type (annotated-schema :string)]
   [:availability-pattern (annotated-schema pattern-map-schema)]])

;;; ============================== DS Definition ==============================
(dsu/write-ds-lookup! :resources/availability-and-maintenance)

(def av-and-main
  {:id :resources/availability-and-maintenance
   :budget-decrement 0.15
   :parametric? true
   :question-topics {:DS-topics/source-ds :resources/warm-up,
                     :DS-topics/source-property :resource-types
                     :DS-topics/target-ds :resources/availability-and-maintenance}
   :interview-objective
   (str "Determine when resources are available and their maintenance patterns.\n"
        "\n"
        "IMPORTANT: This is an INSTANCE-BASED DS that ADDS DATA to existing resource instances.\n"
        "The :id field identifies which resource-type instance you're enriching.\n"
        "\n"
        "FTQ: Ask questions like:\n"
        "  'When is [resource] available for production?'\n"
        "  'What maintenance does [resource] require?'\n"
        "  'Are there planned downtimes?'\n"
        "  'For people: What are the shift patterns?'\n"
        "\n"
        "ITR: Choose the appropriate availability pattern type:\n"
        "\n"
        ":constant\n"
        "  Available continuously until failure\n"
        "  Example: Utilities (compressed air, electricity)\n"
        "  Details: Usually none needed\n"
        "\n"
        ":task-planned-maintenance\n"
        "  Maintenance required after completing work\n"
        "  Example: 'Fermentation tank cleaning after each batch'\n"
        "  Details: {:maintenance-duration {:amount 4 :units :hours}\n"
        "           :trigger 'After each fermentation batch'}\n"
        "\n"
        ":calendar-planned-maintenance\n"
        "  Scheduled downtime dates\n"
        "  Example: 'Annual equipment overhaul in July'\n"
        "  Details: {:windows ['2025-07-01 to 2025-07-05']}\n"
        "\n"
        ":calendar-planned-availability\n"
        "  Scheduled availability (human labor, shared resources)\n"
        "  Example: 'Operators work Mon-Fri 8am-5pm'\n"
        "  Details: {:schedule 'Monday-Friday 8:00 AM - 5:00 PM'}\n"
        "\n"
        ":shift-based-availability\n"
        "  Repeating shift patterns\n"
        "  Example: '2-shift operation, day and night'\n"
        "  Details: {:shifts [{:name 'Day' :hours '6am-2pm' :days 'Mon-Fri'}\n"
        "                     {:name 'Night' :hours '2pm-10pm' :days 'Mon-Fri'}]}\n"
        "\n"
        ":seasonal\n"
        "  Weather or seasonal dependent\n"
        "  Example: 'Outdoor equipment, summer only'\n"
        "  Details: {:season 'May through September'}\n"
        "\n"
        ":on-demand\n"
        "  Shared/borrowed from other departments\n"
        "  Example: 'Forklift shared with warehouse'\n"
        "  Details: {:sharing 'Must be requested 1 day in advance'}\n"
        "\n"
        ":other\n"
        "  Doesn't fit above patterns\n"
        "  Details: Free-text description\n"
        "\n"
        "Optional :mtbf (mean time between failures) for reliability modeling:\n"
        "  {:amount 2000 :units :hours}\n"
        "\n"
        "Complete when resource has :availability-pattern with :type.\n")
   :DS {:resource-type {:comment "The resource type we're describing" :val "Fermentation Tanks"}
        :availability-pattern
        {:comment
         (str "When this resource is available and maintenance requirements.\n"
              "\n"
              "ITR: Choose the pattern type that best matches their description.\n"
              "If they mention multiple patterns (e.g., 'cleaned after each batch AND annual overhaul'),\n"
              "choose the more frequent/important one, or note both in :details.\n"
              "\n"
              "Be specific in :details - capture actual schedules, durations, triggers.\n"
              "Good: 'Cleaning takes 4 hours after each batch'\n"
              "Bad: 'Needs maintenance sometimes'\n"
              "\n"
              "For :mtbf, only provide if they mention reliability/failure rates.")
         :val {:type :task-planned-maintenance
               :details {:maintenance-duration {:amount 4 :units :hours}
                         :trigger "After each fermentation batch completes"
                         :description "Tank must be cleaned and sanitized between batches"}
               :mtbf {:amount 2000 :units :hours}}}}})

;;; Validate at load time
(dsu/validate-DS-instructions av-and-main av-and-main-DS-schema)

;;; ============================== DS Util Methods ==============================
(defn completeness-test
  "Availability is complete when we have availability-pattern with type."
  [ascr]
  (and (contains? ascr :availability-pattern)
       (contains? (:availability-pattern ascr) :type)))

(defmethod dsu/ds-combine :resources/availability-and-maintenance
  [_tag scr ascr]
  (let [ascr-id (:id ascr)
        ascr-without-id (dissoc ascr :id)]
    (if (empty? ascr-without-id)
      (if ascr-id (assoc scr :id ascr-id) scr)
      (merge ascr scr))))

(defmethod dsu/ds-complete? :resources/availability-and-maintenance
  [_tag ascr]
  (let [stripped-ascr (dsu/strip-annotations ascr)]
    (completeness-test stripped-ascr)))

;;; ============================== Initialization ==============================

(defn init-av-and-main
  []
  (dsu/validate-DS-instructions av-and-main av-and-main-DS-schema)
  (let [ds-with-schema (assoc av-and-main :malli-schema-str (str av-and-main-DS-schema))]
    (when-not (sdb/same-DS-instructions? ds-with-schema)
      (log! :info "Updating availability-and-maintenance DS in system DB.")
      (sdb/put-DS-instructions! ds-with-schema))))

(defstate ds-mount
  :start (init-av-and-main))
