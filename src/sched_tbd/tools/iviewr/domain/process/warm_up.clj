(ns sched-tbd.tools.iviewr.domain.process.warm-up
  "Discovery Schema to elicit general information about the scheduling problem the interviewees are interested in solving.
   Has Malli-based validation."
  (:require
   [clojure.edn :as edn]
   [clojure.pprint :refer [cl-format]]
   [mount.core :as mount :refer [defstate]]
   [sched-tbd.tools.orch.ds-util :as dsu :refer [annotated-schema]]
   [sched-tbd.project-db :as pdb]
   [sched-tbd.system-db :as sdb]
   [sched-tbd.util :as util :refer [log!]]))

;;; ============================== Malli Schemas ==============================
(dsu/write-ds-lookup! :process/warm-up)

(def warm-up-DS-schema
  "Malli schema for warm-up Discovery Schema."
  [:map {:closed true}
   [:scheduling-challenges (annotated-schema [:vector :string])]
   [:one-more-thing {:optional true} (annotated-schema :string)]
   [:product-or-service-name (annotated-schema :string)]])

(def warm-up
  {:id :process/warm-up
   :budget-decrement 0.10
   :keywords ["scheduling challenges"]
   :interview-objective
   (str
    "This is typically the DS you should use before any other, before any conversation with the users has occurred.\n"
    "This DS uses a 'warm-up style of questioning': It asks a broad question to discover what the users have on their minds.\n"
    "The objective is to \n"
    "   1) get the interviewees started in discussing their scheduling problem, and,\n"
    "   2) make some basic observations about the scheduling challenges they face.\n"
    "Formulate the Question (FTQ):\n"
    "No need to think about this time; simply ask this question:\n"
    "\n"
    " 'What are the products you make or the services you provide, and what is the scheduling challenge involving them? Please describe in a few sentences.' \n"
    "\n"
    "Completing this DS may require more than just that one question.\n"
    "Examine the DS to determine what other questions you may wish to ask.\n")
   :DS {:scheduling-challenges
        {:comment
         (str "ITR:\n"
              "The value here should be an enumeration of any of the 13 keywords provided below that characterize the kinds of problems they face.\n"
              "FTQ: Do not ask questions specifically about these; let them speak their mind, in their own words.\n"
              "\n"
              "ITR: Here are the 13 keywords with definitions you can use to Interpret The Response (ITR):\n"
              "\n"
              "  1) raw-material-uncertainty : They sometimes don't have the raw material they need to make what they want to make.\n"
              "  2) demand-uncertainty : They are uncertain what to make because they are uncertain what customers need.\n"
              "  3) planned-maintenance : They need to accommodate equipment maintenance schedules in their production schedules.\n"
              "  4) equipment-changeover : The time it takes to change equipment setting and tooling is considerable.\n"
              "  5) equipment-availability : They struggle with equipment breakdowns.\n"
              "  6) equipment-utilization : They have expensive equipment that they would like to be able to use more.\n"
              "  7) worker-availability : They struggle with shortages of workers, including workers with required skills.\n"
              "  8) bottleneck-processes : The pace of their production is throttled by just a few processes.\n"
              "  9) process-variation : They have many different processes for making roughly the same class of products.\n"
              "  10) product-variation : They have many different products to make.\n"
              "  11) quality-release-constraints : They must accommodate mandatory hold periods for quality testing, inspection, or approval before product can proceed or ship.\n"
              "  12) resource-assignment : They need to reserve several resources for simultaneous use.\n"
              "  13) meeting-KPIs : They mention key performance indicators (KPIs) or difficulty performing to them.\n"
              "\n"
              "ITR: Suppose they answered the warm-up question with the following:\n"

              "    'We primarily produce various types of plate glass, including clear, tinted, and tempered glass, used in construction, "
              "     automotive, and architectural applications. Our main scheduling challenge is efficiently coordinating production runs to "
              "     match supply with fluctuating demand, minimize downtime during equipment changeovers for different glass types, and manage "
              "     the lead times associated with raw material sourcing and delivery. Additionally, we must balance production with the availability "
              "     of skilled labor and maintenance schedules to ensure optimal use of resources.'\n"
              "\n"
              "Then a reasonable response to for scheduling challenges would be\n"
              "  [\"process-variation\", \"demand-uncertainty\", \"equipment-changeover\", \"skilled-worker-availability\", \"planned-maintenance\", \"product-variation\"].\n")
         :val
         ["process-variation", "demand-uncertainty", "equipment-changeover", "worker-availability", "planned-maintenance", "product-variation"]}

        :one-more-thing
        {:comment
         (str "ITR: This is an opportunity to make one more observation about their challenges, perhaps one based on inference from what they said.\n"
              "FTQ: There is no additional question to pose here.\n"
              "Your response should be a sentence or two.")
         :val "They are probably talking about scheduling production on multiple lines."}

        :product-or-service-name
        {:comment "ITR: Based only on the interviewees' response to prior questions, provide a name for the product they produce or service they deliver."
         :val "plate glass"}}})

