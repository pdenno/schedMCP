(ns sched-tbd.tools.iviewr.domain.resources.capacity-and-capability
  "Malli-based Discovery Schema for understanding resource capacity (how much/how fast) and capability (what can it do).
   Instance-based: adds capacity/capability data to existing resource-type instances."
  (:require
   [mount.core :as mount :refer [defstate]]
   [sched-tbd.tools.orch.ds-util :as dsu :refer [annotated-schema]]
   [sched-tbd.system-db :as sdb]
   [sched-tbd.util :as util :refer [log!]]))

;;; ============================== Malli Schemas ==============================
(def capacity-map-schema
  [:map {:closed true}
   [:throughput {:optional true} :string]
   [:batch-size {:optional true} [:map
                                  [:min {:optional true} [:or :int :string]]
                                  [:max {:optional true} [:or :int :string]]]]
   [:units-of-measure {:optional true} :keyword]])

(def capabilities-map-schema
  [:map {:closed true}
   [:operations {:optional true} [:vector :string]]
   [:products {:optional true} [:vector :string]]
   [:skills {:optional true} [:vector :string]]])

(def capacity-and-capability-DS-schema
  "Malli schema for resources capacity-and-capability Discovery Schema."
  [:map {:closed true}
   [:resource-type (annotated-schema :string)]
   [:capacity {:optional true} (annotated-schema capacity-map-schema)]
   [:capabilities {:optional true} (annotated-schema capabilities-map-schema)]])

;;; ============================== DS Definition ==============================
(dsu/write-ds-lookup! :resources/capacity-and-capability)

(def capacity-and-capability
  {:id :resources/capacity-and-capability
   :budget-decrement 0.15
   :parametric? true
   :question-topics {:DS-topics/source-ds :resources/warm-up,
                     :DS-topics/source-property :resource-types
                     :DS-topics/target-ds :resources/capacity-and-capability}
   :interview-objective
   (str "Understand what resources can do (capability) and their throughput characteristics (capacity).\n"
        "\n"
        "IMPORTANT: This is an INSTANCE-BASED DS that ADDS DATA to existing resource instances.\n"
        "The :id field identifies which resource-type instance you're enriching.\n"
        "\n"
        "CAPACITY - answers 'How much?' and 'How fast?'\n"
        "FTQ: Ask questions like:\n"
        "  'How much can [resource] process per hour/day/batch?'\n"
        "  'What is the throughput of [resource]?'\n"
        "  'Are there batch size constraints?'\n"
        "\n"
        "ITR: Encode capacity information:\n"
        "  :throughput - Rate with units (e.g., '50 units/hour', '500 gallons/batch', '8 hours/product')\n"
        "  :batch-size - Optional {:min X :max Y} for batch constraints\n"
        "  :units-of-measure - Keyword like :gallons, :units, :hours, :pieces\n"
        "\n"
        "CAPABILITY - answers 'What can it do?'\n"
        "FTQ: Ask questions like:\n"
        "  'What operations can [resource] perform?'\n"
        "  'Which products can [resource] handle?'\n"
        "  'For workers: What skills do they have?'\n"
        "\n"
        "ITR: Encode capability information:\n"
        "  :operations - Vector of operation names (e.g., ['cutting', 'welding', 'assembly'])\n"
        "  :products - Vector of product types (e.g., ['IPA', 'Lager', 'Stout'])\n"
        "  :skills - For human resources, skill descriptions (e.g., ['CNC programming', 'blueprint reading'])\n"
        "\n"
        "Complete when resource has EITHER :capacity OR :capabilities data (or both).\n"
        "Not all resources need both - equipment often has capacity, humans have skills.\n")
   :DS {:resource-type
        {:comment "The resource type we're describing"
         :val "Fermentation Tanks"}

        :capacity
        {:comment
         (str "Throughput and batch characteristics.\n"
              "ITR: Ask about:\n"
              "  - How much can it process at once?\n"
              "  - How long does processing take?\n"
              "  - Are there minimum or maximum batch sizes?\n"
              "\n"
              "Express throughput in their natural units.\n"
              "Good: '500 gallons/batch', '12 units/hour', '200 pieces/shift'\n"
              "Avoid vague units like 'capacity: high'")
         :val {:throughput "500 gallons/batch"
               :batch-size {:min 100 :max 500}
               :units-of-measure :gallons}}

        :capabilities
        {:comment
         (str "What the resource can do.\n"
              "ITR:\n"
              "  :operations - List specific operations (processes/tasks)\n"
              "  :products - List product types it can handle\n"
              "  :skills - For humans, list skills/certifications\n"
              "\n"
              "Not all fields required - encode what's relevant.\n"
              "Equipment typically has operations/products.\n"
              "Humans typically have skills/operations.")
         :val {:operations ["fermentation" "cold-storage" "carbonation"]
               :products ["IPA" "Lager" "Stout" "Porter" "Ale"]}}}})

;;; Validate at load time
(dsu/validate-DS-instructions capacity-and-capability capacity-and-capability-DS-schema)

;;; ============================== DS Util Methods ==============================
(defn completeness-test
  "Capacity/capability is complete when we have either :capacity OR :capabilities data."
  [ascr]
  (and (contains? ascr :resource-type)
       (or (contains? ascr :capacity)
           (contains? ascr :capabilities))))

(defmethod dsu/ds-combine :resources/capacity-and-capability
  [_tag scr ascr]
  (let [ascr-id (:id ascr)
        ascr-without-id (dissoc ascr :id)]
    (if (empty? ascr-without-id)
      (if ascr-id (assoc scr :id ascr-id) scr)
      (merge ascr scr))))

(defmethod dsu/ds-complete? :resources/capacity-and-capability
  [_tag ascr]
  (let [stripped-ascr (dsu/strip-annotations ascr)]
    (completeness-test stripped-ascr)))

;;; ============================== Initialization ==============================

(defn init-capacity-and-capability
  []
  (dsu/validate-DS-instructions capacity-and-capability capacity-and-capability-DS-schema)
  (let [ds-with-schema (assoc capacity-and-capability :malli-schema-str (str capacity-and-capability-DS-schema))]
    (when-not (sdb/same-DS-instructions? ds-with-schema)
      (log! :info "Updating capacity-and-capability DS in system DB.")
      (sdb/put-DS-instructions! ds-with-schema))))

(defstate ds-mount
  :start (init-capacity-and-capability))
