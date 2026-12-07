(ns sched-tbd.agent.core
  "Core agent functionality - creation and chat.
   Adapted from clojure-mcp general-agent."
  (:require
   [clojure.string :as str]
   [sched-tbd.mcp-util :as mutil]
   [sched-tbd.agent.langchain :as lc]
   [sched-tbd.util :refer [log!]])
  (:import
   [dev.langchain4j.data.message UserMessage TextContent]))

(def default-memory-size 100)

(defn load-context-resources
  "The text of the named MCP resources (e.g. \"PROJECT_SUMMARY.md\"), for an agent's context."
  [resource-names]
  (vec (for [r resource-names]
         (str "========= " r " ======\n\n\n" (mutil/get-resource-text r)))))

(defn create-agent
  "Creates an agent from a configuration map.

   Config keys:
   - :id - Agent identifier (keyword)
   - :system-message - System prompt string
   - :tools - Vector of tool registration maps (optional)
   - :context-resources - Vector of MCP resource names for context (optional)
   - :memory-size - Memory window size (default 100, nil/false for stateless)
   - :model-class - Model class from llm.clj (:reason, :mini, etc.)

   Returns an agent map with :service, :memory, :stateless?, etc."
  [{:keys [id system-message tools context-resources memory-size]
    :or {memory-size default-memory-size}}]
  (when-not system-message
    (throw (ex-info "System message is required" {:agent-id id})))

  (let [context (when (seq context-resources) (load-context-resources context-resources))
        stateless? (or (nil? memory-size) (false? memory-size) (< memory-size 10))
        actual-memory-size (if stateless? 100 memory-size)
        memory (lc/create-memory actual-memory-size)

        ;; Initialize memory with context for stateful agents
        _ (when (and context (not stateless?))
            (.add memory
                  (UserMessage.
                   (vec (for [c context] (TextContent/from c))))))

        ;; Create model
        model (lc/create-model-for-agent id)

        ;; Create service
        service (lc/create-service
                 {:model model
                  :memory memory
                  :tools (or tools [])
                  :system-message system-message})]

    (log! :info (str "Created agent '" (name id) "' with "
                     (count tools) " tools, "
                     (if stateless? "stateless" (str "memory-size=" actual-memory-size))))

    {:id id
     :service service
     :memory memory
     :model model
     :tools tools
     :system-message system-message
     :context context
     :stateless? stateless?
     :memory-size actual-memory-size}))

;;; ===================== Agent Chat =====================
(defn initialize-memory-with-context!
  "Initializes memory with context strings"
  [memory context]
  (when (seq context)
    (.add memory
          (UserMessage.
           (vec (for [c context] (TextContent/from c))))))
  memory)

(defn chat-with-agent
  "Sends a message to an agent and returns the response.

   For stateless agents, clears memory and re-adds context before each chat.

   Returns: {:result \"response\" :error false} or {:result \"error msg\" :error true}"
  [agent prompt]
  (if (clojure.string/blank? prompt)
    {:result "Error: Cannot process empty prompt" :error true}
    (try
      ;; Clear and reinitialize memory for stateless agents
      (when (:stateless? agent)
        (.clear (:memory agent))
        (when (:context agent)
          (initialize-memory-with-context! (:memory agent) (:context agent))))

      (let [result (.chat (:service agent) prompt)]
        (if (nil? result)
          (do (log! :warn (str "Agent " (name (:id agent)) " returned nil from .chat"))
              {:result "" :error false})
          (do (log! :debug (str "Agent " (name (:id agent)) " responded: "
                                (subs result 0 (min 100 (count result))) "..."))
              {:result result :error false})))

      (catch Exception e
        ;; The message alone can be empty (it was, for a failed call to the model endpoint), so say what was thrown and why.
        (let [msg (str (.getName (class e)) ": " (.getMessage e)
                       (when-let [cause (.getCause e)] (str " (cause: " cause ")")))]
          (log! :error (str "Error during agent chat: " msg))
          {:result (str "Error: " msg) :error true})))))

;;; ===================== Agent Cache =====================
(def agent-cache (atom {}))

(defn get-or-create-agent
  "Gets a cached agent or creates a new one from config"
  [agent-config]
  (let [agent-id (:id agent-config)]
    (or (get @agent-cache agent-id)
        (let [new-agent (create-agent agent-config)]
          (swap! agent-cache assoc agent-id new-agent)
          new-agent))))

(defn ^:diag clear-agent-cache!
  "Clears the agent cache"
  []
  (reset! agent-cache {}))
