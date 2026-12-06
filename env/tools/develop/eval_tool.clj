(ns develop.eval-tool
  "A DEV-ONLY MCP tool that reads and evaluates Clojure in the running schedTBD JVM. Adapted from sched6.
   This replaces clojure-mcp's clojure_eval for MCP clients (e.g. Claude Desktop) during development;
   it is in-process, so it sees live system state directly.

   SAFETY: this is arbitrary code execution. It lives under env/tools on purpose -- it is only
   on the classpath with the :dev or :stdio alias, and it is registered here (NOT in
   sched-tbd.mcp-util/mcp-components, which is in src and always loaded). Never wire it into src;
   never enable it on an exposed server.

   Enable in a dev REPL after the MCP server is up:
     (require 'develop.eval-tool)
     (mount/start #'develop.eval-tool/dev-eval-tool)"
  (:require
   [clojure.data.json :as json]
   [clojure.string :as str]
   [mount.core :refer [defstate]]
   [promesa.core :as p]
   [sched-tbd.mcp-core :as mcore]
   [sched-tbd.mcp-util :as mutil]))

(def default-ns "user")
(def default-timeout-ms 30000)

(def dev-eval-schema
  "JSON-Schema (as a plain string-keyed map) for the dev_eval tool arguments."
  {"type" "object"
   "additionalProperties" false
   "required" ["code"]
   "properties"
   {"code"       {"type" "string"
                  "description" "Clojure code to read and evaluate (all top-level forms; returns the last value)."}
    "ns"         {"type" "string"
                  "description" (str "Namespace to evaluate in (default \"" default-ns "\"). Created if it does not exist.")}
    "timeout_ms" {"type" "integer"
                  "description" (str "Eval timeout in milliseconds (default " default-timeout-ms ").")}}})

(defn- root-cause
  "Unwrap nested causes (ExecutionException/CompilerException wrappers) to the underlying throwable."
  [^Throwable t]
  (if-let [c (.getCause t)] (recur c) t))

(defn- ensure-ns
  "Return the namespace named nsym, creating it (with clojure.core referred) if absent."
  [nsym]
  (or (find-ns nsym)
      (let [n (create-ns nsym)]
        (binding [*ns* n] (clojure.core/refer-clojure))
        n)))

(defn- run-eval
  "Read+eval code in namespace nsym, capturing *out*. Returns a result map."
  [code nsym]
  (binding [*ns* (ensure-ns nsym)]
    (let [out (java.io.StringWriter.)
          val (binding [*out* out] (load-string code))]
      {:ns (str (ns-name *ns*)) :value (pr-str val) :out (str out)})))

(defn dev-eval
  "tool-fn for create-async-tool: (fn [exchange args clj-result-k]).
   args has string keys; clj-result-k takes (vector-of-strings, error?)."
  [_exchange args k]
  (let [code    (get args "code")
        nsym    (symbol (or (not-empty (get args "ns")) default-ns))
        timeout (or (get args "timeout_ms") default-timeout-ms)]
    (if (str/blank? code)
      (k [(json/write-str {:error "No code provided."})] true)
      (let [fut (p/future (run-eval code nsym))
            res (try (deref fut timeout ::timeout)
                     (catch Throwable t
                       (let [cause (root-cause t)]
                         {:error (.getMessage cause)
                          :exception (.getName (class cause))
                          :trace (mapv str (take 12 (.getStackTrace cause)))})))]
        (cond
          (= res ::timeout) (k [(json/write-str {:error (str "Eval timed out after " timeout " ms (the thread may still be running).")})] true)
          (:error res)      (k [(json/write-str res)] true)
          :else             (k [(json/write-str res)] false))))))

(def dev-eval-tool-map
  {:name "dev_eval"
   :description (str "DEV: read and evaluate Clojure in the running schedTBD JVM. "
                     "Returns {:ns :value :out} on success (value is pr-str'd, :out is captured stdout), "
                     "or {:error ...} on exception/timeout. Evaluates in the '" default-ns "' namespace by default.")
   :schema dev-eval-schema
   :tool-fn dev-eval})

(defstate dev-eval-tool
  :start (mutil/add-tool @mcore/mcp-server-atm dev-eval-tool-map)
  :stop  (when-let [s @mcore/mcp-server-atm] (.removeTool s (:name dev-eval-tool-map))))
