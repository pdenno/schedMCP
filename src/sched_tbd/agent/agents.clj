(ns sched-tbd.agent.agents
  "Agent configurations for dispatch_agent. Adapted from sched6.agent.agents (without second_opinion, which
   recommends DPAOs, and which schedTBD does not have)."
  (:require
   [clojure.java.io :as io]
   [sched-tbd.util :refer [log!]]))

(defn load-system-prompt
  "Loads a system prompt from resources/agents/<agent-name>.md"
  [agent-name]
  (let [f (io/file (str "resources/agents/" agent-name ".md"))]
    (if (.exists f)
      (slurp f)
      (do (log! :warn (str "System prompt not found: " f))
          "You are a helpful agent for scheduling analysis."))))

(defn assignable-agent-config
  "Configuration for the assignable agent - general-purpose exploration"
  []
  {:id :assignable-agent
   :name "assignable_agent"
   :description (str "General-purpose agent with read-only tools for exploration and analysis. "
                     "Use when searching for information or analyzing project state.")
   :system-message (load-system-prompt "assignable_agent")
   :enable-tools [:db-query :relevant-q-and-a]
   :model-class :mini
   :memory-size 100})

(def available-agents
  "Map of agent ID to config function."
  {:assignable-agent assignable-agent-config})

(defn get-agent-config
  [agent-id]
  (when-let [config-fn (get available-agents agent-id)]
    (config-fn)))
