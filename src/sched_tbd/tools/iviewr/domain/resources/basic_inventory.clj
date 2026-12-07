(ns sched-tbd.tools.iviewr.domain.resources.basic-inventory
  "Discovery Schema for enumerating resources with identification strategy.
   Instance-based: each instance represents one resource-type.
   Supports both enumerated (specific instances) and quantity-based (pooled) resources."
  (:require
   [mount.core :as mount :refer [defstate]]
   [sched-tbd.tools.orch.ds-util :as dsu :refer [annotated-schema]]
   [sched-tbd.system-db :as sdb]
   [sched-tbd.util :as util :refer [log!]]))

;;; ============================== Malli Schemas ==============================
(def category-enum
  [:enum
   :equipment
   :human
   :facility
   :material-handling
   :tooling
   :other])

(def basic-inventory-DS-schema
  [:map {:closed true}
   [:resource-type (annotated-schema :string)]
   [:instances {:optional true} (annotated-schema [:vector :keyword])]
   [:quantity {:optional true} (annotated-schema :int)]
   [:description {:optional true} (annotated-schema :string)]
   [:category (annotated-schema category-enum)]])

;;; ============================== DS Definition ==============================
(dsu/write-ds-lookup! :resources/basic-inventory)

(def basic-inventory
  {:id :resources/basic-inventory
   :budget-decrement 0.12
   :parametric? true
   :question-topics {:DS-topics/source-ds :resources/warm-up,
                     :DS-topics/source-property :resource-types
                     :DS-topics/target-ds :resources/basic-inventory}
   :interview-objective
   (str "Build a complete inventory of resources with identification strategy.\n"
        "\n"
        "IMPORTANT: This is an MULTI-INSTANCE DS (:parametric? = true). Each resource-type gets its own ASCR instance.\n"
        "The :id field identifies the resource-type (keyword like :fermentation-tanks, :welders).\n"
        "\n"
        "KEY DECISION: Resources can be either ENUMERATED (individually tracked) or QUANTITY-BASED (pooled).\n"
        "\n"
        "FTQ: For each resource type, ask:\n"
        "  'Do you track your [resource-type] individually, or are they interchangeable?'\n"
        "  'How many [resource-type] do you have?'\n"
        "\n"
        "ITR: Based on their answer, use EITHER :instances OR :quantity:\n"
        "\n"
        "ENUMERATED (use :instances):\n"
        "  When: Resources have individual identity (maintenance records, different capabilities, specific locations)\n"
        "  Example: 'We have Tank-1, Tank-2, and Tank-3. Tank-1 and Tank-2 are newer with better temperature control.'\n"
        "  Encode as: :instances [:fermentation-tank-1 :fermentation-tank-2 :fermentation-tank-3]\n"
        "\n"
        "QUANTITY-BASED (use :quantity):\n"
        "  When: Resources are interchangeable/pooled (any one can do the same work)\n"
        "  Example: 'We have 8 packaging operators who are all cross-trained.'\n"
        "  Encode as: :quantity 8\n"
        "\n"
        "CATEGORIES:\n"
        "  :equipment - Machines, tools, devices\n"
        "  :human - People, operators, workers\n"
        "  :facility - Buildings, rooms, storage areas\n"
        "  :material-handling - Forklifts, conveyors, transport\n"
        "  :tooling - Fixtures, molds, dies, jigs\n"
        "  :other - Anything else (explain in description)\n"
        "\n"
        "FTQ: Also ask for a brief description of what the resource does or how it's used.\n"
        "\n"
        "Complete when resource has EITHER :instances OR :quantity, plus :category and :description.\n")
   :DS {:resource-type
        {:comment "Human-readable name for this resource type"
         :val "Fermentation Tanks"}

        :instances
        {:comment
         (str "If resources are individually tracked, enumerate them with keyword IDs.\n"
              "ITR: Use keywords with hyphens, like :tank-1, :cnc-mill-a, :operator-jane.\n"
              "Only provide :instances if they track resources individually.\n"
              "If they use quantity-based (interchangeable resources), omit this and use :quantity instead.")
         :val [:fermentation-tank-1 :fermentation-tank-2 :fermentation-tank-3]}

        :quantity
        {:comment
         (str "If resources are interchangeable/pooled, provide the count.\n"
              "ITR: Only provide :quantity if resources are NOT individually tracked.\n"
              "If they enumerate specific instances, use :instances instead.")
         :val 3}

        :description
        {:comment "Brief description of the resource - what it is, what it does, how it's used."
         :val "500-gallon stainless steel vessels used for beer fermentation. Each can handle one batch at a time."}

        :category
        {:comment
         (str "Categorize this resource type.\n"
              "Options: :equipment, :human, :facility, :material-handling, :tooling, :other\n"
              "\n"
              ":equipment - Machines, production equipment, tools\n"
              ":human - Workers, operators, specialists\n"
              ":facility - Buildings, rooms, production areas\n"
              ":material-handling - Transport, conveyors, forklifts\n"
              ":tooling - Fixtures, molds, dies, jigs\n"
              ":other - Doesn't fit above categories")
         :val :equipment}}})

;;; Validate at load time
(dsu/validate-DS-instructions basic-inventory basic-inventory-DS-schema)

;;; ============================== DS Util Methods ==============================
(defn completeness-test
  "Basic inventory is complete when we have either :instances OR :quantity, plus :category."
  [ascr]
  (and (contains? ascr :category)
       (or (and (contains? ascr :instances) (seq (:instances ascr)))
           (and (contains? ascr :quantity) (pos? (:quantity ascr))))))

(defmethod dsu/ds-combine :resources/basic-inventory
  [_tag scr ascr]
  (let [ascr-id (:id ascr)
        ascr-without-id (dissoc ascr :id)]
    (if (empty? ascr-without-id)
      (if ascr-id (assoc scr :id ascr-id) scr)
      (merge ascr scr))))

(defmethod dsu/ds-complete? :resources/basic-inventory
  [_tag ascr]
  (let [stripped-ascr (dsu/strip-annotations ascr)]
    (completeness-test stripped-ascr)))

;;; ============================== Initialization ==============================
(defn init-basic-inventory
  []
  (dsu/validate-DS-instructions basic-inventory basic-inventory-DS-schema)
  (let [ds-with-schema (assoc basic-inventory :malli-schema-str (str basic-inventory-DS-schema))]
    (when-not (sdb/same-DS-instructions? ds-with-schema)
      (log! :info "Updating basic-inventory DS in system DB.")
      (sdb/put-DS-instructions! ds-with-schema))))

(defstate ds-mount
  :start (init-basic-inventory))
