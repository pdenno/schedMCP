(ns sched-tbd.tools.discuss.tech-savvy-agent
  "Tech-savvy reviewer agent that evaluates DPO solutions against requirements.
   Produces {:to_my_colleague str :to_the_developers str} for enriching surrogate prompts.
   Adapted from sched6.tools.discuss.tech-savvy-agent; reviews a DPO alone (there are no DPAOs)."
  (:require
   [clojure.edn :as edn]
   [clojure.java.io :as io]
   [clojure.pprint :refer [cl-format]]
   [sched-tbd.agent.core :as agent-core]
   [sched-tbd.json :as json]
   [sched-tbd.project-db :as pdb]
   [sched-tbd.sutil :as sutil]
   [sched-tbd.tools.inspect.core :as inspect]
   [sched-tbd.util :refer [log!]]))

(defn load-reviewer-prompt
  "Load the tech-savvy reviewer prompt from resources."
  []
  (if-let [r (let [f (io/file "resources/agents/tech-savvy-reviewer.md")] (when (.exists f) f))]
    (slurp r)
    (do (log! :warn "Reviewer prompt not found: agents/tech-savvy-reviewer.md")
        "")))

(defn clean-query-result
  "Clean query result for display, same as db_core."
  [result]
  (cond
    (nil? result) "No results."
    (string? result) result
    :else (pr-str result)))

;;; ==================== Wrapped Tools for Reviewer Agent ====================
(def inspect-project-schema
  {:type :object
   :description "Inspect project structure: completed ASCRs, DPOs, SASTs, question topics, steps."
   :properties {}
   :required []})

(def db-query-schema
  {:type :object
   :description "Query project or system DB using Datalog. Use pull syntax for full entities."
   :properties {:db_type {:type :string :description "Either 'project' or 'system'"}
                :query_string {:type :string :description "Datalog query string"}}
   :required [:db_type :query_string]})

(def relevant-q-and-a-schema
  {:type :object
   :description "Search past conversations for Q&A pairs relevant to a topic."
   :properties {:query_text {:type :string :description "Search phrase to find related Q&A"}
                :max_pairs {:type :integer :description "Max pairs to return (default 8)"}}
   :required [:query_text]})

(defn reviewer-tools
  "Build tool registration maps for the reviewer agent (read-only tools on project pid)."
  [pid]
  [{:name "inspect_project"
    :description "Inspect project structure: completed ASCRs, DPOs, SASTs, question topics, steps."
    :schema inspect-project-schema
    :tool-fn (fn [_ _args callback]
               (try
                 (let [result (inspect/inspect-project pid)]
                   (callback (json/write-str result json/pretty-mapper) false))
                 (catch Exception e
                   (callback (str "Error: " (.getMessage e)) true))))}

   {:name "db_query"
    :description "Query project or system DB using Datalog. Use pull syntax for full entities."
    :schema db-query-schema
    :tool-fn (fn [_ args callback]
               (try
                 (let [db-type (keyword (or (:db_type args) (get args "db_type") "project"))
                       query-str (or (:query_string args) (get args "query_string"))
                       query (edn/read-string query-str)
                       id (if (= :system db-type) :system pid)]
                   (callback (-> (sutil/query-db id query)
                                 clean-query-result)
                             false))
                 (catch Exception e
                   (callback (str "Error: " (.getMessage e)) true))))}

   {:name "relevant_q_and_a"
    :description "Search past conversations for Q&A pairs relevant to a topic."
    :schema relevant-q-and-a-schema
    :tool-fn (fn [_ args callback]
               (try
                 (let [query-text (or (:query_text args) (get args "query_text") "")
                       max-pairs (or (:max_pairs args) (get args "max_pairs") 8)
                       qa-pairs (pdb/get-relevant-conversation pid query-text)
                       limited (take max-pairs qa-pairs)
                       formatted (mapv (fn [{:keys [question answer]}]
                                         {:question (some-> question :message/content (or ""))
                                          :answer   (some-> answer :message/content (or ""))})
                                       limited)]
                   (pdb/put-log! pid (cl-format nil "Tech-savvy asks for relevant discussion: ~%query: ~A~%response:~%~{~A~^~%~}"
                                                query-text
                                                (map #(let [{:keys [question answer]} %]
                                                        {:question (:message/id question)
                                                         :answer   (:message/id answer)}) limited)))
                   (callback (json/write-str formatted json/pretty-mapper) false))
                 (catch Exception e
                   (callback (str "Error: " (.getMessage e)) true))))}])

