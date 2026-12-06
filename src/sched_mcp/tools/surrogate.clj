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
  [:sur-start-expert :sur-answer :sur-list-briefs])

;;; ------------------------------ sur_start_expert -----------------------------
(defmethod tool-system/tool-description :sur-start-expert [_]
  (str "Start an interview with a surrogate expert agent that simulates "
       "a domain expert in manufacturing. The expert will answer questions "
       "about their manufacturing processes, challenges, and scheduling needs. "
       "Provide a domain for a generic expert, or a brief (see sur_list_briefs) for an expert "
       "whose company and challenges are described in that challenge brief."))

(defmethod tool-system/tool-schema :sur-start-expert [_]
  {:type "object"
   :properties
   {:domain {:type "string"
             :description "Manufacturing domain for the surrogate expert (e.g., craft-beer, plate-glass, metal-fabrication, textiles, food-processing, etc.). Optional when brief is given."}
    :brief {:type "string"
            :description "Name of a challenge brief from sur_list_briefs (e.g., arconic-massena). The expert takes its company, processes and challenges from the brief."}
    :company_name {:type "string"
                   :description "Name of the simulated company (optional)"}
    :project_name {:type "string"
                   :description "Name for the interview project (optional)"}}
   :required []})

(defmethod tool-system/validate-inputs :sur-start-expert [_ inputs]
  (when-not (or (:domain inputs) (:brief inputs))
    (throw (ex-info "Provide domain, brief, or both." {:inputs inputs})))
  inputs)

(defmethod tool-system/execute-tool :sur-start-expert
  [_ {:keys [domain company-name project-name brief]}]
  (try
    (let [result (sur/start-surrogate-interview
                  {:domain (keyword domain)
                   :company-name company-name
                   :project-name project-name
                   :brief brief})]
      {:status "success"
       :message (:message result)
       :project_id (:project-id result)
       :expert_id (:expert-id result)
       :brief (:brief result)})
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
  (tool-system/validate-required-params inputs [:project-id :question]))

(defmethod tool-system/execute-tool :sur-answer
  [_ {:keys [project-id question]}]
  (try
    (let [result (sur/surrogate-answer-question
                  {:project-id project-id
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

;;; ------------------------------ sur_list_briefs -----------------------------
(defmethod tool-system/tool-description :sur-list-briefs [_]
  (str "List the challenge briefs available for sur_start_expert. A challenge brief is a manufacturer's "
       "own description of its company and scheduling challenges; each entry has the brief's name and synopsis."))

(defmethod tool-system/tool-schema :sur-list-briefs [_]
  {:type "object"
   :properties {}
   :required []})

(defmethod tool-system/execute-tool :sur-list-briefs [_ _inputs]
  (try
    {:status "success"
     :briefs (sur/list-briefs)}
    (catch Exception e
      {:status "error"
       :message (.getMessage e)})))

(defmethod tool-system/format-results :sur-list-briefs [_ result]
  {:result [(json/write-str result)]
   :error (= "error" (:status result))})

;;; Registration with the MCP server (see sched-mcp.mcp-util/load-components!)
(defstate surrogate-tools
  :start (mutil/add-tools @mcore/mcp-server-atm tool-types)
  :stop (mutil/remove-tools @mcore/mcp-server-atm tool-types))
