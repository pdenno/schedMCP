(ns sched-tbd.tools.discuss.core
  "Tools for discussion with the experts: one-shot Q&A and multi-turn solution discussion (discuss_with_expert).
   Adapted from sched6.tools.discuss.discuss-core. Messages go into the project's active conversation."
  (:require
   [clojure.string :as str]
   [malli.core :as m]
   [malli.error :as me]
   [malli.json-schema :as mjson]
   [mount.core :refer [defstate]]
   [promesa.core :as p]
   [sched-tbd.json :as json]
   [sched-tbd.mcp-core :as mcore]
   [sched-tbd.mcp-util :as mutil]
   [sched-tbd.project-db :as pdb]
   [sched-tbd.tool-system :as ts]
   [sched-tbd.tools.discuss.surrogate-agent :as sur-agent]
   [sched-tbd.tools.discuss.tech-savvy-agent :as savvy]
   [sched-tbd.tools.discuss.discussion-agent :as dagent]
   [sched-tbd.util :as util :refer [log!]]))

(def tool-types [:discuss-with-expert])
(apply ts/ported-tool! tool-types)

(defn truncate-message
  "Truncate message content if too long.

   Phase 1 MVP: Simple truncation at 500 chars with logging.
   Phase 2 will add smart table handling.
   Parameters:
   - content: Message content string
   - max-length: Maximum length (default 500)
   Returns: Truncated string with '...' suffix if truncated"
  ([content] (truncate-message content 500))
  ([content max-length]
   (if (> (count content) max-length)
     (do
       (log! :debug (str "Truncating message from " (count content)
                         " to " max-length " chars"))
       (str (subs content 0 max-length) "..."))
     content)))