(defn build-reviewer-prompt
  "Build the initial prompt for the reviewer agent, providing context about the DPO to review."
  [dpo-id]
  (str "You are reviewing DPO " dpo-id ".\n"
       "Use your tools (inspect_project, db_query, relevant_q_and_a) to study the project.\n\n"
       "Start by calling inspect_project to get an overview.\n"
       "Then use db_query to retrieve the specific DPO:\n"
       "  db_query({db_type: 'project', query_string: '[:find (pull ?eid [* {:DPO/solution [*]}]) . :where [?eid :DPO/id " dpo-id "]]'})\n\n"
       "IMPORTANT - Solution History: Check if there are prior solution versions for this DPO.\n"
       "Run this query to find ALL solutions (current and previous) for DPO " dpo-id ":\n"
       "  db_query({db_type: 'project', query_string: '[:find [(pull ?eid [*]) ...] :where [?eid :solution/referring-dpo " dpo-id "]]'})\n"
       "The solution with the HIGHEST :solution/id is the current version being reviewed.\n"
       "Earlier solutions (lower IDs) are previous iterations the orchestrator already submitted.\n"
       "If prior solutions exist, focus your review on WHAT CHANGED between the previous and current versions.\n"
       "Do NOT re-raise issues that were already addressed in the current version.\n\n"
       "Also study the scheduling-action-types ASCR if available, challenges ASCRs, and relevant Q&A.\n\n"
       "When you have formed your opinion, respond with a JSON object containing these fields:\n"
       "  {\"to_my_colleague\": \"...\", \"to_the_developers\": \"...\", \"findings\": [ ... ]}\n\n"
       "to_my_colleague: Written for the production manager in terms they understand.\n"
       "to_the_developers: Written for the developers, referencing ASCRs, CONOPS/SAST, MiniZinc, etc.\n"
       "findings: the CONOPS/SAST hygiene audit described in your instructions, as a list (possibly empty) of\n"
       "  {\"action\": \"add\"|\"modify\", \"SAST_id\": n, \"sentence\": \"...\", \"type\": \"primary\"|\"recourse\",\n"
       "   \"processing_stage\": \"...\", \"status\": \"...\", \"rationale\": \"...\"}. Recommendations only; the orchestrator enacts.\n\n"
       "Limit your comments to three or fewer points about fit-to-purpose and mismatch.\n"
       "If reviewing a revised solution, acknowledge what was fixed and focus on remaining gaps."))

(defn run-reviewer
  "Run the tech-savvy reviewer agent. Returns {:to_my_colleague str :to_the_developers str} plus
   :findings (a vector of recommended SAST changes, raw agent maps) when the reviewer's hygiene audit found any."
  [pid dpo-id]
  (log! :info (str "Starting tech-savvy reviewer for DPO " dpo-id))
  (let [system-message (load-reviewer-prompt)
        tools (reviewer-tools pid)
        agent (agent-core/create-agent
               {:id :tech-savvy-reviewer
                :system-message system-message
                :tools tools
                :memory-size 100
                :model-class :reason})
        initial-prompt (build-reviewer-prompt dpo-id)
        result (agent-core/chat-with-agent agent initial-prompt)]
    (pdb/put-log! pid (str "tech-savvy-reviewer responds: " (:result result)))
    (if (:error result)
      (do (log! :error (str "Reviewer agent error: " (:result result)))
          {:to_my_colleague "The reviewer was unable to complete the analysis."
           :to_the_developers (str "Reviewer agent error: " (:result result))})
      (let [response (:result result)]
        (log! :info (str "Reviewer response: " (sutil/elide response 200)))
        ;; Try to parse JSON from response
        (try
          (let [parsed (json/read-str response :key-fn keyword)
                findings (when (sequential? (:findings parsed)) (vec (:findings parsed)))]
            (cond-> (if (and (:to_my_colleague parsed) (:to_the_developers parsed))
                      (select-keys parsed [:to_my_colleague :to_the_developers])
                      {:to_my_colleague (or (:to_my_colleague parsed) response)
                       :to_the_developers (or (:to_the_developers parsed) response)})
              (seq findings) (assoc :findings findings)))
          (catch Exception _
            {:to_my_colleague response
             :to_the_developers response}))))))
