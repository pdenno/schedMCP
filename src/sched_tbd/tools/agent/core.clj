(ns sched-tbd.tools.agent.core
  "MCP tool for dispatching agents to perform analysis tasks.
   How dispatch_agent works: Agents run in-process via LangChain4j's AiServices.
   The model comes from llm/class-spec for the agent's model class; tool specifications are converted from the MCP tool registry.
   When the LLM decides to call a tool, LangChain4j dispatches to a ToolExecutor that calls the same tool-fn the MCP server would.
   It's a synchronous chat loop - you send a prompt, the model may call tools iteratively, and eventually returns a text response.
   Adapted from sched6.tools.agent.agent-core. Each project has its own agent (and so its own chat memory)."
  (:require
   [malli.core :as m]
   [malli.error :as me]
   [malli.json-schema :as mjson]
   [mount.core :refer [defstate]]
   [sched-tbd.agent.agents :as agents]
   [sched-tbd.agent.core :as agent-core]
   [sched-tbd.agent.agent-tools :as agent-tools]
   [sched-tbd.json :as json]
   [sched-tbd.mcp-core :as mcore]
   [sched-tbd.mcp-util :as mutil]
   [sched-tbd.tool-system :as ts]
   [sched-tbd.util :refer [log!]]))


(def tool-types [:dispatch-agent])
(apply ts/ported-tool! tool-types)
;;; ============================== dispatch-agent ==============================

(defmethod ts/tool-description :dispatch-agent [_]
  (str "Dispatch an agent to perform analysis tasks. Available agents:\n"
       "- assignable_agent: General-purpose exploration of the project with read-only tools (db_query, relevant_q_and_a)"))

(def DispatchAgent
  (m/schema
   [:map {:closed true :description "Parameters to the dispatch_agent tool"}
    ts/project-id-entry
    [:agent_id {:description "Which agent to dispatch"}
     ;; A keyword enum: json/mcp-json2clj decodes an enum value to a keyword, so a string enum
     ;; here can never validate -- every dispatch_agent call was rejected.
     [:enum :assignable_agent]]
    [:prompt {:description "The task or question for the agent"} :string]]))

(defmethod ts/tool-schema :dispatch-agent [_]
  (mjson/transform DispatchAgent))

(defmethod ts/validate-inputs :dispatch-agent [_ inputs]
  (let [decoded (m/decode DispatchAgent inputs json/mcp-json2clj)]
    (if (m/validate DispatchAgent decoded)
      {:valid? true}
      {:valid? false :error (str (me/humanize (m/explain DispatchAgent decoded)))})))

(defn- agent-id->config-key
  "The decoded agent_id (:assignable_agent) as the key used in agents/available-agents."
  [agent-id]
  (case agent-id
    :assignable_agent :assignable-agent
    nil))

(defn- build-agent-with-tools
  "Builds an agent configuration, for project pid, with tools attached"
  [agent-id pid]
  (when-let [config-fn (get agents/available-agents agent-id)]
    (let [config (config-fn)
          tools (agent-tools/build-agent-tools (:enable-tools config))]
      (-> config
          (assoc :tools tools)
          (assoc :id (keyword (str (name agent-id) "--" (name pid))))
          (update :system-message str "\n\nYou are working on the project with project_id \"" (name pid)
                  "\". Give that project_id to the tools that take one.")))))

(defmethod ts/execute-tool :dispatch-agent [_ inputs]
  (let [{:keys [project_id agent_id prompt]} (m/decode DispatchAgent inputs json/mcp-json2clj)
        agent_id (some-> agent_id name)]   ; What the caller sent, for messages and results.
    (try
      (let [agent-kw (agent-id->config-key (keyword agent_id))
            _ (log! :info (str "Dispatching agent: " agent_id))
            config (build-agent-with-tools agent-kw (ts/project-pid project_id))
            _ (when-not config
                (throw (ex-info "Unknown agent" {:agent-id agent_id})))
            agent (agent-core/get-or-create-agent config)
            result (agent-core/chat-with-agent agent prompt)]
        (if (:error result)
          {:status "error"
           :agent agent_id
           :message (:result result)}
          {:status "success"
           :agent agent_id
           :response (:result result)}))
      (catch Exception e
        (log! :error (str "Error dispatching agent: " (.getMessage e)))
        {:status "error"
         :agent agent_id
         :message (str "Error: " (.getMessage e))}))))

(defmethod ts/format-results :dispatch-agent [_ result]
  (if (= "error" (:status result))
    {:result [(str "Agent " (:agent result) " error: " (:message result))]
     :error true}
    {:result [(json/write-str
               {:agent (:agent result)
                :response (:response result)})]
     :error false}))

;;; ============================== Tool Registration ==============================
(defstate agent-tools
  :start (mutil/add-tools    @mcore/mcp-server-atm tool-types)
  :stop  (mutil/remove-tools @mcore/mcp-server-atm tool-types))
