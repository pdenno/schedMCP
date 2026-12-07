(ns sched-tbd.tools.iviewr.core
  "Core interviewer tools for Discovery Schema based interviews
   These tools use LLMs to formulate questions and interpret responses"
  (:require
   [clojure.string :as str]
   [clojure.data.json :as json]
   [mount.core :refer [defstate]]
   [sched-tbd.llm :as llm]
   [sched-tbd.mcp-core :as mcore]
   [sched-tbd.mcp-util :as mutil]
   [sched-tbd.project-db :as pdb]
   [sched-tbd.system-db :as sdb]
   [sched-tbd.tools.orch.ds-util :as dsu]
   [sched-tbd.tool-system :as tool-system]
   [sched-tbd.util :refer [alog! log!]]
   [sched-tbd.ws :as ws]))

;;; Tools are configured by maps {:tool-type <kw>}; the multimethods of sched-tbd.tool-system dispatch on :tool-type.
(def tool-types
  "The interviewer tools, registered by the iviewr-tools defstate below."
  [:formulate-question :interpret-response :get-current-ds :ask-expert])

;;; Formulate Question Tool

(defmethod tool-system/tool-name :formulate-question [_]
  "iviewr_formulate_question")

(defmethod tool-system/tool-description :formulate-question [_]
  "Generate contextually appropriate interview questions based on Discovery Schema and current ASCR.
This tool uses LLM reasoning to create natural questions that gather required information.")

(defmethod tool-system/tool-schema :formulate-question [_]
  {:type "object"
   :properties {:project_id tool-system/project-id-schema
                :conversation_id tool-system/conversation-id-schema
                :ds_id tool-system/ds-id-schema
                :question_topic tool-system/question-topic-schema}
   :required ["project_id" "conversation_id" "ds_id"]})

(defmethod tool-system/validate-inputs :formulate-question [_ inputs]
  (tool-system/validate-required-params inputs [:project-id :conversation-id :ds-id]))

(defmethod tool-system/execute-tool :formulate-question
  [_ {:keys [project-id conversation-id ds-id question-topic]}]
  (let [pid (keyword project-id)
        cid (keyword conversation-id)
        [ds-id ascr-id] (pdb/resolve-ascr-id ds-id question-topic) ; They differ for a parametric DS.
        ds-json (sdb/get-discovery-schema-JSON ds-id)
        ds-full (sdb/get-DS-instructions ds-id)
        ;; Get current ASCR
        {:ascr/keys [dstruct budget-left]} (pdb/get-ASCR pid ascr-id)
        ascr (or dstruct {})] ; dstruct is already a map, not a string
    (alog! (str "iviewr_formulate_question " pid " " cid " " ds-id))

    (if (= ds-full "") ; get-DS-instructions returns empty string when not found
      {:error (str "Discovery Schema not found: " ds-id)}
      (try
        ;; Initialize LLM if needed
        (when-not (seq @llm/agent-prompts)
          (llm/init-llm!))

        ;; Build conversation history in the format expected by the prompt
        (let [conversation (pdb/get-conversation pid cid)
              message-history (mapv (fn [msg]
                                      (cond
                                        (= (:message/from msg) :system)
                                        {:interviewer (:message/content msg)}
                                        (#{:human :surrogate} (:message/from msg))
                                        {:expert (:message/content msg)}
                                        :else nil))
                                    (remove pdb/aside? (:conversation/messages conversation)))
              message-history (remove nil? message-history)

              ;; Parse the DS JSON to get the proper structure
              ds-obj (json/read-str ds-json :key-fn keyword)

              ;; Generate question using the base-iviewr-instructions format
              prompt (llm/ds-question-prompt
                      {:ds ds-obj ; Pass parsed DS object
                       :ascr ascr
                       :message-history message-history
                       :budget-remaining budget-left
                       :interview-objective (-> (:interview-objective ds-full)
                                                (clojure.string/replace #"But remember.*\{\"message-type\".*\"OK\"\}\." "")
                                                (clojure.string/replace #"The correct response.*\"OK\"\}\." "")
                                                str/trim)})
              result (llm/complete-json prompt :model-class :chat)
              ;; Extract question from the expected format
              question-text (get result :question-to-ask (:question result))
              ;; Store the question as a message
              question-mid (pdb/add-msg! {:pid pid
                                          :cid cid
                                          :from :system
                                          :content question-text
                                          :pursuing-DS ascr-id})]
          (log! :info (str "Generated question for " ds-id " in " conversation-id " with mid " question-mid))
          {:question {:id question-mid ; Use the actual message ID
                      :text question-text
                      :ds_id (tool-system/ds-id->str ds-id)
                      :help (or (:help result)
                                "Provide detailed information to help complete the schema")}
           :context {:ds_objective (:interview-objective ds-full) ; Use Clojure data structure
                     :fields_remaining (if ascr
                                         (let [ds-fields (dissoc (:DS ds-full) :DS-id)]
                                           (- (count (keys ds-fields))
                                              (count (keys ascr))))
                                         (let [ds-fields (dissoc (:DS ds-full) :DS-id)]
                                           (count (keys ds-fields))))
                     :ascr_summary (if (empty? ascr)
                                     "No data collected yet"
                                     (str (count ascr) " fields filled"))
                     :budget_remaining budget-left
                     :rationale (:rationale result)
                     :targets (:targets result)}})
        (catch Exception e
          (log! :error (str "LLM error in formulate-question: " (.getMessage e)))
          ;; Fallback to simple question
          (let [fallback-text "Can you tell me more about your process?"
                fallback-mid (pdb/add-msg! {:pid pid
                                            :cid cid
                                            :from :system
                                            :content fallback-text
                                            :pursuing-DS ascr-id})]
            {:question {:id fallback-mid
                        :text fallback-text
                        :ds_id (tool-system/ds-id->str ds-id)
                        :help "Describe the steps involved in your production process"}
             :context {:ds_objective (:interview-objective ds-full)
                       :fields_remaining (let [ds-fields (dissoc (:DS ds-full) :DS-id)]
                                           (count (keys ds-fields)))
                       :error_fallback true}}))))))

;;; Interpret Response Tool

(defmethod tool-system/tool-name :interpret-response [_]
  "iviewr_interpret_response")

(defmethod tool-system/tool-description :interpret-response [_]
  "Interpret a natural language answer into a Schema-Conforming Response (SCR). This tool uses LLM reasoning to extract structured data from conversational responses.")

(defmethod tool-system/tool-schema :interpret-response [_]
  {:type "object"
   :properties {:project_id tool-system/project-id-schema
                :conversation_id tool-system/conversation-id-schema
                :ds_id tool-system/ds-id-schema
                :answer {:type "string"
                         :description "The user's natural language answer"}
                :question_asked {:type "string"
                                 :description "The question that was asked"}
                :question_id {:type "string"
                              :description "The message ID of the question being answered (optional)"}
                :question_topic tool-system/question-topic-schema}
   :required ["project_id" "conversation_id" "ds_id" "answer" "question_asked"]})

(defmethod tool-system/validate-inputs :interpret-response [_ inputs]
  (tool-system/validate-required-params inputs
                                        [:project-id :conversation-id :ds-id
                                         :answer :question-asked]))

(defmethod tool-system/execute-tool :interpret-response
  [_tool-config {:keys [project-id conversation-id ds-id answer question-asked question-id question-topic]}]
  (let [pid (keyword project-id)
        cid (keyword conversation-id)
        [ds-id ascr-id] (pdb/resolve-ascr-id ds-id question-topic) ; They differ for a parametric DS.
        ds-json (sdb/get-discovery-schema-JSON ds-id)
        ds-full (sdb/get-DS-instructions ds-id)]

    (alog! (str "iviewr_interpret_response " pid " " cid " " ds-id))
    (if-not ds-json
      {:error (str "Discovery Schema not found: " ds-id)}
      (try
        ;; Initialize LLM if needed
        (when-not (seq @llm/agent-prompts)
          (llm/init-llm!))

        ;; Get current ASCR
        (let [{:ascr/keys [dstruct budget-left]} (pdb/get-ASCR pid ascr-id)
              ascr (or dstruct {})

              ;; Add the answer message first
              answer-mid (pdb/add-msg! {:pid pid
                                        :cid cid
                                        :from :human
                                        :content answer
                                        :pursuing-DS ascr-id})

              ;; Build conversation history including the new answer
              conversation (pdb/get-conversation pid cid)
              message-history (mapv (fn [msg]
                                      (cond
                                        (= (:message/from msg) :system)
                                        {:interviewer (:message/content msg)}
                                        (#{:human :surrogate} (:message/from msg))
                                        {:expert (:message/content msg)}
                                        :else nil))
                                    (remove pdb/aside? (:conversation/messages conversation)))
              message-history (vec (remove nil? message-history))

              ;; Parse the DS JSON
              ds-obj (json/read-str ds-json :key-fn keyword)

              ;; Use LLM to interpret the answer using base-iviewr-instructions format
              prompt (llm/ds-interpret-prompt {:ds ds-obj
                                               :question question-asked
                                               :answer answer
                                               :message-history message-history
                                               :ascr ascr
                                               :budget-remaining budget-left
                                               :interview-objective (-> (:interview-objective ds-full)
                                                                        (clojure.string/replace #"But remember.*\{\"message-type\".*\"OK\"\}\." "")
                                                                        (clojure.string/replace #"The correct response.*\"OK\"\}\." "")
                                                                        str/trim)})
              result (llm/complete-json prompt :model-class :extract)
              ;; The SCR should be the entire result per the prompt instructions
              ;; Remove any ASCR metadata that might have been included
              scr (dissoc result :iviewr-failure :ascr/budget-left :ascr/id :ascr/dstruct)
              ;; DS adapted from sched6 have a Malli schema; it turns JSON strings into the keywords it calls for.
              scr (dsu/decode-scr ds-id scr)

              ;; Check for failure response
              _ (when (:iviewr-failure result)
                  (throw (ex-info "Interviewer reported failure" {:reason (:iviewr-failure result)})))

              ;; Link answer to question if question-id provided
              _ (when question-id
                  (pdb/update-msg! pid cid answer-mid
                                   {:message/answers-question (if (string? question-id)
                                                                (Long/parseLong question-id)
                                                                question-id)}))
              ;; Store the SCR with the message
              _ (when scr
                  (pdb/put-msg-SCR! pid cid scr))
              ;; Initialize ASCR if needed
              _ (when-not (pdb/ASCR-exists? pid ascr-id)
                  (pdb/init-ASCR! pid ds-id (or (not-empty question-topic) (second (str/split (name ascr-id) #"--" 2)))))
              ;; Update ASCR with new SCR using the pure function
              current-ascr-data (pdb/get-ASCR pid ascr-id)
              current-ascr (or (:ascr/dstruct current-ascr-data) {})
              updated-ascr (dsu/ds-combine ds-id (dsu/strip-annotations scr) current-ascr)
              _ (pdb/put-ASCR! pid ascr-id updated-ascr)
              ;; Reduce budget
              _ (pdb/reduce-questioning-budget! pid ascr-id)
              ;; Check if DS is complete using the pure function
              complete? (dsu/ds-complete? ds-id updated-ascr)]

          ;; Only mark complete if actually complete
          (when complete?
            (pdb/mark-ASCR-complete! pid ascr-id)
            (dsu/post-process-ascr! pid ascr-id))

          ;; Return comprehensive response
          {:scr (merge {:answered-at (java.util.Date.)
                        :question question-asked
                        :raw-answer answer
                        :DS scr}
                       scr)
           :message_id answer-mid
           :ascr_updated true
           :ds_complete complete?
           :budget_remaining (pdb/get-questioning-budget-left! pid ascr-id)})

        (catch Exception e
          (log! :error (str "Error in interpret-response: " (.getMessage e)))
          {:error (str "Failed to interpret response: " (.getMessage e))})))))

#_(try
     ;; Update pursuit status if complete
    (when complete? ; <=================================
      (d/transact conn [{:db/id pursuit-eid
                         :pursuit/status :complete
                         :pursuit/completed-at (java.util.Date.)}])
      (log! :info (str "DS " ds-id " marked complete")))

     ;; Return comprehensive result ; <================================= Whole completeness thing!
    {:scr (merge {:answered-at (java.util.Date.)
                  :question question-asked
                  :raw-answer answer}
                 SCR)
     :confidence (or (:confidence result) 0.8)
     :ambiguities (or (:ambiguities result) [])
     :follow_up (:follow_up result)
     :commit-notes (str "Extracted: " (keys SCR))
     :updated_ascr updated-ascr
     :ds_complete complete?
     :completeness (if complete?
                     1.0
                     (/ (count (keys updated-ascr))
                        (count (keys (:DS ds)))))}
    (catch Exception e
      (log! :error (str "Error in interpret-response: " (.getMessage e)))
       ;; Still try to store raw answer
      (try
        (let [conn (connect-atm pid)
              message-id (keyword (str "msg-" (System/currentTimeMillis)))
              message-data {:message/id message-id
                            :message/conversation cid
                            :message/type :answer
                            :message/from :user

                            :message/content answer
                            :message/timestamp (java.util.Date.)}]
          (d/transact conn [message-data]))
        (catch Exception e2
          (log! :error (str "Failed to store fallback message: " (.getMessage e2)))))
       ;; Return error response
      {:scr {:answered-at (java.util.Date.)
             :question question-asked
             :raw-answer answer
             :extraction-failed true}
       :confidence 0.0
       :ambiguities ["Could not extract structured data"]
       :commit-notes "LLM extraction failed - storing raw answer only"}))

;;; Get Current DS Tool

(defmethod tool-system/tool-name :get-current-ds [_]
  "sys_get_current_ds")

(defmethod tool-system/tool-description :get-current-ds [_]
  "Get the current Discovery Schema template and ASCR (Aggregated Schema-Conforming Response) for an active DS pursuit.")

(defmethod tool-system/tool-schema :get-current-ds [_]
  {:type "object"
   :properties {:project_id tool-system/project-id-schema
                :conversation_id tool-system/conversation-id-schema}
   :required ["project_id" "conversation_id"]})

(defmethod tool-system/validate-inputs :get-current-ds [_ inputs]
  (tool-system/validate-required-params inputs [:project-id :conversation-id]))

(defmethod tool-system/execute-tool :get-current-ds
  [_tool-config {:keys [project-id conversation-id]}]
  (let [pid (keyword project-id)
        cid (keyword conversation-id)
        ds-id (pdb/get-active-DS-id pid cid)
        {:ascr/keys [completed? dstruct] :as ascr} (pdb/get-ASCR pid ds-id)]
    (alog! (str "sys_get_current_ds " pid " " cid " " ds-id))
    (if-not ds-id
      {:error "No active DS pursuit found"}
      {:ds_id (tool-system/ds-id->str ds-id)
       :ds_template (:ds dstruct)
       :interview_objective (:interview-objective dstruct)
       :current_ascr ascr
       :pursuit_status (if completed? :completed :incomplete)})))

;;; Format results methods for interviewer tools

(defmethod tool-system/format-results :formulate-question [_ result]
  (cond
    (:error result)
    {:result [(str "Error formulating question: " (:error result))]
     :error true}

    (:question result)
    {:result [(tool-system/write-json
               {:message-type "question-generated"
                :question (:question result)
                :context (:context result)})]
     :error false}

    :else
    {:result [(tool-system/write-json result)]
     :error false}))

(defmethod tool-system/format-results :interpret-response [_ result]
  (cond
    (:error result)
    {:result [(str "Error interpreting response: " (:error result))]
     :error true}

    (:scr result)
    {:result [(tool-system/write-json
               {:message-type "response-interpreted"
                :scr (:scr result)
                :message_id (:message_id result)
                :ascr_updated (:ascr_updated result)
                :ds_complete (:ds_complete result)
                :budget_remaining (:budget_remaining result)})]
     :error false}

    :else
    {:result [(tool-system/write-json result)]
     :error false}))

(defmethod tool-system/format-results :get-current-ds [_ result]
  (cond
    (:error result)
    {:result [(str "Error getting current DS: " (:error result))]
     :error true}

    (:ds_id result)
    {:result [(tool-system/write-json
               {:message-type "current-ds-status"
                :ds_id (:ds_id result)
                :ds_template (:ds_template result)
                :interview_objective (:interview_objective result)
                :current_ascr (:current_ascr result)
                :pursuit_status (:pursuit_status result)})]
     :error false}

    :else
    {:result [(tool-system/write-json result)]
     :error false}))

;;; Ask Expert Tool -- puts a question to the human expert in the expert panel (/panel/) and waits for the answer.

(defmethod tool-system/tool-name :ask-expert [_]
  "iviewr_ask_expert")

(defmethod tool-system/tool-description :ask-expert [_]
  (str "Put a question to the human expert, who answers in the schedTBD expert panel (/panel/?pid=<project_id>), "
       "and wait for their answer. Use it for projects with a human expert, in place of sur_answer: pass the question "
       "text from iviewr_formulate_question, then pass the answer to iviewr_interpret_response. "
       "Fails if the project's panel isn't open, if the expert ends the interview, or if no answer comes within two hours."))

(defmethod tool-system/tool-schema :ask-expert [_]
  {:type "object"
   :properties {:project_id tool-system/project-id-schema
                :question {:type "string"
                           :description "The question to ask, typically the question text from iviewr_formulate_question"}}
   :required ["project_id" "question"]})

(defmethod tool-system/validate-inputs :ask-expert [_ inputs]
  (tool-system/validate-required-params inputs [:project-id :question]))

(defmethod tool-system/execute-tool :ask-expert
  [_tool-config {:keys [project-id question]}]
  (let [pid (keyword project-id)]
    (try
      {:answer (:text (ws/ask-expert! (name pid) question))}
      (catch Exception e
        {:error (or (ex-message e) (str e))}))))

(defmethod tool-system/format-results :ask-expert [_ result]
  (if (:error result)
    {:result [(str "The expert did not answer: " (:error result))] :error true}
    {:result [(tool-system/write-json {:answer (:answer result)})] :error false}))

;;; Registration with the MCP server (see sched-tbd.mcp-util/load-components!)
(defstate iviewr-tools
  :start (mutil/add-tools @mcore/mcp-server-atm tool-types)
  :stop (mutil/remove-tools @mcore/mcp-server-atm tool-types))
