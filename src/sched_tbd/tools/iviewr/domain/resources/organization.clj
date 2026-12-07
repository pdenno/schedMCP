(ns sched-tbd.tools.iviewr.domain.resources.organization
  "Malli-based Discovery Schema for understanding physical and logical arrangement of resources.
   Instance-based: adds organization data to existing resource-type instances."
  (:require
   [mount.core :as mount :refer [defstate]]
   [sched-tbd.tools.orch.ds-util :as dsu :refer [annotated-schema]]
   [sched-tbd.system-db :as sdb]
   [sched-tbd.util :as util :refer [log!]]))

;;; ============================== Malli Schemas ==============================
(def layout-type-enum
  [:enum :flow-line :job-shop :cellular :hybrid])

(def reconfigurability-enum
  [:enum :fixed :semi-flexible :highly-flexible])

(def organization-DS-schema
  "Malli schema for resources organization Discovery Schema."
  [:map {:closed true}
   [:resource-type (annotated-schema :string)]
   [:layout-type {:optional true} (annotated-schema layout-type-enum)]
   [:reconfigurability {:optional true} (annotated-schema reconfigurability-enum)]
   [:flow-line-membership {:optional true} (annotated-schema :keyword)]
   [:location {:optional true} (annotated-schema :string)]])

;;; ============================== DS Definition ==============================
(dsu/write-ds-lookup! :resources/organization)

(def organization
  {:id :resources/organization
   :budget-decrement 0.12
   :parametric? true
   :question-topics {:DS-topics/source-ds :resources/warm-up,
                     :DS-topics/source-property :resource-types
                     :DS-topics/target-ds :resources/organization}
   :interview-objective
   (str "Understand the physical and logical arrangement of resources.\n"
        "\n"
        "IMPORTANT: This is an INSTANCE-BASED DS that ADDS DATA to existing resource instances.\n"
        "The :id field identifies which resource-type instance you're enriching.\n"
        "\n"
        "FTQ: Ask questions like:\n"
        "  'How are your [resources] organized? Are they arranged in a line, or flexibly positioned?'\n"
        "  'Can [resources] be easily rearranged or are they fixed in place?'\n"
        "  'Are [resources] part of specific production lines?'\n"
        "  'Does physical location matter for scheduling?'\n"
        "\n"
        "ITR: Encode organization information:\n"
        "\n"
        ":layout-type (how resources are arranged)\n"
        "  :flow-line - Resources arranged in sequential production line\n"
        "               Example: 'Tanks are arranged in brewing order: mash -> boil -> ferment -> package'\n"
        "  :job-shop - Resources flexibly positioned, products route between them\n"
        "              Example: 'Parts move between different machining stations as needed'\n"
        "  :cellular - Resources grouped into cells for product families\n"
        "              Example: 'We have a cell for small parts and a cell for large parts'\n"
        "  :hybrid - Mix of above patterns\n"
        "            Example: 'Main line is flow-line, but finishing area is job-shop'\n"
        "\n"
        ":reconfigurability (how easily resources can be rearranged)\n"
        "  :fixed - Cannot be moved or reconfigured\n"
        "           Example: 'Tanks are bolted down, piping is fixed'\n"
        "  :semi-flexible - Can be rearranged but requires significant effort\n"
        "                   Example: 'Machines can be moved but takes a day and electrician'\n"
        "  :highly-flexible - Easy to rearrange\n"
        "                     Example: 'Workbenches on wheels, can reconfigure in an hour'\n"
        "\n"
        ":flow-line-membership (if part of named production line)\n"
        "  Keyword identifier for the line\n"
        "  Example: :brewing-line-a, :assembly-line-1, :packaging-line-b\n"
        "\n"
        ":location (physical location if relevant)\n"
        "  Free-text description\n"
        "  Example: 'Building 1, Floor 2, North Wing'\n"
        "  Only ask if location matters for scheduling (distance, logistics, etc.)\n"
        "\n"
        "Complete when resource has :layout-type OR :flow-line-membership.\n")
   :DS {:resource-type
        {:comment "The resource type we're describing"
         :val "Fermentation Tanks"}

        :layout-type
        {:comment
         (str "How are these resources arranged?\n"
              "\n"
              "ITR: Choose based on their description:\n"
              "  :flow-line - Sequential, products flow through in order\n"
              "  :job-shop - Flexible routing, products move between resources\n"
              "  :cellular - Grouped for product families\n"
              "  :hybrid - Mixed approach\n"
              "\n"
              "If they describe fixed sequential processing, use :flow-line.\n"
              "If products can route flexibly, use :job-shop.\n"
              "If they mention 'cells' or 'product families', use :cellular.")
         :val :flow-line}

        :reconfigurability
        {:comment
         (str "How easily can these resources be rearranged?\n"
              "\n"
              "ITR:\n"
              "  :fixed - Permanent installation, cannot move\n"
              "  :semi-flexible - Can move but requires time/effort\n"
              "  :highly-flexible - Easy to reconfigure\n"
              "\n"
              "Heavy equipment, piped systems usually :fixed.\n"
              "Bolted machines usually :semi-flexible.\n"
              "Portable equipment, workbenches usually :highly-flexible.")
         :val :fixed}

        :flow-line-membership
        {:comment
         (str "If this resource is part of a named production line, identify it.\n"
              "\n"
              "ITR: Use a keyword like :brewing-line-a, :assembly-line-1.\n"
              "Only provide if they explicitly mention line names or distinct production lines.\n"
              "If they don't name lines, you can omit this field.")
         :val :brewing-line-a}

        :location
        {:comment
         (str "Physical location if relevant for scheduling.\n"
              "\n"
              "ITR: Only ask about location if:\n"
              "  - They mention distance/logistics issues\n"
              "  - Resources are in different buildings/floors\n"
              "  - Location affects scheduling\n"
              "\n"
              "For most resources, location doesn't matter for scheduling.\n"
              "Omit this field unless they indicate it's relevant.")
         :val "Fermentation Room, Building 1, Floor 2"}}})

;;; Validate at load time
(dsu/validate-DS-instructions organization organization-DS-schema)

;;; ============================== DS Util Methods ==============================
(defn completeness-test
  "Organization is complete when we have layout-type OR flow-line-membership."
  [ascr]
  (or (contains? ascr :layout-type)
      (contains? ascr :flow-line-membership)))

(defmethod dsu/ds-combine :resources/organization
  [_tag scr ascr]
  (let [ascr-id (:id ascr)
        ascr-without-id (dissoc ascr :id)]
    (if (empty? ascr-without-id)
      (if ascr-id (assoc scr :id ascr-id) scr)
      (merge ascr scr))))

(defmethod dsu/ds-complete? :resources/organization
  [_tag ascr]
  (let [stripped-ascr (dsu/strip-annotations ascr)]
    (completeness-test stripped-ascr)))

;;; ============================== Initialization ==============================
(defn init-organization
  []
  (dsu/validate-DS-instructions organization organization-DS-schema)
  (let [ds-with-schema (assoc organization :malli-schema-str (str organization-DS-schema))]
    (when-not (sdb/same-DS-instructions? ds-with-schema)
      (log! :info "Updating organization DS in system DB.")
      (sdb/put-DS-instructions! ds-with-schema))))

(defstate ds-mount
  :start (init-organization))