;;; Validate at load time
(dsu/validate-DS-instructions warm-up warm-up-DS-schema)

;;; ============================== DS Util Methods ==============================
(defn completeness-test
  "Check if the ASCR contains all three required keys for warm-up DS."
  [ascr]
  (and (contains? ascr :scheduling-challenges)
       (contains? ascr :product-or-service-name)))

(defmethod dsu/ds-combine :process/warm-up
  [_tag scr ascr]
  (merge ascr scr))

(defmethod dsu/ds-complete? :process/warm-up
  [_tag ascr]
  (let [stripped-ascr (dsu/strip-annotations ascr)]
    (completeness-test stripped-ascr)))

(def challenge-defs
  "I don't actually claim that the following are 'orthogonal and covering'. Nor are they all root causes. They are part of warm-up--getting people talking.
   For example, (1) KPIs are objectives, not constraints, (2) many actual constraints (hard sequencing constraints, batch size constraints)
   aren't things I'd encourage discussion about, and (3) bottlenecks are caused by something more fundamental (other things on the list)."
  {"raw-material-uncertainty" "They sometimes don't have the raw material they need to make what they want to make."
   "demand-uncertainty" "They are uncertain what to make because they are uncertain what customers need."
   "planned-maintenance" "They need to accommodate equipment maintenance schedules in their production schedules."
   "equipment-changeover" "The time it takes to change equipment setting and tooling is considerable."
   "equipment-availability" "They struggle with equipment breakdowns."
   "equipment-utilization" "They have expensive equipment that they would like to be able to use more." ; No ontology
   "worker-availability" "They struggle with shortages of workers, including workers with required skills."
   "bottleneck-processes" "The pace of their production is throttled by just a few processes."
   "process-variation" "They have many different processes for making roughly the same class of products."
   "product-variation" "They have many different products to make." ; No ontology
   "quality-release-constraints" "They must accommodate mandatory hold periods for quality testing, inspection, or approval before product can proceed or ship."
   "resource-assignment" "They need to reserve several resources for simultaneous use." ; No ontology yet
   "meeting-KPIs" "They mention key performance indicators (KPIs) or difficulty performing to them."}) ; No ontology

(defmethod dsu/ascr-post-process! :process/warm-up
  [_tag info]
  (let [{:keys [pid ascr-id]} info
        {ascr-map :ascr/dstruct} (pdb/get-ASCR pid ascr-id)
        {:keys [one-more-thing]} ascr-map
        claims (->> ascr-map
                    :scheduling-challenges
                    (reduce (fn [r k]
                              (-> r
                                  (conj (cl-format nil "(challenge ~A ~A)" pid k))
                                  (conj (cl-format nil "(challenge-def ~A ~S)" k (get challenge-defs k)))))
                            []))
        claims (cond-> claims
                 one-more-thing (conj (cl-format nil "(custom-challenge ~A ~S)" pid one-more-thing)))]
    (when claims (doseq [c claims] (pdb/add-claim! pid (edn/read-string c))))))

;;; ============================== Initialization ==============================
(defn init-warm-up
  []
  (dsu/validate-DS-instructions warm-up warm-up-DS-schema)
  (let [ds-with-schema (assoc warm-up :malli-schema-str (str warm-up-DS-schema))]
    (when-not (sdb/same-DS-instructions? ds-with-schema)
      (log! :info "Updating warm-up DS in system DB.")
      (sdb/put-DS-instructions! ds-with-schema))))

(defstate ds-mount
  :start (init-warm-up))
