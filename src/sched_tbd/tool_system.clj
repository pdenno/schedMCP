(ns sched-tbd.tool-system
  "Core system for defining and registering MCP tools for scheduling domain.
   Adapted from clojure-mcp.tool-system but independent implementation."
  (:require
   [clojure.data.json :as json]
   [clojure.string :as str]
   [clojure.tools.logging :as log]
   [clojure.walk :as walk]
   [sched-tbd.system-db :as sdb]))

;; Core multimethods for tool behavior

(defmulti tool-name
  "Returns the name of the tool as a string. Dispatches on :tool-type."
  :tool-type)

(defmethod tool-name :default [tool-config]
  (-> tool-config
      :tool-type
      name
      (str/replace "-" "_")))

(defmulti tool-id :tool-type)

(defmethod tool-id :default [tool-config]
  (keyword (tool-name tool-config)))

(defmulti tool-description
  "Returns the description of the tool as a string. Dispatches on :tool-type."
  :tool-type)

(defmulti tool-schema
  "Returns the parameter validation schema for the tool. Dispatches on :tool-type."
  :tool-type)

(defmulti validate-inputs
  "Validates inputs against the schema and returns validated/coerced inputs.
   Throws exceptions for invalid inputs.
   Dispatches on :tool-type in the tool-config."
  (fn [tool-config _inputs] (:tool-type tool-config)))

(defmethod validate-inputs :default [_ inputs]
  inputs)

(defmulti execute-tool
  "Executes the tool with the validated inputs and returns the result.
   Dispatches on :tool-type in the tool-config."
  (fn [tool-config _inputs] (:tool-type tool-config)))

(defmulti format-results
  "Formats the results from tool execution into the expected MCP response format.
   Must return a map with :result (a vector or sequence of strings) and :error (boolean).
   The MCP protocol requires that results are always provided as a sequence of strings,
   never as a single string.

   This standardized format is then used by the tool-fn to call the callback with:
   (callback (:result formatted) (:error formatted))

   Dispatches on :tool-type in the tool-config."
  (fn [tool-config _result] (:tool-type tool-config)))

;; Multimethod to assemble the registration map

(defmulti registration-map
  "Creates the MCP registration map for a tool.
   Dispatches on :tool-type."
  :tool-type)

(declare schedtbd-registration-map ported-registration-map)

