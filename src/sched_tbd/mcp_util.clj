(ns sched-tbd.mcp-util
  "Adapters between Clojure tool/resource/prompt maps and the Java MCP SDK (2.0.0), and the registry of MCP components.
   Adapted from sched6.mcp-util."
  (:require
   [clojure.data.json :as json]
   [clojure.set]
   [clojure.string :as str]
   [mount.core :as mount]
   [sched-tbd.file-content :as file-content]
   [sched-tbd.sutil :as sutil]
   [sched-tbd.tool-system :as ts]
   [sched-tbd.util :refer [log!]])
  (:import [io.modelcontextprotocol.server
            McpServerFeatures$AsyncToolSpecification
            McpServerFeatures$AsyncResourceSpecification
            McpServerFeatures$AsyncPromptSpecification]
           [io.modelcontextprotocol.spec
            McpSchema$Tool
            McpSchema$JsonSchema
            McpSchema$CallToolRequest
            McpSchema$CallToolResult
            McpSchema$TextContent
            McpSchema$Prompt
            McpSchema$PromptArgument
            McpSchema$GetPromptRequest
            McpSchema$GetPromptResult
            McpSchema$PromptMessage
            McpSchema$Role
            McpSchema$Resource
            McpSchema$ReadResourceResult
            McpSchema$TextResourceContents
            McpSchema$ProgressNotification]
           [io.modelcontextprotocol.json.jackson3 JacksonMcpJsonMapper]
           [tools.jackson.databind.json JsonMapper]
           [reactor.core.publisher Mono]))

(def json-mapper
  "Shared MCP JSON mapper (Jackson 3-backed). SDK 2.0.0 dropped McpJsonMapper/getDefault;
   the mapper is now supplied explicitly to transports (STDIO/servlet) and to tool-schema parsing."
  (JacksonMcpJsonMapper. (JsonMapper.)))

