(ns sched-tbd.tools.iviewr.domain.resources.follow-up
  "Malli-based Discovery Schema for capturing additional resource considerations not covered by other DSs.
   Instance-based: adds follow-up data to existing resource-type instances."
  (:require
   [mount.core :as mount :refer [defstate]]
   [sched-tbd.tools.orch.ds-util :as dsu :refer [annotated-schema]]
   [sched-tbd.system-db :as sdb]
   [sched-tbd.util :as util :refer [log!]]))

;;; ============================== Malli Schemas ==============================
(def follow-up-DS-schema
  "Malli schema for resources follow-up Discovery Schema."
  [:map  {:closed true}
   [:resource-type (annotated-schema :string)]
   [:additional-considerations {:optional true} (annotated-schema [:vector :string])]
   [:clarifications {:optional true} (annotated-schema [:map-of :keyword :string])]])

;;; ============================== DS Definition ==============================
(dsu/write-ds-lookup! :resources/follow-up)

(def follow-up
  {:id :resources/follow-up
   :budget-decrement 0.50 ; you get TWO questions, max.
   :parametric? true
   :question-topics {:DS-topics/source-ds :resources/warm-up,
                     :DS-topics/source-property :resource-types
                     :DS-topics/target-ds :resources/follow-up}
   :interview-objective
   (str "Capture any additional resource considerations not covered by previous DSs.\n"
        "\n"
        "IMPORTANT: This is an INSTANCE-BASED DS that ADDS DATA to existing resource instances.\n"
        "The :id field identifies which resource-type instance you're enriching.\n"
        "\n"
        "This is the interviewer's opportunity to:\n"
        "  1) Ask about anything important that wasn't covered\n"
        "  2) Clarify or refine information from previous conversations\n"
        "  3) Explore nuances and edge cases\n"
        "  4) Address gaps in understanding\n"
        "\n"
        "FTQ: The questions are interviewer-driven based on context. Examples:\n"
        "  'Is there anything else important about [resource] we haven't discussed?'\n"
        "  'Earlier you mentioned [X] - can you clarify that?'\n"
        "  'How do [resource-A] and [resource-B] interact?'\n"
        "  'Are there any special cases or exceptions for [resource]?'\n"
        "\n"
        "ITR: Encode follow-up information:\n"
        "\n"
        ":additional-considerations - Vector of new points\n"
        "  Example: ['Tanks 1-2 are older models with less precise control'\n"
        "            'Can borrow capacity from sister brewery in emergencies'\n"
        "            'New automation system being installed next quarter']\n"
        "\n"
        ":clarifications - Map of clarifications to previous information\n"
        "  Example: {:capacity 'The 500 gallon capacity is effective volume, not total'\n"
        "            :maintenance 'Cleaning time varies by beer type - dark beers take longer'}\n"
        "\n"
        "Completion is budget-based - the interviewer decides when follow-up is thorough.\n"
        "Typically completes after addressing 2-3 follow-up topics or exhausting budget.\n")
   :DS {:resource-type
        {:comment "The resource type we're following up on"
         :val "Fermentation Tanks"}

        :additional-considerations
        {:comment
         (str "New information not captured in previous DSs.\n"
              "\n"
              "ITR: This is a catch-all for important details like:\n"
              "  - Differences between individual instances\n"
              "  - Workarounds or special procedures\n"
              "  - Future plans or changes\n"
              "  - Interactions with other resources\n"
              "  - Edge cases or exceptions\n"
              "  - Quality/reliability characteristics\n"
              "  - Constraints not previously mentioned\n"
              "\n"
              "Each item should be a complete sentence or phrase.\n"
              "Be specific - vague statements like 'sometimes has issues' aren't helpful.")
         :val ["Fermentation-tank-1 and fermentation-tank-2 are older models with less precise temperature control"
               "Fermentation-tank-3 is newer and preferred for temperature-sensitive IPAs"
               "In peak season we can borrow two tanks from our sister brewery 20 miles away"
               "Tanks require nitrogen purging after cleaning, which adds 30 minutes"]}

        :clarifications
        {:comment
         (str "Refinements or corrections to information from previous DSs.\n"
              "\n"
              "ITR: Use this when:\n"
              "  - Interviewee corrects earlier statement\n"
              "  - Additional context changes interpretation\n"
              "  - Nuance was missed in initial capture\n"
              "\n"
              "Format as map with keys indicating what's being clarified.\n"
              "Example: {:capacity 'explanation' :availability 'explanation'}")
         :val {:capacity "The 500 gallon capacity is effective fermentation volume, not total tank volume"
               :maintenance "Cleaning time varies: 4 hours for light beers, 6 hours for dark beers due to residue"
               :availability "Emergency maintenance can happen anytime - average once per month per tank"}}}})

;;; Validate at load time
(dsu/validate-DS-instructions follow-up follow-up-DS-schema)

;;; ============================== DS Util Methods ==============================
(defn completeness-test
  "Follow-up is budget-based - always considered potentially incomplete.
   Interviewer decides when to move on based on budget and information gathered."
  [ascr]
  false)

(defmethod dsu/ds-combine :resources/follow-up
  [_tag scr ascr]
  (let [ascr-id (:id ascr)
        ascr-without-id (dissoc ascr :id)]
    (if (empty? ascr-without-id)
      (if ascr-id (assoc scr :id ascr-id) scr)
      (let [merged (merge ascr scr)
            merged (if (and (:additional-considerations ascr)
                            (:additional-considerations scr))
                     (update merged :additional-considerations
                             (fn [old-vec]
                               (vec (concat old-vec (:additional-considerations scr)))))
                     merged)
            merged (if (and (:clarifications ascr)
                            (:clarifications scr))
                     (update merged :clarifications
                             (fn [old-map]
                               (merge old-map (:clarifications scr))))
                     merged)]
        merged))))

(defmethod dsu/ds-complete? :resources/follow-up
  [_tag ascr]
  (completeness-test ascr))

;;; ============================== Initialization ==============================
(defn init-follow-up
  []
  (dsu/validate-DS-instructions follow-up follow-up-DS-schema)
  (let [ds-with-schema (assoc follow-up :malli-schema-str (str follow-up-DS-schema))]
    (when-not (sdb/same-DS-instructions? ds-with-schema)
      (log! :info "Updating follow-up DS in system DB.")
      (sdb/put-DS-instructions! ds-with-schema))))

(defstate ds-mount
  :start (init-follow-up))
