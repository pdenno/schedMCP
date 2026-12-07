(ns sched-tbd.tools.iviewr.domain.resources.challenges
  "Malli-based Discovery Schema for exploring specific challenges with a resource type.
   This is a parametric DS: the Orchestrator specifies which resource type to focus on,
   and the ITR agent categorizes challenges using predefined keywords while capturing details."
  (:require
   [clojure.edn :as edn]
   [clojure.pprint :refer [cl-format]]
   [clojure.string :as str]
   [mount.core :as mount :refer [defstate]]
   [sched-tbd.tools.orch.ds-util :as dsu :refer [annotated-schema]]
   [sched-tbd.project-db :as pdb]
   [sched-tbd.system-db :as sdb]
   [sched-tbd.util :as util :refer [log!]]))

;;; ============================== Challenge Definitions ==============================

(def challenge-defs
  "Keywords and definitions for resource challenges. The ITR agent selects applicable ones
   based on what the interviewee describes about difficulties with a specific resource type."
  {"unplanned-downtime"      "Equipment breaks down unexpectedly, causing schedule disruptions and lost production time."
   "planned-maintenance"     "Scheduled maintenance windows reduce availability and must be worked around in the schedule."
   "worker-absences"         "Vacations, sick days, training, and turnover affect staffing levels and capability."
   "shift-constraints"       "Resource is only available during certain hours or days, not 24/7 operation."
   "skill-variability"       "Workers have different skill levels, certifications, or learning curves affecting productivity."
   "changeover-times"        "Significant setup or cleanup time required between different products, batches, or configurations."
   "capacity-limits"         "Not enough of the resource to meet demand, especially during peak periods."
   "shared-resource"         "Resource is contested by multiple production lines, processes, or departments."
   "quality-variability"     "Resource output quality is inconsistent, leading to rework, scrap, or inspection delays."
   "coordination-required"   "Multiple resources must work together simultaneously, complicating scheduling."
   "material-dependencies"   "Resource is often waiting on upstream materials, supplies, or prior process completion."
   "warmup-cooldown"         "Resource needs warmup time before use, cooldown after, or has time-sensitive processing windows."
   "tooling-availability"    "Tooling, fixtures, or consumables limit when or how the resource can be used."
   "external-constraints"    "Regulatory, environmental, or contractual restrictions limit resource use (noise, emissions, permits)."})

;;; ============================== Malli Schemas ==============================

(def challenges-DS-schema
  "Malli schema for resources challenges Discovery Schema."
  [:map {:closed true}
   [:resource-focus (annotated-schema :string)]
   [:challenge-types (annotated-schema [:vector :string])]
   [:challenge-details (annotated-schema [:vector :string])]
   [:severity-ranking (annotated-schema [:int {:min 1 :max 10}])]
   [:one-more-thing (annotated-schema :string)]])

;;; ============================== DS Definition ==============================
(dsu/write-ds-lookup! :resources/challenges)