;; Function to handle java.util.Map and other collection types before keywordizing
(defn convert-java-collections
  "Converts Java collection types to their Clojure equivalents recursively."
  [x]
  (clojure.walk/prewalk
   (fn [node]
     (cond
       (instance? java.util.Map node) (into {} node)
       (instance? java.util.List node) (into [] node)
       (instance? java.util.Set node) (into #{} node)
       :else node))
   x))

;; Helper function to keywordize map keys while preserving underscores
(defn keywordize-keys-preserve-underscores
  "Recursively transforms string map keys into keywords.
   Unlike clojure.walk/keywordize-keys, this preserves underscores.
   Works with Java collection types by converting them first."
  [m]
  (walk/keywordize-keys (convert-java-collections m)))

(defn mcp-args->clj
  "Convert the arguments of an MCP tool call (a map with string keys such as \"project_id\") to a map with
   kebab-case keyword keys (:project-id), which is what validate-inputs and execute-tool receive.
   Only top-level keys are converted; nested values are keywordized but otherwise left as sent."
  [params]
  (reduce-kv (fn [m k v] (assoc m (-> k name (str/replace "_" "-") keyword) v))
             {}
             (keywordize-keys-preserve-underscores params)))

;;; ---------------------- Tools ported from sched6 -----------------------------------------------------
;;; sched6's tools are written differently from schedTBD's: their inputs keep underscores (:project_id, :ds_id),
;;; validate-inputs returns {:valid? true} or {:valid? false :error ..} rather than the inputs, and they are
;;; decoded with Malli. Registering a tool-type with ported-tool! makes registration-map call it that way.
;;; Unlike in sched6, they take a project_id rather than acting on a server-wide current project.
(defonce ported-tool-types (atom #{}))

(defn ported-tool!
  "Declare that the argument tool-types are written in sched6's style."
  [& tool-types]
  (swap! ported-tool-types into tool-types))

(def project-id-entry
  "The Malli map entry for the project_id every ported tool takes."
  [:project_id {:description "The project ID (e.g. returned from start_surrogate_expert or sur_start_expert)"} :string])

(defn project-pid
  "The pid named by a ported tool's project_id argument. Throws when there is no such project."
  [project_id]
  (let [pid (keyword (str/replace (str project_id) #"^:" ""))]
    (if (some #{pid} (sdb/list-projects))
      pid
      (throw (ex-info (str "No such project: " project_id) {:error-details "Use an existing project's ID."})))))

(defn ported-registration-map
  [tool-config]
  {:name (tool-name tool-config)
   :id (tool-id tool-config)
   :description (tool-description tool-config)
   :schema (tool-schema tool-config)
   :tool-fn (fn [_exchange params callback]
              (try
                (let [params (keywordize-keys-preserve-underscores params)
                      {:keys [valid? error]} (validate-inputs tool-config params)
                      _ (when-not valid?
                          (throw (ex-info "Validation failed" {:error-details error})))
                      result (execute-tool tool-config params)
                      formatted (format-results tool-config result)]
                  (callback (:result formatted) (:error formatted)))
                (catch Exception e
                  (if (:error-details (ex-data e))
                    (log/warn (str (ex-message e) ": " (:error-details (ex-data e))))
                    (log/error e))
                  (let [data (ex-data e)]
                    (callback (cond-> [(or (ex-message e) "Unknown error")]
                                (:error-details data) (into (if (sequential? (:error-details data))
                                                              (:error-details data)
                                                              [(str (:error-details data))])))
                              true)))))})

;; Default implementation for registration-map
(defmethod registration-map :default [tool-config]
  (if (contains? @ported-tool-types (:tool-type tool-config))
    (ported-registration-map tool-config)
    (schedtbd-registration-map tool-config)))

(defn schedtbd-registration-map [tool-config]
  {:name (tool-name tool-config)
   :id (tool-id tool-config)
   :description (tool-description tool-config)
   :schema (tool-schema tool-config)
   :tool-fn (fn [_ params callback]
              (try
                (let [clj-params (mcp-args->clj params)
                      validated (validate-inputs tool-config clj-params)
                      result (execute-tool tool-config validated)
                      formatted (format-results tool-config result)]
                  (callback (:result formatted) (:error formatted)))
                (catch Exception e
                  (log/error e)
                  ;; On error, create a sequence of error messages
                  (let [error-msg (or (ex-message e) "Unknown error")
                        data (ex-data e)
                        ;; Construct error messages sequence
                        error-msgs (cond-> [error-msg]
                                     ;; Add any error-details from ex-data if available
                                     (and data (:error-details data))
                                     (concat (if (sequential? (:error-details data))
                                               (:error-details data)
                                               [(:error-details data)])))]
                    (callback error-msgs true)))))})

;;; Common schemas

(def project-id-schema
  {:type "string"
   :description "The project ID returned from start_interview"})

(def conversation-id-schema
  {:type "string"
   :description "The conversation ID for this interview session"})

(defn write-json
  "Like clojure.data.json/write-str, but keywords (keys and values, at any depth) keep their namespace:
   :process/flow-shop is written \"process/flow-shop\", not \"flow-shop\". Use it for tool results,
   since what a tool returns (e.g. a DS-id) is often passed back to another tool."
  [x & opts]
  (apply json/write-str
         (walk/postwalk #(if (keyword? %) (subs (str %) 1) %) x)
         :escape-slash false
         opts))

(defn ds-id->str
  "A DS-id keyword as the string tools return, keeping its namespace: :process/flow-shop -> \"process/flow-shop\".
   (name ds-id) would drop the namespace, and (keyword \"flow-shop\") is not a DS-id."
  [ds-id]
  (if (keyword? ds-id) (subs (str ds-id) 1) (str ds-id)))

(def ds-id-schema
  {:type "string"
   :description "Discovery Schema ID (e.g., 'process/warm-up'), or the ASCR ID of a parametric DS (e.g., 'resources/basic-inventory--forklifts')"})

(def question-topic-schema
  {:type "string"
   :description "For a parametric DS (e.g. resources/basic-inventory), the question topic its ASCR is about, e.g. 'forklifts' (orch_get_next_ds lists them). Omit for other DS."})

;;; Stuff particularly for sched-tbd
(defn validate-required-params
  "Check that all required parameters are present"
  [inputs required-params]
  (doseq [param required-params]
    (when-not (get inputs param)
      (throw (ex-info (str "Missing required parameter: " (name param))
                      {:missing-param param
                       :inputs inputs}))))
  inputs)