(def mcp-components
  "Vars for all the tools, resources and prompts, mount/defstate. The keys correspond to namespaces, not tools.
   These namespaces are loaded by load-components!; you do not want them in the :require of the ns declaration."
  {:iviewr    {:var 'sched-tbd.tools.iviewr.core/iviewr-tools :type :tool}
   :orch      {:var 'sched-tbd.tools.orch.core/orch-tools :type :tool}
   :sur       {:var 'sched-tbd.tools.surrogate/surrogate-tools :type :tool}
   ;; Tools adapted from sched6 (see docs/sched6-port.md)
   :delegate-ds     {:var 'sched-tbd.tools.delegate-ds.core/delegate-DS-tools :type :tool}
   :edit-sast       {:var 'sched-tbd.tools.edit-sast.core/edit-SAST-tools :type :tool}
   :edit-dpo        {:var 'sched-tbd.tools.edit-dpo.core/edit-DPO-tools :type :tool}
   :deploy          {:var 'sched-tbd.tools.deploy.core/deploy-tools :type :tool}
   :minizinc        {:var 'sched-tbd.tools.minizinc.core/minizinc-tools :type :tool}
   :inspect         {:var 'sched-tbd.tools.inspect.core/inspect-tools :type :tool}
   :db              {:var 'sched-tbd.tools.db.core/db-tools :type :tool}
   :discuss         {:var 'sched-tbd.tools.discuss.core/discuss-tools :type :tool}
   :des             {:var 'sched-tbd.tools.des.core/des-tools :type :tool}
   :start-surrogate {:var 'sched-tbd.tools.start-surrogate.core/start-surrogate-tools :type :tool}
   :agent           {:var 'sched-tbd.tools.agent.core/agent-tools :type :tool}
   :resources {:var 'sched-tbd.resources/all-resources :type :resource}})

;;;  "A map with keys :tools :resources :prompts with values being their names.
;;; (->> @mutil/mcp-components-atm :tools)
(defonce ^:diag mcp-components-atm
  (atom {:tools #{}
         :resources #{}
         :prompts #{}
         :tool-maps {}
         :resource-maps {}
         :prompt-maps {}}))

(defn create-mono-from-callback
  "Creates a function that takes the exchange and the arguments map and
  returns a Mono promise. The callback function should take three arguments:
   - exchange: The MCP exchange object (can be used for progress notifications)
   - arguments: The arguments map sent in the request
   - continuation: A function that will be called with the result and will fulfill the promise"
  [callback-fn]
  (fn [exchange arguments]
    (Mono/create
     (reify java.util.function.Consumer
       (accept [_this sink]
         (try
           (callback-fn
            exchange
            arguments
            (fn [result]
              (.success sink result)))
           (catch Exception e
             (log! :error (str "Error in MCP tool callback: " (.getMessage e)))
             (.error sink e))))))))

(defn send-progress!
  "Send a progress notification to keep the connection alive during long operations.
   progress is the current value, total the expected value, message human-readable.
   This is a no-op if exchange is nil."
  [exchange progress total message]
  (when exchange
    (try
      (let [notification (McpSchema$ProgressNotification.
                          "progress-token"  ; placeholder; clients may not send one.
                          (double progress)
                          (Double. (double total))
                          message)]
        (.progressNotification exchange notification))
      (catch Exception e
        (log! :debug (str "Progress notification failed (client may not support it): " (.getMessage e)))))))

(defn adapt-result [result]
  (cond
    (string? result) (McpSchema$TextContent. result)
    (file-content/file-response? result)
    (file-content/file-response->file-content result)
    :else (McpSchema$TextContent. " ")))

(defn ^McpSchema$CallToolResult adapt-results [list-str error?]
  (-> (McpSchema$CallToolResult/builder)
      (.content (vec (keep adapt-result list-str)))
      (.isError (boolean error?))
      (.build)))

(defn create-async-tool
  "Creates an AsyncToolSpecification with the given parameters.

   Takes a map with the following keys:
    :name         - The name of the tool
    :description  - A description of what the tool does
    :schema       - JSON schema for the tool's input parameters
    :tool-fn      - Function that implements the tool's logic.
                    Signature: (fn [exchange args-map clj-result-k] ... )
                      * exchange     - ignored (or used for advanced features)
                      * arg-map      - map with string keys representing the mcp tool call args
                      * clj-result-k - continuation fn taking vector of strings and boolean error flag."
  [{:keys [name description schema tool-fn]}]
  (let [tool-name (clojure.core/name name)
        tool-desc (str description)
        schema-json (json/write-str schema)
        json-schema (.readValue json-mapper schema-json McpSchema$JsonSchema)
        mcp-tool (-> (McpSchema$Tool/builder)
                     (.name tool-name)
                     (.description tool-desc)
                     (.inputSchema json-schema)
                     (.build))
        mono-fn (create-mono-from-callback
                 (fn [exchange arg-map mono-fill-k]
                   (let [start (System/currentTimeMillis)
                         clj-result-k
                         (fn [res-list error?]
                           (log! (if error? :warn :info)
                                 (str "MCP tool " tool-name (if error? " ERROR " " ok ")
                                      (- (System/currentTimeMillis) start) "ms"
                                      (when error? (str ": " (sutil/elide (str/join " " res-list) 300)))))
                           (mono-fill-k (adapt-results res-list error?)))]
                     (tool-fn exchange arg-map clj-result-k))))]
    (McpServerFeatures$AsyncToolSpecification.
     mcp-tool
     (reify java.util.function.BiFunction
       ;; SDK 2.0.0: the tool handler's 2nd arg is a CallToolRequest, not the raw args map.
       (apply [_this exchange request]
         (let [arguments (.arguments ^McpSchema$CallToolRequest request)]
           (log! :info (str "MCP tool call " tool-name " " (sutil/elide (pr-str arguments) 500)))
           (mono-fn exchange arguments)))))))

(defn ^McpSchema$GetPromptResult adapt-prompt-result
  "Adapts a Clojure prompt result map into an McpSchema$GetPromptResult.
   Expects a map like {:description \"...\" :messages [{:role :user :content \"...\"}]}"
  [{:keys [description messages]}]
  (let [mcp-messages (mapv (fn [{:keys [role content]}]
                             (McpSchema$PromptMessage.
                              (case role
                                :user McpSchema$Role/USER
                                :assistant McpSchema$Role/ASSISTANT)
                              (McpSchema$TextContent. content)))
                           messages)]
    (McpSchema$GetPromptResult. description mcp-messages)))

(defn create-async-prompt
  "Creates an AsyncPromptSpecification with the given parameters.

   Takes a map with the following keys:
    :name        - The name (ID) of the prompt
    :description - A description of the prompt
    :arguments   - A vector of maps, each defining an argument:
                   {:name \"arg-name\" :description \"...\" :required? true/false}
    :prompt-fn   - Function that implements the prompt logic.
                   Signature: (fn [exchange request-args clj-result-k] ... )
                     * clj-result-k - Continuation fn taking one map argument:
                                      {:description \"...\" :messages [{:role :user :content \"...\"}]} "
  [{:keys [name description arguments prompt-fn]}]
  (let [mcp-args (mapv (fn [{:keys [name description required?]}]
                         (McpSchema$PromptArgument. name description required?))
                       arguments)
        mcp-prompt (McpSchema$Prompt. name description mcp-args)
        mono-fn (create-mono-from-callback
                 (fn [exchange request mono-fill-k]
                   (let [request-args (.arguments ^McpSchema$GetPromptRequest request)]
                     (prompt-fn exchange request-args
                                (fn [clj-result-map]
                                  (mono-fill-k (adapt-prompt-result clj-result-map)))))))]
    (McpServerFeatures$AsyncPromptSpecification.
     mcp-prompt
     (reify java.util.function.BiFunction
       (apply [_this exchange request]
         (log! :info (str "MCP prompt get " name))
         (mono-fn exchange request))))))

(defn create-async-resource
  "Creates an AsyncResourceSpecification with the given parameters.

   Takes a map with the following keys:
    :url          - The URL of the resource
    :name         - The name of the resource
    :description  - A description of what the resource is
    :mime-type    - The MIME type of the resource
    :resource-fn  - Function that implements the resource retrieval logic.
                    Signature: (fn [exchange request clj-result-k] ... )
                      * clj-result-k - continuation fn taking a vector of strings"
  [{:keys [url name description mime-type resource-fn]}]
  (let [resource (-> (McpSchema$Resource/builder)
                     (.uri url)
                     (.name name)
                     (.description description)
                     (.mimeType mime-type)
                     (.build))
        mono-fn (create-mono-from-callback
                 (fn [exchange request mono-fill-k]
                   (resource-fn
                    exchange
                    request
                    (fn [result-strings]
                      (let [resource-contents (mapv #(McpSchema$TextResourceContents. url mime-type %)
                                                    result-strings)]
                        (mono-fill-k (McpSchema$ReadResourceResult. resource-contents)))))))]
    (McpServerFeatures$AsyncResourceSpecification.
     resource
     (reify java.util.function.BiFunction
       (apply [_this exchange request]
         (log! :info (str "MCP resource read " name))
         (mono-fn exchange request))))))

(defn add-resource
  "Create an async resource from a resource map (see create-async-resource) and add it to the server."
  [mcp-server resource-map]
  (.removeResource mcp-server (:url resource-map))
  (-> (.addResource mcp-server (create-async-resource resource-map))
      (.subscribe)))

(defn add-prompt
  "Create an async prompt from a prompt map (see create-async-prompt) and add it to the server."
  [mcp-server prompt-map]
  (swap! mcp-components-atm #(assoc-in % [:prompt-maps (:name prompt-map)] prompt-map))
  (.removePrompt mcp-server (:name prompt-map))
  (-> (.addPrompt mcp-server (create-async-prompt prompt-map))
      (.subscribe)))

(defn add-tool
  "Create an async tool from a tool map (see create-async-tool) and add it to the server."
  [mcp-server tool-map]
  (log! :info (str "Adding tool " (:name tool-map)))
  (swap! mcp-components-atm #(assoc-in % [:tool-maps (:name tool-map)] tool-map))
  (.removeTool mcp-server (:name tool-map))
  (-> (.addTool mcp-server (create-async-tool tool-map))
      (.subscribe)))

(defn mcp-server?
  [s]
  (instance? io.modelcontextprotocol.server.McpAsyncServer s))

(defn add-tools
  "Register the tools, given as a vector of tool-type keywords (see sched-tbd.tool-system), with the server.
   Returns the tool-types."
  [server tool-types]
  (if (mcp-server? server)
    (try
      (doseq [t tool-types]
        (let [reg-map (ts/registration-map {:tool-type t})]
          (add-tool server reg-map)
          (swap! mcp-components-atm #(update % :tools conj (:name reg-map)))))
      (log! :info (str "Registered MCP tools: " tool-types))
      tool-types
      (catch Exception e
        (log! :error (str "Error registering MCP tools: " (.getMessage e)))))
    (log! :error (str "Could not register MCP tool(s) " tool-types " ; server not started."))))

(defn remove-tools
  "Remove the tools, given as a vector of tool-type keywords, from the server."
  [server tool-types]
  (let [tool-name-set (->> tool-types (map #(ts/tool-name {:tool-type %})) set)]
    (swap! mcp-components-atm (fn [atm-val] (update atm-val :tools #(clojure.set/difference % tool-name-set))))
    (when (mcp-server? server)
      (doseq [t tool-name-set]
        (.removeTool server t)))))

(defn add-resources
  "Register the resources (see create-async-resource) with the server.
   The registry is populated whether or not a server is up, so get-resource-text works without one."
  [server resources]
  (doseq [r-map resources]
    (swap! mcp-components-atm #(assoc-in % [:resource-maps (:name r-map)] r-map)))
  (if (mcp-server? server)
    (try
      (doseq [r-map resources]
        (add-resource server r-map)
        (swap! mcp-components-atm #(update % :resources conj (:name r-map)))
        (log! :info (str "Registered MCP resource: " (:name r-map))))
      (mapv :name resources)
      (catch Exception e
        (log! :error (str "Error registering MCP resource: " (.getMessage e)))))
    (log! :error (str "Could not register MCP resources(s) " (mapv :name resources) " ; server not started."))))

(defn remove-resources
  "Remove the resources (maps with :name and :url) from the server."
  [server resources]
  (let [remove? (->> resources (map :name) set)]
    (swap! mcp-components-atm (fn [v] (update v :resources #(->> % (remove remove?) set))))
    (when (mcp-server? server)
      (doseq [r resources]
        (.removeResource server (:url r))))))

(defn add-prompts
  "Register the prompts (see create-async-prompt) with the server."
  [server prompts]
  (if (mcp-server? server)
    (try
      (doseq [p-map prompts]
        (add-prompt server p-map)
        (swap! mcp-components-atm #(update % :prompts conj (:name p-map)))
        (log! :info (str "Registered MCP prompt: " (:name p-map))))
      (mapv :name prompts)
      (catch Exception e
        (log! :error (str "Error registering MCP prompt: " (.getMessage e)))))
    (log! :error (str "Could not register MCP prompts(s) " (mapv :name prompts) " ; server not started."))))

(defn remove-prompts
  "Remove the prompts (maps with :name) from the server."
  [server prompts]
  (let [remove? (->> prompts (map :name) set)]
    (swap! mcp-components-atm (fn [v] (update v :prompts #(->> % (remove remove?) set))))
    (when (mcp-server? server)
      (doseq [p prompts]
        (.removePrompt server (:name p))))))

(def comp-name? (-> mcp-components keys set))

(defn reload-mcp-components!
  "Using their mount/defstate stop and start the components.
   Argument can be
      - a single keyword (e.g. :iviewr, :orch, :sur) naming an mcp component (see (-> mutil/mcp-components keys))
      - a vector of such keywords
      - :all to load all components
      - :tools to load all tools
      - :resources to load all resources
      - :prompts to load all prompts."
  [comps]
  (letfn [(load-one [c]
            (if (comp-name? c)
              (let [v (-> (get mcp-components c) :var find-var)]
                (mount/stop v) (mount/start v))
              (log! :warn (str "Not a component keyword: " c))))
          (of-type [typ]
            (reduce-kv (fn [r k v] (if (= typ (:type v)) (conj r k) r)) [] mcp-components))]
    (cond (comp-name? comps)      (load-one comps)
          (vector? comps)         (doseq [c comps] (load-one c))
          (= :all comps)          (doseq [c (keys mcp-components)] (load-one c))
          (= :tools comps)        (doseq [c (of-type :tool)] (load-one c))
          (= :resources comps)    (doseq [c (of-type :resource)] (load-one c))
          (= :prompts comps)      (doseq [c (of-type :prompt)] (load-one c))
          :else                   (log! :warn (str "Invalid argument: " comps)))))

(defn load-components!
  "Load the namespaces holding the tool, resource and prompt defstates and start those defstates.
   mount/start alone does none of this: a defstate exists only once its namespace is loaded, and
   nothing in the server's require graph reaches them. Every entry point must call this -- and so
   must anything that restarts #'sched-tbd.mcp-core/mcp-server, because the restart builds a NEW
   server object and the tools were registered against the old one."
  []
  (doseq [v (->> mcp-components vals (map :var))]
    (require (-> v namespace symbol)))
  (reload-mcp-components! :all)
  (log! :info (str "Loaded MCP components: " (count (:tools @mcp-components-atm)) " tools")))

;;; (mutil/clj->mcp-args {:ds_id :process/flow-shop})
(defn ^:diag clj->mcp-args
  "Convert a Clojure map with keyword keys/values to MCP-style string keys/values."
  [m]
  (reduce-kv (fn [acc k v]
               (assoc acc
                      (if (keyword? k) (name k) (str k))
                      (if (keyword? v) (subs (str v) 1) v)))
             {} m))

;;; (mutil/run-tool "orch_get_progress" {:project_id :sur-craft-beer})
(defn ^:diag run-tool
  "Run the MCP tool named by the first argument using the second argument (a map) as its arguments.
   The arg map can use Clojure keyword keys/values, but they should use '_' rather than '-'.
   Returns the result parsed as JSON if possible, otherwise the result strings; {:error ...} on error."
  ([tool-str] (run-tool tool-str {}))
  ([tool-str arg]
   (let [f   (-> @mcp-components-atm :tool-maps (get tool-str) :tool-fn)
         arg (if (some keyword? (concat (keys arg) (vals arg)))
               (clj->mcp-args arg)
               arg)
         res (atom nil)
         err (atom nil)
         callback (fn [result error?] (reset! res result) (reset! err error?))]
     (if (fn? f)
       (do (f nil arg callback)
           (if @err
             (do (log! :warn (str "run-tool error: " (first @res))) {:error (first @res)})
             (let [r (first @res)]
               (try (json/read-str r :key-fn keyword)
                    (catch Exception _e (vec @res))))))
       (log! :warn (str "No such tool: " tool-str))))))

;;; (mutil/get-resource-text "README.md")
(defn get-resource-text
  "Return the text of the named resource."
  [res-str]
  (if-let [f (-> @mcp-components-atm :resource-maps (get res-str) :resource-fn)]
    (-> (f nil nil (fn [x] x)) first)
    (log! :warn (str "No such resource: " res-str))))
