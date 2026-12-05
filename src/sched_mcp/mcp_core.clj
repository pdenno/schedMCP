(ns sched-mcp.mcp-core
  "Core MCP server implementation for schedMCP using the Java MCP SDK 2.0.0. Adapted from sched6.mcp-core.
   Supports two server transports:
     :stdio      - StdioServerTransportProvider (e.g. for Claude Desktop / bin/mcp-wrapper.sh)
     :streamable - servlet Streamable HTTP on embedded Jetty (default); lives in sched-mcp.mcp-http,
                   loaded lazily so a STDIO-only deployment needs no Jetty classes loaded.
   Tools, resources and prompts are registered by sched-mcp.mcp-util/load-components! after this server starts."
  (:require
   [mount.core :as mount :refer [defstate]]
   [promesa.core :as p]
   [sched-mcp.llm] ; For mount
   [sched-mcp.mcp-util :refer [json-mapper]]
   [sched-mcp.project-db] ; For mount
   [sched-mcp.system-db] ; For mount
   [sched-mcp.tools.iviewr.discovery-schema] ; For mount
   [sched-mcp.util :as util :refer [log!]])
  (:import [io.modelcontextprotocol.server.transport StdioServerTransportProvider]
           [io.modelcontextprotocol.server McpServer]
           [io.modelcontextprotocol.spec McpSchema$ServerCapabilities]))

;;; The server object. Satisfies mutil/mcp-server?
(defonce mcp-server-atm
  (atom nil))

(def ^:diag http-server-atm
  "Holds the embedded Jetty server (an opaque handle from sched-mcp.mcp-http) for the Streamable HTTP transport."
  (atom nil))

;;; -------------------------------- Transport Configuration --------------------------------
(def mcp-port
  "Port for the Streamable HTTP MCP server. Override via config.edn :mcp-port"
  (atom 8090))

(defn build-async-server
  "Build an McpAsyncServer over the given transport provider with schedMCP's capabilities.
   Building wires the provider's session factory, so this must run before the provider is served."
  [transport-provider]
  (-> (McpServer/async transport-provider)
      (.serverInfo "schedMCP" "0.1.0")
      (.capabilities (-> (McpSchema$ServerCapabilities/builder)
                         (.tools true)
                         (.prompts true)
                         (.resources true true)
                         (.build)))
      (.build)))

(defn stop-http-server!
  "Stops the embedded Jetty server (delegated to sched-mcp.mcp-http to keep this ns Jetty-free)."
  []
  (when-let [server @http-server-atm]
    ((requiring-resolve 'sched-mcp.mcp-http/stop!) server)
    (reset! http-server-atm nil)))

(defn close-mcp-server!
  "Gracefully shut down the MCP server."
  []
  (log! :info "Shutting down MCP server")
  (try
    (when-let [mcp-server @mcp-server-atm]
      (log! :info "Closing MCP server gracefully")
      (.closeGracefully mcp-server)
      (reset! mcp-server-atm nil)
      (log! :info "MCP server shut down successfully"))
    (catch Exception e
      (log! :error (str "Error during server shutdown: " e))
      (throw (ex-info "error during shutdown" {:msg (.getMessage e)})))))

;;; ------------------------------ Starting and stopping -------------------------
(def server-promise
  "This is used in main to keep the server from exiting immediately."
  (p/deferred))

(defn start-mcp-server-streamable
  "Start the MCP server with the servlet Streamable HTTP transport on embedded Jetty.
   The Jetty/servlet wiring lives in sched-mcp.mcp-http, loaded lazily here."
  []
  (try
    (let [config (util/read-config)
          port (or (:mcp-port config) @mcp-port)
          host (or (not-empty (System/getenv "SCHED_MCP_HOST"))
                   (:mcp-host config) "127.0.0.1")
          _ (reset! mcp-port port)
          {:keys [mcp-server http-server]} ((requiring-resolve 'sched-mcp.mcp-http/start!) host port)]
      (reset! http-server-atm http-server)
      (reset! mcp-server-atm mcp-server)
      (log! :info (str "MCP Streamable HTTP server ready at http://localhost:" port "/mcp"
                       " (listening on " host ")")))
    (catch Exception e
      (log! :error (str "Streamable HTTP server exception: " e))
      (throw e))))

(defn start-mcp-server-stdio
  "Start the MCP server with STDIO transport (for Claude Desktop / bin/mcp-wrapper.sh).
   Note: nothing must write to stdout while this transport is live; logging goes to *err* and files."
  []
  (try
    (let [provider (StdioServerTransportProvider. json-mapper)
          server (build-async-server provider)]
      (reset! mcp-server-atm server)
      (log! :info "MCP STDIO server initialized"))
    (catch Exception e
      (log! :error (str "STDIO server exception: " e))
      (p/resolve! server-promise :failed-to-start))))

(defn start-mcp-server
  "Start the MCP server. Uses Streamable HTTP transport by default.
   Set :mcp-transport in config.edn to :stdio, or JVM property sched-mcp.transport=stdio, for STDIO transport."
  []
  (let [transport (util/mcp-transport)]
    (case transport
      :stdio      (start-mcp-server-stdio)
      :streamable (start-mcp-server-streamable)
      (do (log! :warn (str "Unknown :mcp-transport " transport "; defaulting to :streamable"))
          (start-mcp-server-streamable)))))

(defn stop-mcp-server
  "Stop the MCP server and the Jetty server if running."
  []
  (log! :info "Stopping schedMCP server...")
  (stop-http-server!)
  (close-mcp-server!)
  (p/resolve! server-promise :exited))

;;; Starting and stopping
;;; (mount/stop #'sched-mcp.mcp-core/mcp-server)
;;; After restarting this, call (mutil/load-components!); the tools were registered with the old server object.
(defstate mcp-server
  :start (start-mcp-server)
  :stop (stop-mcp-server))
