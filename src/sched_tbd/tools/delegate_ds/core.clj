(ns sched-tbd.tools.delegate-ds.core
  "The delegate_DS_interview tool, adapted from sched6.tools.delegate-ds.delegate-ds-core.
   An interviewer agent (LangChain4j) conducts a whole DS interview in the background, through the mediation layer
   in sched-tbd.tools.delegate-ds.interview-mediation. It is the alternative to driving the interview step by step
   with the orch_ and iviewr_ tools; both write the same ASCRs and messages.
   Unlike sched6's, it takes project_id, and there are no DPAO (post-Q&A) actions after completion."
  (:require
   [clojure.string :as str]
   [malli.core :as m]
   [malli.error :as me]
   [malli.json-schema :as mjson]
   [mount.core :refer [defstate]]
   [promesa.core :as p]
   [sched-tbd.agent.core :as agent-core]
   [sched-tbd.json :as json]
   [sched-tbd.mcp-core :as mcore]
   [sched-tbd.mcp-util :as mutil]
   [sched-tbd.project-db :as pdb]
   [sched-tbd.system-db :as sdb]
   [sched-tbd.sutil :as sutil]
   [sched-tbd.tool-system :as ts]
   [sched-tbd.tools.delegate-ds.interview-mediation :as imed]
   [sched-tbd.tools.orch.ds-util :as dsu]
   [sched-tbd.util :refer [log!]]))

(def ^:diag diag (atom nil))

(def tool-types [:delegate-DS-interview])
(apply ts/ported-tool! tool-types)

(defmethod ts/tool-name :delegate-DS-interview [_] "delegate_DS_interview")

