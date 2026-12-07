(ns sched-tbd.agent.langchain
  "LangChain4j integration for the agents of the tools ported from sched6. Adapted from sched6.agent.langchain.
   Provides tool conversion and model creation utilities."
  (:require
   [clojure.string :as string]
   [sched-tbd.json :as json]
   [sched-tbd.llm :as llm]
   [sched-tbd.util :refer [log!]])
  (:import
   [dev.langchain4j.service AiServices]
   [dev.langchain4j.agent.tool ToolSpecification]
   [dev.langchain4j.service.tool ToolExecutor]
   [dev.langchain4j.data.message SystemMessage UserMessage]
   [dev.langchain4j.memory.chat MessageWindowChatMemory]
   [dev.langchain4j.model.openai OpenAiChatModel]
   [dev.langchain4j.model.chat.request.json
    JsonArraySchema JsonBooleanSchema JsonEnumSchema
    JsonIntegerSchema JsonNumberSchema JsonObjectSchema JsonStringSchema]
   [java.util.function Function]))

;;; ===================== JSON Schema Conversion =====================
;;; Convert our tool schemas to LangChain4j's JsonSchema types

(defn- safe-str
  "Convert to string for schema; avoids MapEntry/Non-Named cast errors."
  [x]
  (cond (keyword? x) (name x)
        (symbol? x)  (name x)
        (string? x)  x
        :else        (str x)))

(defmulti edn->json-schema
  "Converts EDN schema to LangChain4j JsonSchema"
  (fn [{:keys [type enum]}]
    (cond
      enum :enum
      (keyword? type) (keyword type)
      :else :object)))

(defmethod edn->json-schema :string [{:keys [description]}]
  (cond-> (JsonStringSchema/builder)
    description (.description description)
    :always (.build)))

(defmethod edn->json-schema :number [{:keys [description]}]
  (cond-> (JsonNumberSchema/builder)
    description (.description description)
    :always (.build)))

(defmethod edn->json-schema :integer [{:keys [description]}]
  (cond-> (JsonIntegerSchema/builder)
    description (.description description)
    :always (.build)))

(defmethod edn->json-schema :boolean [{:keys [description]}]
  (cond-> (JsonBooleanSchema/builder)
    description (.description description)
    :always (.build)))

(defmethod edn->json-schema :enum [{:keys [enum]}]
  (-> (JsonEnumSchema/builder)
      (.enumValues (mapv safe-str (or enum [])))
      (.build)))

(defmethod edn->json-schema :array [{:keys [items]}]
  (-> (JsonArraySchema/builder)
      (.items (edn->json-schema (or items {:type :string})))
      (.build)))

(defmethod edn->json-schema :object [{:keys [properties description required]}]
  (let [builder (cond-> (JsonObjectSchema/builder)
                  description (.description description)
                  (seq required) (.required (mapv safe-str (or required []))))]
    (doseq [[k v] (or properties {})]
      (.addProperty builder (safe-str k) (edn->json-schema v)))
    (.build builder)))

;;; ===================== Tool Conversion =====================

(defn registration-map->tool-specification
  "Converts our tool registration map to LangChain4j ToolSpecification"
  [{:keys [name description schema]}]
  (let [schema-map (if (string? schema)
                     (json/read-str schema :key-fn keyword)
                     schema)]
    (-> (ToolSpecification/builder)
        (.name name)
        (.description description)
        (.parameters (edn->json-schema schema-map))
        (.build))))

(defn registration-map->tool-executor
  "Creates a LangChain4j ToolExecutor from our tool registration map"
  [{:keys [tool-fn]}]
  (reify ToolExecutor
    (execute [_this request _memory-id]
      (let [tool-name (.name request)
            arg-str (.arguments request)]
        (try
          (let [args (json/read-str arg-str :key-fn keyword)
                result-promise (promise)]  ; ToDo: Use promise here.
            (log! :debug (str "Agent calling tool: " tool-name " with args: " (pr-str args)))
            (tool-fn nil args
                     (fn [result error?]
                       (deliver result-promise
                                (if error?
                                  (str "Tool Error: " (string/join "\n" result))
                                  (if (sequential? result)
                                    (string/join "\n\n" result)
                                    (str result))))))
            @result-promise)
          (catch Exception e
            (str "Error executing tool '" tool-name "': " (.getMessage e))))))))

(defn convert-tools
  "Converts a sequence of registration maps to LangChain4j tool map"
  [registration-maps]
  (into {}
        (map (juxt registration-map->tool-specification
                   registration-map->tool-executor)
             registration-maps)))

;;; ===================== Model Creation =====================
;;; Integrates with our llm.clj model-config

(def agent-model-config
  "Model class mappings for agents. Uses our llm.clj model classes."
  {:assignable-agent :mini
   :ascr-repair-agent :reason
   :interviewer-agent :reason
   :tech-savvy-reviewer :reason
   :discussion-agent :reason})

(defn create-chat-model
  "A chat model for the endpoint a class is configured against.

   One client for everything: every endpoint we support speaks OpenAI's /v1 API, including NIST
   rchat and anything Ollama or vLLM serves, so there is no per-vendor branch. An endpoint on your
   own hardware usually wants no key; langchain4j still insists on a non-empty one, hence the
   placeholder."
  [{:keys [base-url api-key]} model-name]
  (cond-> (OpenAiChatModel/builder)
    true                 (.modelName model-name)
    true                 (.apiKey (or api-key "not-needed"))
    (not-empty base-url) (.baseUrl base-url)
    true                 (.maxRetries (int 3))
    true                 (.build)))

(defn create-model-for-agent
  "Creates a LangChain4j model for an agent based on its model-class.
   Which endpoint and which key that class uses is llm/class-spec's business."
  [agent-id]
  (let [model-class (get agent-model-config agent-id :reason)
        spec (llm/class-spec model-class)
        model-name (llm/pick-model model-class)]
    (log! :info (str "Creating model for agent " agent-id ": " model-name
                     " (" (:class spec) ")"
                     (when-let [u (:base-url spec)] (str " at " u))))
    (create-chat-model spec model-name)))

;;; ===================== Memory =====================

(defn create-memory
  "Creates a chat memory with specified window size"
  [size]
  (MessageWindowChatMemory/withMaxMessages size))

;;; ===================== Service Interface =====================

(definterface AgentService
  (^String chat [^String userMessage]))

(defn create-service
  "Creates a LangChain4j AiService for an agent"
  [{:keys [model memory tools system-message]}]
  (-> (AiServices/builder AgentService)
      (.chatModel model)
      (.systemMessageProvider
       (reify Function
         (apply [_this _mem-id]
           system-message)))
      (cond-> (seq tools) (.tools (convert-tools tools)))
      (.chatMemory memory)
      (.build)))
