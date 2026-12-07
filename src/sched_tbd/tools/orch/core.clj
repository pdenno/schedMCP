(ns sched-tbd.tools.orch.core
  "Orchestrator tools for managing Discovery Schema flow"
  (:require
   [clojure.string :as str]
   [mount.core :refer [defstate]]
   [sched-tbd.mcp-core :as mcore]
   [sched-tbd.mcp-util :as mutil]
   [sched-tbd.tool-system :as tool-system]
   [sched-tbd.project-db :as pdb]
   [sched-tbd.system-db :as sdb]
   [sched-tbd.tools.orch.ds-util :as dsu]
   [sched-tbd.util :refer [alog! log!]]))

;;; Tools are configured by maps {:tool-type <kw>}; the multimethods of sched-tbd.tool-system dispatch on :tool-type.
(def tool-types
  "The orchestrator tools, registered by the orch-tools defstate below."
  [:get-next-ds :start-ds-pursuit :complete-ds :get-progress])

;;; Get Next DS Tool

(defmethod tool-system/tool-name :get-next-ds [_]
  "orch_get_next_ds")

;;; ToDo: This seems quite inadequate. Should talk about SCRs and ASCR.
(defmethod tool-system/tool-description :get-next-ds [_]
  (str "Get comprehensive Discovery Schema status and data for orchestration decisions. "
       "Returns all available DS with their completion status, ASCRs, and interview objectives. "
       "A DS marked parametric has an ASCR for each question topic; question_topics lists the topics named so far "
       "(by the DS that is their source, e.g. resources/warm-up) and which remain. "
       "Pursue one with orch_start_ds_pursuit (or delegate_DS_interview) giving question_topic. "
       "Use the MCP orchestrator guide to analyze this data and make recommendations."))

;;; ToDo: Verify that conversation ID is simply one of :process, :data :resource, or :optimality
(defmethod tool-system/tool-schema :get-next-ds [_]
  {:type "object"
   :properties {:project_id tool-system/project-id-schema
                :conversation_id tool-system/conversation-id-schema}
   :required ["project_id" "conversation_id"]})

(defmethod tool-system/validate-inputs :get-next-ds [_ inputs]
  (tool-system/validate-required-params inputs [:project-id :conversation-id]))

(defmethod tool-system/execute-tool :get-next-ds
  [_tool-config {:keys [project-id conversation-id]}]
  (try
    (let [pid (keyword project-id)
          cid (keyword conversation-id)

          ;; Get all available DS from system DB
          all-ds (sdb/system-DS?)

          ;; Get all ASCRs for this project
          project-ascrs (pdb/list-ASCR pid)

          ;; Get completed DS (those with completed ASCRs)
          completed-ds (into #{}
                             (filter #(let [ascr (pdb/get-ASCR pid %)]
                                        (and ascr (:ascr/completed? ascr)))
                                     project-ascrs))

          ;; Get current active DS
          current-ds (pdb/get-active-DS-id pid cid)

          ;; Get DS in progress (has ASCR but not completed)
          in-progress-ds (into #{}
                               (filter #(let [ascr (pdb/get-ASCR pid %)]
                                          (and ascr (not (:ascr/completed? ascr))))
                                       project-ascrs))

          ;; Build detailed info for each DS
          ds-details (map (fn [ds-id]
                            (let [ds-info (sdb/get-DS-instructions ds-id)
                                  ascr (when (contains? (set project-ascrs) ds-id)
                                         (pdb/get-ASCR pid ds-id))
                                  status (cond
                                           (contains? completed-ds ds-id) "completed"
                                           (contains? in-progress-ds ds-id) "in-progress"
                                           (= current-ds ds-id) "active"
                                           :else "not-started")]
                              {:ds_id (tool-system/ds-id->str ds-id)
                               :status (if (sdb/DS-parametric? ds-id)
                                         (if (seq (pdb/get-ASCRs-of-DS pid ds-id :all? true)) "in-progress (parametric)" "not-started")
                                         status)
                               :parametric (sdb/DS-parametric? ds-id)
                               :interview_objective (:interview-objective ds-info)
                               :budget_remaining (when ascr (:ascr/budget-left ascr))
                               :ascr_summary (when ascr
                                               (dissoc (:ascr/dstruct ascr) :comment))}))
                          all-ds)]

      ;; Return comprehensive data for orchestration decision
      {:available_ds ds-details
       :completed_count (count completed-ds)
       :total_available (count all-ds)
       :current_active_ds (when current-ds (tool-system/ds-id->str current-ds))
       :current_conversation (name cid)
       :project_ASCRs (into {}
                            (map (fn [ds-id]
                                   (let [ascr (pdb/get-ASCR pid ds-id)]
                                     [(tool-system/ds-id->str ds-id) (:ascr/dstruct ascr)]))
                                 project-ascrs))
       :question_topics (dsu/available-question-topics pid)
       :recommendation_needed true
       :orchestrator_guide_available true})
    (catch Exception e
      (log! :error (str "Error in get-next-ds: " (.getMessage e)))
      {:error (str "Failed to get next DS: " (.getMessage e))})))