(defn curate-context
  "Curate conversation context using adaptive strategy.
   Strategy:
   - If < 6 messages in the project: return all chronologically
   - If >= 6 messages: recent + semantic search over all messages
   Parameters:
   - pid: Project ID
   - question: Current question text (for semantic search)
   - options: Optional map with:
     :min-similarity (default 0.5)
     :top-n (default 6)
   Returns: Vector of message maps"
  ([pid question] (curate-context pid question {}))
  ([pid question {:keys [min-similarity top-n]
                  :or {min-similarity 0.5
                       top-n 6}}]
   (let [msgs (remove pdb/aside? (pdb/get-all-messages pid))
         n (count msgs)]

     (if (< n 6)
       ;; Strategy 1: Return all messages chronologically
       (do
         (log! :info (str "Using all " n " messages chronologically"))
         (vec (sort-by :message/id msgs)))

       ;; Strategy 2: Recent + semantic search
       (let [recent-count (min 3 (max 2 (quot n 3)))
             recent-msgs (vec (take-last recent-count (sort-by :message/id msgs)))

             ;; Search all messages for semantic matches
             similar-msgs (pdb/find-similar-messages
                           pid
                           question
                           {:top-n top-n
                            :min-similarity min-similarity})

             ;; Combine, removing duplicates
             recent-ids (set (map :message/id recent-msgs))
             semantic-only (remove #(recent-ids (:message/id %)) similar-msgs)

             ;; Take enough semantic to reach target
             remaining (- top-n (count recent-msgs))
             combined (concat recent-msgs (take remaining semantic-only))]

         (log! :info (str "Curated context: " (count recent-msgs) " recent + "
                          (count (take remaining semantic-only)) " semantic matches"))
         (vec combined))))))

(defn format-conversation-history
  "Format messages for LLM consumption, chronologically with role clarity.

   Parameters:
   - messages: Vector of message maps

   Returns: Formatted string for prompt"
  [messages]
  (if (empty? messages)
    ""
    (str "## Conversation History\n\n"
         (str/join "\n"
                   (for [msg (sort-by :message/id messages)]
                     (let [role (if (#{:surrogate :human} (:message/from msg)) "Expert" "Interviewer")]
                       (str "[#" (:message/id msg) " - " role "]: " (truncate-message (:message/content msg))))))
         "\n\n## Current Question\n")))

;;; ==================== One-shot Q&A (purpose: :general) ====================
(defn discuss-with-expert-general
  "Engage the expert (surrogate or human) in a simple one-shot Q&A on any question.
   Returns: Map with :expert-response, :question-id, :response-id, :context-used"
  [pid question conversation-history]
  (let [history (if (seq conversation-history)
                  (do
                    (log! :info "Using provided conversation history")
                    conversation-history)
                  (do
                    (log! :info "Auto-curating context using embeddings")
                    (curate-context pid question)))
        context-str (format-conversation-history history)
        _ (log! :info (str "Interviewer asks with context:\n" context-str "\n" question))
        response (sur-agent/expert-answer pid question)
        _ (when (:error response) (throw (ex-info (:error response) {})))
        _ (log! :info (str "Expert responds: " (:response response)))
        cid (pdb/get-active-cid pid)
        question-id (pdb/add-msg! {:pid pid
                                   :cid cid
                                   :from :system
                                   :content question})
        response-id (pdb/add-msg! {:pid pid
                                   :cid cid
                                   :from (:from response)
                                   :content (str (:response response))
                                   :answers-question question-id})]
    {:expert-response (:response response)
     :question-id question-id
     :response-id response-id
     :context-used (count history)}))

;;; ==================== Solution Discussion (purpose: :discuss-solution) ====================
(defn run-reviewer-and-discussion!
  "Run tech-savvy reviewer then multi-turn discussion. Returns the combined result map."
  [pid question dpo-id]
  (log! :info (str "Background: Starting reviewer for DPO " dpo-id))
  (let [reviewer-output (savvy/run-reviewer pid dpo-id)]
    (pdb/put-DPO-reviewer-output! pid dpo-id (dissoc reviewer-output :findings))
    (pdb/put-DPO-sast-suggestions! pid dpo-id :reviewer (:findings reviewer-output))
    (log! :info (str "Background: Reviewer completed for DPO " dpo-id
                     (when-let [f (seq (:findings reviewer-output))] (str " with " (count f) " SAST finding(s)"))))
    (log! :info (str "Background: Starting discussion for DPO " dpo-id))
    (let [context-fn (fn [p text] (format-conversation-history (curate-context p text)))
          discussion-result (dagent/run-discussion pid question dpo-id reviewer-output context-fn)]
      (pdb/put-DPO-sast-suggestions! pid dpo-id :discussion (:sast_suggestions discussion-result))
      (log! :info (str "Background: Discussion completed for DPO " dpo-id
                       " verdict=" (:expert_verdict discussion-result)
                       " exchanges=" (:exchanges discussion-result)))
      (assoc discussion-result :sast-suggestions (+ (count (:findings reviewer-output))
                                                    (count (:sast_suggestions discussion-result)))))))

(defn discuss-solution
  "Handle :discuss-solution purpose. Uses the p/future + DB + pending-step pattern.
   Launches reviewer + discussion in background, returns immediately."
  [pid question dpo-id]
  (let [step-id (pdb/add-step! pid {:step/action-type :discuss-solution :step/status :pending
                                    :step/action-data (str {:DPO-id dpo-id})})]
    (-> (p/future (run-reviewer-and-discussion! pid question dpo-id))
        (p/catch (fn [err]
                   (log! :error (str "Background discussion error for DPO " dpo-id ": " (.getMessage err)))
                   (pdb/finish-step! pid step-id :failed {:DPO-id dpo-id :error (.getMessage err)})
                   nil))
        (p/then (fn [result]
                  (when result
                    (pdb/finish-step! pid step-id :completed
                                      (cond-> {:DPO-id dpo-id
                                               :verdict (:expert_verdict result)
                                               :exchanges (:exchanges result)}
                                        (pos? (:sast-suggestions result 0))
                                        (assoc :sast-suggestions (:sast-suggestions result)
                                               :note "SAST suggestions await you on the DPO (:DPO/sast-suggestion); enact them with edit_SAST")))))))
    {:status :submitted
     :dpo-id dpo-id
     :step-id step-id
     :message (str "Tech-savvy reviewer and expert discussion initiated for DPO " dpo-id
                   " as step " step-id ". Poll orch_get_progress: the step's status goes"
                   " from pending to completed or failed. The result is on the DPO (:DPO/reviewer-output) and in the messages.")}))

;;; ==================== MCP Tool =======================================================================
(defmethod ts/tool-description :discuss-with-expert [_]
  "Engage surrogate expert in synthesis discussion about design decisions and tradeoffs.

   This tool enables hypothesis-driven synthesis planning by allowing the MCP LLM
   to discuss solution approaches with the domain expert. Discussions are stored with the
   project's messages for audit trail.

   With dpo_id, it runs a background solution discussion (tech-savvy reviewer, then a
   multi-turn exchange with the expert) and returns a step-id at once; poll orch_get_progress
   until that step leaves pending.

   Use this tool to:
   - Validate bottleneck identification from evidence
   - Explore design tradeoffs
   - Test solution approach hypotheses
   - Uncover hidden constraints
   - Get expert input on phasing decisions

   \u26a0\ufe0f CRITICAL - Question Formulation \u26a0\ufe0f

   The expert is a MANUFACTURING DOMAIN EXPERT, NOT a system expert.
   They have NO KNOWLEDGE of our internal system architecture or terminology.

   NEVER use these terms when talking to the expert:
   - ASCRs, SCRs, Discovery Schemas, DS
   - \"Resources ASCR\", \"Process ASCR\", \"Data ASCR\"
   - \"Evidence from the ASCR\"
   - \"Interview data\", \"Discovery Schema\"
   - Nor any other system-internal terminology

   ALWAYS phrase questions naturally:
   - Use domain language (presses, molds, changeovers, batches, etc.)
   - Reference information from \"our previous conversations\" or \"you mentioned\"
   - Ask as if continuing a natural discussion about their manufacturing challenges

   \u2705 Good Examples:
   'You mentioned press changeovers take 30-40 minutes. Would scheduling the press
    carefully to minimize mold changes be a good approach to your biggest challenge?'

   'In our earlier discussion, you said finishing is sometimes a bottleneck. How often
    does that happen compared to press delays?'

   \u274c Bad Examples (NEVER do this):
   'I analyzed the ASCRs and found evidence in the resources ASCR that presses...'
   'Based on the process Discovery Schema, I see that...'
   'The interview data shows that changeover times...'

   Frame questions as continuing a natural conversation about their manufacturing operations.")

(def DiscussWithExpert
  (m/schema
   [:map {:closed true :description "Parameters to the discuss_with_expert tool"}
    ts/project-id-entry
    [:question {:description "Question or hypothesis to discuss with expert"} :string]
    [:conversation_history {:optional true :description "Recent conversation messages for context (optional)"}
     [:vector :map]]
    [:dpo_id {:optional true :description "DPO ID if discussing a specific solution (used for step tracking)"}
     :int]]))

(defmethod ts/tool-schema :discuss-with-expert [_]
  (mjson/transform DiscussWithExpert))

(defmethod ts/validate-inputs :discuss-with-expert [_ inputs]
  (let [decoded (m/decode DiscussWithExpert inputs json/mcp-json2clj)]
    (if (m/validate DiscussWithExpert decoded)
      {:valid? true}
      {:valid? false :error (str (me/humanize (m/explain DiscussWithExpert decoded)))})))

(defmethod ts/execute-tool :discuss-with-expert [_ inputs]
  (let [{:keys [project_id question conversation_history dpo_id]} (m/decode DiscussWithExpert inputs json/mcp-json2clj)]
    (try
      (let [pid (ts/project-pid project_id)
            solution-discussion? (and dpo_id (pdb/get-DPO pid dpo_id))
            result (if solution-discussion?
                     (discuss-solution pid question dpo_id)
                     (discuss-with-expert-general pid question conversation_history))]
        ;; Solution discussions add their own step in the background future
        (when-not solution-discussion?
          (pdb/add-step! pid #:step{:action-type :discuss-solution
                                    :action-data (str {:question (subs question 0 (min 100 (count question)))})}))
        (log! :info (str "discuss_with_expert completed for " pid
                         (when solution-discussion? (str " (solution discussion, DPO " dpo_id ")"))))
        result)
      (catch Exception e
        (log! :error (str "Error in discuss_with_expert: " (.getMessage e)))
        {:error (.getMessage e)}))))

(defmethod ts/format-results :discuss-with-expert [_ result]
  (cond
    (:error result)
    {:result [(str "Error in expert discussion: " (:error result))]
     :error true}

    (= :submitted (:status result))
    {:result [(str (:message result))]
     :error false}

    ;; Completed solution discussion (returned from promise)
    (:expert-verdict result)
    {:result [(str "Expert Solution Discussion Completed\n\n"
                   "Expert Verdict: " (:expert-verdict result) "\n\n"
                   "Expert Assessment:\n" (:expert-response result) "\n\n"
                   "Tech-Savvy Colleague's Comments to Developers:\n" (:to-the-developers result) "\n\n"
                   "Exchanges: " (:exchanges result)
                   (when (:reviewer-ran? result) "\n(Tech-savvy reviewer analysis was included)"))]
     :error false}

    ;; One-shot general discussion
    :else
    {:result [(str "Expert Discussion Completed\n\n"
                   "Expert Response:\n"
                   (:expert-response result) "\n\n"
                   "Audit Trail:\n"
                   "- Question stored as message " (:question-id result) "\n"
                   "- Response stored as message " (:response-id result))]
     :error false}))

(defstate discuss-tools
  :start (mutil/add-tools    @mcore/mcp-server-atm tool-types)
  :stop  (mutil/remove-tools @mcore/mcp-server-atm tool-types))
