(ns sched-tbd.agent.agent-tools
  "Curates tools for dispatched agents: each agent gets the registered MCP tools its configuration enables.
   Adapted from sched6.agent.agent-tools."
  (:require
   [clojure.string :as str]
   [sched-tbd.mcp-util :as mutil]
   [sched-tbd.util :refer [log!]]))

(defn build-agent-tools
  "The registration maps of the registered MCP tools whose tool-types (e.g. :db-query) are in enable-tools."
  [enable-tools]
  (let [type-set (set enable-tools)
        tools (->> (vals (:tool-maps @mutil/mcp-components-atm))
                   (filterv #(type-set (keyword (str/replace (:name %) "_" "-")))))]
    (log! :debug (str "Built " (count tools) " tools for agent from " (count enable-tools) " requested"))
    tools))