;;; Start DS Pursuit Tool

(defmethod tool-system/tool-name :start-ds-pursuit [_]
  "orch_start_ds_pursuit")

(defmethod tool-system/tool-description :start-ds-pursuit [_]
  "Begins working on a specific Discovery Schema. Initializes pursuit tracking and returns DS instructions.")

(defmethod tool-system/tool-schema :start-ds-pursuit [_]
  {:type "object"
   :properties {:project_id tool-system/project-id-schema
                :conversation_id tool-system/conversation-id-schema
                :ds_id tool-system/ds-id-schema
                :question_topic tool-system/question-topic-schema
                :budget {:type "integer"
                         :description "Question budget (optional, default 10)"}}
   :required ["project_id" "conversation_id" "ds_id"]})

(defmethod tool-system/validate-inputs :start-ds-pursuit [_ inputs]
  (tool-system/validate-required-params inputs [:project-id :conversation-id :ds-id]))

(defmethod tool-system/execute-tool :start-ds-pursuit
  [_tool-config {:keys [project-id conversation-id ds-id question-topic budget]}]
  (let [pid (keyword project-id)
        cid (keyword conversation-id)
        [ds-id-kw ascr-id] (pdb/resolve-ascr-id ds-id question-topic) ; They differ for a parametric DS.
        ds (sdb/get-DS-instructions ds-id-kw)
        budget (or budget 1.0)]
    (alog! (str "orch_start_ds_pursuit " pid " " cid " " ds-id " " question-topic))
    (cond
      (= ds "") ; get-DS-instructions returns empty string when not found
      {:error (str "Discovery Schema not found: " ds-id)}

      (and (sdb/DS-parametric? ds-id-kw) (= ascr-id ds-id-kw))
      {:error (str ds-id " is a parametric DS: give question_topic (orch_get_next_ds lists the question topics).")}

      :else
      (try
        ;; Set the DS (the ASCR, for a parametric DS) as active for this conversation
        (pdb/ensure-conversation! pid cid)
        (pdb/put-active-DS-id pid cid ascr-id)

        ;; Initialize ASCR if it doesn't exist
        (when-not (pdb/ASCR-exists? pid ascr-id)
          (pdb/init-ASCR! pid ds-id-kw (when-not (= ascr-id ds-id-kw)
                                         (or (not-empty question-topic) (second (str/split (name ascr-id) #"--" 2)))))
          (pdb/put-ASCR-budget-left! pid ascr-id (double budget)))

        ;; Return info about the DS
        {:ds_id (tool-system/ds-id->str ascr-id)
         :interview_objective (:interview-objective ds)
         :ds_template (:DS ds) ; The DS structure itself, not nested under EADS
         :budget budget
         :status "Started DS pursuit"}
        (catch Exception e
          (log! :error (str "Error in start-ds-pursuit: " (.getMessage e)))
          {:error (str "Failed to start DS pursuit: " (.getMessage e))})))))

;;; Complete DS Tool

(defmethod tool-system/tool-name :complete-ds [_]
  "orch_complete_ds")

(defmethod tool-system/tool-description :complete-ds [_]
  "Marks a Discovery Schema pursuit as complete and stores the final ASCR.")

(defmethod tool-system/tool-schema :complete-ds [_]
  {:type "object"
   :properties {:project_id tool-system/project-id-schema
                :conversation_id tool-system/conversation-id-schema
                :final_notes {:type "string"
                              :description "Completion notes"}}
   :required ["project_id" "conversation_id"]})

(defmethod tool-system/validate-inputs :complete-ds [_ inputs]
  (tool-system/validate-required-params inputs [:project-id :conversation-id]))

(defmethod tool-system/execute-tool :complete-ds
  [_tool-config {:keys [project-id conversation-id final-notes]}]
  (let [pid (keyword project-id)
        cid (keyword conversation-id)
        ;; Get the active DS from conversation
        active-ds (pdb/get-active-DS-id pid cid)]
    (alog! (str "orch_complete_ds " pid " " cid))
    (if-not active-ds
      {:error "No active DS to complete"}
      (let [;; Get the current ASCR (which is already up-to-date)
            ascr (pdb/get-ASCR pid active-ds)]
        ;; Mark ASCR as complete, then make the claims and SASTs that some DS make of a completed ASCR
        (pdb/mark-ASCR-complete! pid active-ds)
        (dsu/post-process-ascr! pid active-ds)
        ;; Clear active DS. (Completion is recorded on the ASCR; get-next-ds derives completed DS from ASCRs.)
        (pdb/clear-active-DS-id! pid cid)
        ;; Log final notes if provided
        (when final-notes
          (log! :info (str "DS completed with notes: " final-notes)))
        {:success true
         :ds_id (str (namespace active-ds) "/" (name active-ds))
         :final_ascr ascr
         :validation_results {:valid true}}))))

;;; Get Progress Tool

(defmethod tool-system/tool-name :get-progress [_]
  "orch_get_progress")

(defmethod tool-system/tool-description :get-progress [_]
  (str "Returns overall interview progress including completed Discovery Schemas and current phase, "
       "and the steps that record background tasks (delegate_DS_interview, discuss_with_expert, mzn_run_model with background, "
       "start_surrogate_expert with website_url): each has a status, pending until it completes or fails."))

(defmethod tool-system/tool-schema :get-progress [_]
  {:type "object"
   :properties {:project_id tool-system/project-id-schema}
   :required ["project_id"]})

(defmethod tool-system/validate-inputs :get-progress [_ inputs]
  (tool-system/validate-required-params inputs [:project-id]))

(defmethod tool-system/execute-tool :get-progress
  [_tool-config {:keys [project-id]}]
  (try
    (let [pid (keyword project-id)
          progress (pdb/get-interview-progress pid)
          steps (try (pdb/get-steps pid) (catch Exception _ nil))] ; Steps are supplementary.
      (alog! (str "orch_get_progress " pid))
      (cond-> progress
        (seq steps) (assoc :steps (mapv #(update % :step/timestamp str) steps))))
    (catch Exception e
      (log! :error (str "Error in get-progress: " (.getMessage e)))
      {:error (.getMessage e)})))

;;; Format results methods for orchestrator tools

(defmethod tool-system/format-results :get-next-ds [_ result]
  (cond
    (:error result)
    {:result [(str "Error getting next DS: " (:error result))]
     :error true}

    (:available_ds result)
    {:result [(tool-system/write-json
               {:message-type "orchestration-status"
                :available_ds (:available_ds result)
                :completed_count (:completed_count result)
                :total_available (:total_available result)
                :current_active_ds (:current_active_ds result)
                :current_conversation (:current_conversation result)
                :project_ASCRs (:project_ASCRs result)
                :question_topics (:question_topics result)
                :recommendation_needed (:recommendation_needed result)
                :orchestrator_guide_available (:orchestrator_guide_available result)})]
     :error false}

    :else
    {:result [(tool-system/write-json result)]
     :error false}))

(defmethod tool-system/format-results :start-ds-pursuit [_ result]
  (cond
    (:error result)
    {:result [(str "Error starting DS pursuit: " (:error result))]
     :error true}

    (:ds_id result)
    {:result [(tool-system/write-json
               {:message-type "ds-pursuit-started"
                :ds_id (:ds_id result)
                :interview_objective (:interview_objective result)
                :ds_template (:ds_template result)
                :budget (:budget result)
                :status (:status result)})]
     :error false}

    :else
    {:result [(tool-system/write-json result)]
     :error false}))

(defmethod tool-system/format-results :complete-ds [_ result]
  (cond
    (:error result)
    {:result [(str "Error completing DS: " (:error result))]
     :error true}

    (:success result)
    {:result [(tool-system/write-json
               {:message-type "ds-completed"
                :success (:success result)
                :ds_id (:ds_id result)
                :final_ascr (:final_ascr result)
                :validation_results (:validation_results result)})]
     :error false}

    :else
    {:result [(tool-system/write-json result)]
     :error false}))

(defmethod tool-system/format-results :get-progress [_ result]
  (cond
    (:error result)
    {:result [(str "Error getting progress: " (:error result))]
     :error true}

    ;; Progress result structure varies, so just pass it through as JSON
    :else
    {:result [(tool-system/write-json
               (merge {:message-type "interview-progress"}
                      result))]
     :error false}))

;;; Registration with the MCP server (see sched-tbd.mcp-util/load-components!)
(defstate orch-tools
  :start (mutil/add-tools @mcore/mcp-server-atm tool-types)
  :stop (mutil/remove-tools @mcore/mcp-server-atm tool-types))
