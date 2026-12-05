(ns sched-mcp.tools.surrogate
  "MCP tools for surrogate expert functionality"
  (:require
   [clojure.data.json :as json]
   [mount.core :refer [defstate]]
   [sched-mcp.mcp-core :as mcore]
   [sched-mcp.mcp-util :as mutil]
   [sched-mcp.surrogate   :as sur]
   [sched-mcp.tool-system :as tool-system]))

;;; Tools are configured by maps {:tool-type <kw>}; the default tool-system/tool-name turns
;;; :sur-start-expert into "sur_start_expert" and :sur-answer into "sur_answer".
(def tool-types
  "The surrogate expert tools, registered by the surrogate-tools defstate below."
  [:sur-start-expert :sur-answer])

;;; ------------------------------ sur_start_expert -----------------------------
(defmethod tool-system/tool-description :sur-start-expert [_]
  (str "Start an interview with a surrogate expert agent that simulates "
       "a domain expert in manufacturing. The expert will answer questions "
       "about their manufacturing processes, challenges, and scheduling needs."))

(defmethod tool-system/tool-schema :sur-start-expert [_]
  {:type "object"
   :properties
   {:domain {:type "string"
             :description "Manufacturing domain for the surrogate expert (e.g., craft-beer, plate-glass, metal-fabrication, textiles, food-processing, etc.)"}
    :company_name {:type "string"
                   :description "Name of the simulated company (optional)"}
    :project_name {:type "string"
                   :description "Name for the interview project (optional)"}}
   :required ["domain"]})

(defmethod tool-system/validate-inputs :sur-start-expert [_ inputs]
  (tool-system/validate-required-params inputs [:domain]))

(defmethod tool-system/execute-tool :sur-start-expert
  [_ {:keys [domain company_name project_name]}]
  (try
    (let [result (sur/start-surrogate-interview
                  {:domain (keyword domain)
                   :company-name company_name
                   :project-name project_name})]
      {:status "success"
       :message (:message result)
       :project_id (:project-id result)
       :expert_id (:expert-id result)})
    (catch Exception e
      {:status "error"
       :message (.getMessage e)})))

(defmethod tool-system/format-results :sur-start-expert [_ result]
  {:result [(json/write-str result)]
   :error (= "error" (:status result))})

;;; ------------------------------ sur_answer -----------------------------
(defmethod tool-system/tool-description :sur-answer [_]
  (str "Get an answer from the surrogate expert. The expert will respond "
       "as a domain expert would, providing specific details about their "
       "manufacturing processes and challenges."))

(defmethod tool-system/tool-schema :sur-answer [_]
  {:type "object"
   :properties
   {:project_id {:type "string"
                 :description "Project ID from sur_start_expert"}
    :question {:type "string"
               :description "Question to ask the surrogate expert"}}
   :required ["project_id" "question"]})

(defmethod tool-system/validate-inputs :sur-answer [_ inputs]
  (tool-system/validate-required-params inputs [:project_id :question]))

(defmethod tool-system/execute-tool :sur-answer
  [_ {:keys [project_id question]}]
  (try
    (let [result (sur/surrogate-answer-question
                  {:project-id project_id
                   :question question})]
      (if (:error result)
        {:status "error"
         :message (:error result)}
        {:status "success"
         :expert_response (:response result)}))
    (catch Exception e
      {:status "error"
       :message (.getMessage e)})))

(defmethod tool-system/format-results :sur-answer [_ result]
  {:result [(json/write-str result)]
   :error (= "error" (:status result))})

;;; Registration with the MCP server (see sched-mcp.mcp-util/load-components!)
(defstate surrogate-tools
  :start (mutil/add-tools @mcore/mcp-server-atm tool-types)
  :stop (mutil/remove-tools @mcore/mcp-server-atm tool-types))