(defmethod ts/tool-description :delegate-DS-interview [_]
  "Conduct a segment of an interview associated with a Discovery Schema (DS) of your choosing, delegating the whole of it to an interviewer agent.
You select DS incrementally in a path-dependent way (the path depending on how they responded in earlier interview segments with other DS).
The interviewer agent formulates questions, puts them to the surrogate expert or human expert, interprets responses,
and builds up an ASCR until the DS is complete or its budget is exhausted.
This is an alternative to conducting the interview step by step with orch_start_ds_pursuit, iviewr_formulate_question, etc.

The interview runs in the background: the tool returns at once with a step-id. Poll orch_get_progress (or db_query on :step/id):
the step's status goes from pending to completed or failed. Then read the ASCR with db_query or orch_get_progress.

For parametric Discovery Schemas (e.g. :resources/basic-inventory) provide a 'question_topic' naming which instance to work on,
taken from the source property of the DS that names the topics (orch_get_next_ds lists them). For example question_topic=\"forklifts\"
creates the ASCR :resources/basic-inventory--forklifts. For non-parametric DS, omit question_topic.")

(def DSinterview
  (m/schema
   [:map {:closed true :description "Parameters of the delegate_DS_interview tool"}
    ts/project-id-entry
    [:ds_id {:description "the ID of the discovery schema (DS), e.g. process/warm-up"} :keyword]
    [:question_topic {:optional true :description "The parameter of a parametric DS, focusing interviewing on this subject matter."} :string]
    [:force {:optional true :description "If true, start a new interview even if one is already pending for this DS."} :boolean]]))

(defmethod ts/tool-schema :delegate-DS-interview [_]
  (mjson/transform DSinterview))

(defmethod ts/validate-inputs :delegate-DS-interview [_ inputs]
  (let [{:keys [ds_id question_topic] :as decoded} (m/decode DSinterview inputs json/mcp-json2clj)]
    (cond (not (m/validate DSinterview decoded))
          {:valid? false :error (str (me/humanize (m/explain DSinterview decoded)))}

          (not ((sdb/system-DS?) ds_id))
          {:valid? false :error (str "No such DS: " ds_id ". Known DS: " (str/join ", " (sort (sdb/system-DS?))))}

          (and (sdb/DS-parametric? ds_id) (str/blank? question_topic))
          {:valid? false :error "Must provide question_topic with parametric DS."}

          :else {:valid? true})))

(defn- pending-notice
  "Already running — return info about the in-flight interview"
  [pending ds-id question-topic]
  (let [started-at (:step/timestamp pending)
        elapsed-sec (quot (- (.getTime (java.util.Date.)) (.getTime started-at)) 1000)]
    {:status "already-running"
     :ds-id (sutil/kw2str ds-id)
     :started-at (str started-at)
     :pending-for-seconds elapsed-sec
     :step-id (:step/id pending)
     :summary (str "Interview for " (sutil/kw2str ds-id)
                   (when question-topic (str " (" question-topic ")"))
                   " is already running (started " elapsed-sec "s ago). "
                   "Use force=true to start a new one.")}))

(defn build-interview-initial-prompt
  "Build the initial user prompt for the stateful interviewer agent."
  [{:keys [ds-id ascr-map budget-left question-topic]}]
  (let [DS (-> (sdb/get-discovery-schema ds-id) :DS (dissoc :DS-id))
        objective (:interview-objective (sdb/get-DS-instructions ds-id))]
    (str "Begin the interview for DS " (sutil/kw2str ds-id)
         (when question-topic (str " (question-topic: " question-topic ")"))
         ".\n\nInterview objective:\n" objective
         "\n\nDiscovery schema:\n" (sutil/clj2json-pretty DS)
         "\n\nASCR so far:\n" (json/write-str (or ascr-map {}) json/pretty-mapper)
         "\n\nBudget remaining: " (or budget-left 0)
         "\n\nUse say_to_expert to ask the expert questions. When you have extracted information from the expert's response, use submit_scr."
         " Continue until submit_scr returns status 'completed' or 'exhausted'. If the expert responds with a question, answer or clarify as needed before proceeding.")))

(defn run-interview!
  "Run the interview with the stateful interviewer agent and the mediation layer.
   Returns a map with :ascr-map, :conv-history, :completed?, :budget-left."
  [pid ds-id ascr-id question-topic]
  (let [{:ascr/keys [dstruct budget-left]} (pdb/get-ASCR pid ascr-id)
        project-summary (pdb/get-project-summary pid)
        surrogate-agent-instructions (pdb/get-surrogate-agent-instructions pid)
        context {:pid pid :ds-id ds-id :ascr-id ascr-id :question-topic question-topic}
        tools (imed/interviewer-tools context)
        project-name (or (pdb/get-project-name pid) (name pid))
        system-message (cond-> (str (imed/load-interviewer-prompts)
                                    "\n**Project domain:** " project-name
                                    "\n\n**Project framing (the surrogate's anchoring view):**\n"
                                    (or project-summary "(no :project/summary set yet)"))
                         (and surrogate-agent-instructions
                              (not (str/blank? surrogate-agent-instructions)))
                         (str "\n\n**Domain-specific surrogate notes:**\n" surrogate-agent-instructions))
        initial-prompt (build-interview-initial-prompt
                        {:ds-id ds-id
                         :ascr-map dstruct
                         :budget-left budget-left
                         :question-topic question-topic})
        cid (imed/ensure-conversation! pid ascr-id)]
    (log! :info (str "Starting run-interview! for " ds-id " ascr-id=" ascr-id))
    (pdb/put-active-DS-id pid cid ascr-id)
    (let [agent (agent-core/create-agent
                 {:id :interviewer-agent
                  :system-message system-message
                  :tools tools
                  :memory-size 100
                  :model-class :reason})
          result (agent-core/chat-with-agent agent initial-prompt)]
      (if (:error result)
        (do (log! :error (str "Interviewer agent error: " (:result result)))
            (throw (ex-info (str "Interviewer agent error: " (:result result)) {:ds-id ds-id :ascr-id ascr-id})))
        (let [{:ascr/keys [dstruct budget-left]} (pdb/get-ASCR pid ascr-id)
              completed? (boolean (dsu/ds-complete? ds-id (or dstruct {})))]
          {:ascr-map dstruct
           :conv-history (pdb/get-relevant-conversation-ds pid ds-id question-topic)
           :budget-left budget-left
           :completed? completed?})))))

;;; Async pattern: the interview runs in a p/future on the Promesa executor.
;;; The MCP tool returns immediately with :status "submitted"; on completion
;;; (or failure) the step's :step/status moves from :pending to :completed or :failed.
(defmethod ts/execute-tool :delegate-DS-interview
  [_tag inputs]
  (let [{:keys [project_id ds_id question_topic force]} (m/decode DSinterview inputs json/mcp-json2clj)
        pid (ts/project-pid project_id)
        ds-id ds_id
        question-topic (not-empty question_topic)
        pending (when-not force (pdb/find-pending-ds-interview pid ds-id question-topic))]
    (if pending
      (pending-notice pending ds-id question-topic)
      (let [ascr-id (pdb/ascr-id ds-id question-topic)
            _ (when-not (pdb/ASCR-exists? pid ascr-id) (pdb/init-ASCR! pid ds-id question-topic))
            qt-suffix (when question-topic (str " (" question-topic ")"))
            step-id (pdb/add-step! pid {:step/action-type :ds-interview :step/status :pending
                                        :step/action-data (str (cond-> {:ds-id ds-id} question-topic (assoc :question-topic question-topic)))})]
        (log! :info (str "delegate_DS_interview (async) " pid " " ds-id " question-topic=" question-topic " ascr-id=" ascr-id))
        (-> (p/future (run-interview! pid ds-id ascr-id question-topic))
            (p/catch (fn [err]
                       (log! :error (str "delegate-DS-interview background failure for " ds-id ": " (.getMessage err)))
                       (pdb/finish-step! pid step-id :failed
                                         {:ds-id ds-id :question-topic question-topic :error (.getMessage err)})
                       nil))
            (p/then (fn [final-state]
                      (when final-state
                        (pdb/finish-step! pid step-id :completed)
                        (let [{:keys [conv-history budget-left completed?]} final-state]
                          (when completed?
                            (pdb/mark-ASCR-complete! pid ascr-id)
                            (dsu/post-process-ascr! pid ascr-id))
                          (log! :info (str "Async interview " ds-id " done. completed?: "
                                           completed? ", Messages: " (count conv-history)
                                           ", Budget left: " budget-left)))))))
        {:status "submitted"
         :ds-id (sutil/kw2str ds-id)
         :ascr-id (sutil/kw2str ascr-id)
         :question-topic question-topic
         :step-id step-id
         :summary (str "Interview for " (sutil/kw2str ds-id) qt-suffix
                       " is running asynchronously as step " step-id
                       ". Poll orch_get_progress: the step's status goes from pending to "
                       "completed or failed. Then read the ASCR (" (sutil/kw2str ascr-id) ") with orch_get_progress or db_query.")}))))

(defmethod ts/format-results :delegate-DS-interview
  [_ {:keys [status] :as result}]
  (cond
    (= "submitted" status)           {:result [(json/write-str
                                                (select-keys result [:status :ds-id :ascr-id :question-topic
                                                                     :step-id :summary]))]
                                      :error false}

    (= "already-running" status)     {:result [(json/write-str
                                                (select-keys result [:status :ds-id :started-at
                                                                     :pending-for-seconds :step-id :summary]))]
                                      :error false}

    :else                            {:result [(json/write-str result)]
                                      :error false}))

(defstate delegate-DS-tools
  :start (mutil/add-tools    @mcore/mcp-server-atm tool-types)
  :stop  (mutil/remove-tools @mcore/mcp-server-atm tool-types))