(def challenges
  {:id :resources/challenges
   :budget-decrement 0.10
   :parametric? true
   :question-topics {:DS-topics/source-ds :resources/warm-up,
                     :DS-topics/source-property :resource-types
                     :DS-topics/ranking-property :severity-ranking
                     :DS-topics/target-ds :resources/challenges}
   :interview-objective
   (str "This DS explores challenges with a SPECIFIC resource type.\n"
        "The Orchestrator specifies the resource type to focus on via the `args` parameter.\n"
        "Your job is to understand WHY this resource is difficult to schedule around.\n\n"
        "FTQ (Formulate The Question):\n"
        "Ask about difficulties they experience with this specific resource type.\n"
        "Example: 'You mentioned fermentation tanks are critical. What makes them difficult to schedule around?'\n\n"
        "Follow up to understand:\n"
        "  - How often does this problem occur?\n"
        "  - What do they do when it happens?\n"
        "  - Which challenge is most impactful on their schedule?\n")
   :DS {:resource-focus
        {:comment
         (str "ITR: The specific resource type being discussed.\n"
              "This should match the resource specified in the Orchestrator's args.\n"
              "Examples: 'fermentation tanks', 'CNC machines', 'skilled welders', 'packaging line'\n")
         :val "fermentation tanks"}

        :challenge-types
        {:comment
         (str "ITR: Select applicable keywords from the 14 challenge types below.\n"
              "Choose based on what they describe about difficulties with this resource.\n"
              "Multiple challenges are common; select all that apply.\n\n"
              "Challenge Keywords:\n"
              "  1) unplanned-downtime     : Equipment breaks down unexpectedly, causing schedule disruptions.\n"
              "  2) planned-maintenance    : Scheduled maintenance windows reduce availability.\n"
              "  3) worker-absences        : Vacations, sick days, training, turnover affect staffing.\n"
              "  4) shift-constraints      : Resource only available during certain hours or days.\n"
              "  5) skill-variability      : Workers have different skill levels or certifications.\n"
              "  6) changeover-times       : Significant setup or cleanup time between products/batches.\n"
              "  7) capacity-limits        : Not enough resource to meet demand peaks.\n"
              "  8) shared-resource        : Resource contested by multiple lines or processes.\n"
              "  9) quality-variability    : Inconsistent output causing rework or scrap.\n"
              "  10) coordination-required : Multiple resources must work together simultaneously.\n"
              "  11) material-dependencies : Waiting on upstream materials or prior processes.\n"
              "  12) warmup-cooldown       : Needs preparation time or has time-sensitive processing.\n"
              "  13) tooling-availability  : Tooling or fixtures limit resource capability.\n"
              "  14) external-constraints  : Regulatory, environmental, or contractual restrictions.\n\n"
              "Example: If they say 'tanks need 4 hours of cleaning between batches and we never have enough during busy season',\n"
              "select: [\"changeover-times\", \"capacity-limits\"]\n")
         :val ["changeover-times" "capacity-limits" "planned-maintenance"]}

        :challenge-details
        {:comment
         (str "ITR: Capture specific details they mention about each challenge.\n"
              "Keep their language and specificity. Include numbers if they provide them.\n"
              "Examples:\n"
              "  'CIP cleaning takes 4-6 hours between batches'\n"
              "  'Only have 3 tanks but need 5 during peak season'\n"
              "  'Maintenance is scheduled monthly but often runs over'\n")
         :val ["CIP cleaning takes 4-6 hours between different beer styles"
               "Only 4 fermentation tanks but need capacity for 6 batches during busy months"
               "Monthly maintenance on tanks usually takes a full day"]}

        :severity-ranking
        {:comment
         (str "FTQ: Ask something like this: 'On a scale from 1 to 10, 1 being 'not a big deal' and 10 being 'a real pain point'\n"
              "how would you rate the challenge the use of this resource type presents.")
         :val 5}

        :one-more-thing
        {:comment
         (str "ITR: Your observation about the dominant challenge and its scheduling impact.\n"
              "What's the most important insight for scheduling this resource?\n"
              "One or two sentences summarizing what you learned.\n")
         :val "The core issue is tank capacity during peak season. Changeover times exacerbate this because cleaning between styles is unavoidable, effectively reducing usable capacity further."}}})

;;; Validate at load time
(dsu/validate-DS-instructions challenges challenges-DS-schema)

;;; ============================== DS Util Methods ==============================
(defn completeness-test
  "Resource challenges is complete when we have the key fields populated."
  [ascr]
  (and (not (str/blank? (:resource-focus ascr)))
       (seq (:challenge-types ascr))
       (number? (:severity-ranking ascr))))

(defmethod dsu/ds-combine :resources/challenges
  [_tag scr ascr]
  (merge ascr scr))

(defmethod dsu/ds-complete? :resources/challenges
  [_tag ascr]
  (let [stripped-ascr (dsu/strip-annotations ascr)]
    (completeness-test stripped-ascr)))

(defmethod dsu/ascr-post-process! :resources/challenges
  [_tag info]
  (let [{:keys [pid ascr-id]} info
        ascr-map (-> (pdb/get-ASCR pid ascr-id) :ascr/dstruct)
        question-topic (->> ascr-id name (re-matches #"\w+--(.*)") second keyword)
        resource-focus (:resource-focus ascr-map)
        challenge-types (:challenge-types ascr-map)
        severity-ranking (:severity-ranking ascr-map)
        one-more-thing (:one-more-thing ascr-map)
        ;; Build claims from challenge types
        type-claims (mapv (fn [ct]
                            (cl-format nil "(resource-challenge ~A ~A ~S ~S)"
                                       pid question-topic resource-focus (keyword ct)))
                          challenge-types)
        ;; Add challenge definitions
        def-claims (mapv (fn [ct]
                           (cl-format nil "(challenge-def ~S ~S)"
                                      (keyword ct) (get challenge-defs ct)))
                         challenge-types)
        ;; Add severity ranking if present
        severity-claims (when severity-ranking
                          [(cl-format nil "(challenge-severity-ranking ~A ~A ~S ~S)"
                                      pid question-topic resource-focus severity-ranking)])
        ;; Add summary observation
        summary-claims (when one-more-thing
                         [(cl-format nil "(resource-challenge-summary ~A ~A ~S ~S)"
                                     pid question-topic resource-focus one-more-thing)])
        all-claims (concat type-claims def-claims severity-claims summary-claims)]
    (when (seq all-claims)
      (doseq [c all-claims]
        (pdb/add-claim! pid (edn/read-string c))))))

;;; ============================== Initialization ==============================
(defn init-challenges
  []
  (dsu/validate-DS-instructions challenges challenges-DS-schema)
  (let [ds-with-schema (assoc challenges :malli-schema-str (str challenges-DS-schema))]
    (when-not (sdb/same-DS-instructions? ds-with-schema)
      (log! :info "Updating challenges DS in system DB.")
      (sdb/put-DS-instructions! ds-with-schema))))

(defstate ds-mount
  :start (init-challenges))
