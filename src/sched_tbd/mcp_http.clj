(ns sched-tbd.mcp-http
  "Jetty-hosted servlet Streamable HTTP transport for the MCP server (SDK 2.0.0). Adapted from sched6.mcp-http.
   Isolated from mcp-core so that a STDIO-only run never loads Jetty: mcp-core loads this namespace
   lazily (requiring-resolve) and only for the :streamable transport."
  (:require
   [sched-tbd.mcp-core :as mcp-core]
   [sched-tbd.mcp-util :refer [json-mapper]]
   [sched-tbd.panel :as panel]
   [sched-tbd.util :refer [log!]]
   [sched-tbd.ws :as ws])
  (:import [io.modelcontextprotocol.server.transport HttpServletStreamableServerTransportProvider]
           [org.eclipse.jetty.server Server ServerConnector]
           [org.eclipse.jetty.ee10.servlet ServletContextHandler ServletHolder]))

(defn create-streamable-transport-provider
  "Creates a servlet-based Streamable HTTP transport provider (MCP spec 2025-03-26).
   The provider is itself a jakarta HttpServlet, hosted by Jetty in start!."
  []
  (-> (HttpServletStreamableServerTransportProvider/builder)
      (.jsonMapper json-mapper)
      (.mcpEndpoint "/mcp")
      (.build)))

(defn- host-on-jetty!
  "Hosts the servlet transport provider on an embedded Jetty server. Returns the Jetty Server.
   host is the interface to listen on. Nothing here is authenticated -- /mcp will run any tool and
   /panel/ will read any project -- so the default is loopback: reachable from this machine and
   invisible from the network. It also hosts the expert panel: /ws (websocket) and /panel/ (files and API)."
  [^HttpServletStreamableServerTransportProvider provider host port]
  (let [context (doto (ServletContextHandler.)
                  (.setContextPath "/")
                  (.addServlet (ServletHolder. provider) "/*"))
        _ (ws/add-endpoint! context) ; /ws -- the expert panel's websocket; must be added before the server starts.
        _ (panel/add-panel! context)  ; /panel/ -- the panel's files and its HTTP API
        server (Server.)
        connector (doto (ServerConnector. server)
                    (.setHost host)
                    (.setPort (int port)))]
    (.addConnector server connector)
    (.setHandler server context)
    (.start server)
    (log! :info (str "Jetty HTTP server started on " host ":" port))
    server))

(defn start!
  "Build the async MCP server over a Jetty-hosted servlet Streamable HTTP transport.
   Returns {:mcp-server <McpAsyncServer> :http-server <Jetty Server>}."
  [host port]
  (let [provider (create-streamable-transport-provider)
        mcp-server (mcp-core/build-async-server provider)
        http-server (host-on-jetty! provider host port)]
    {:mcp-server mcp-server :http-server http-server}))

(defn stop!
  "Stops the embedded Jetty server."
  [^Server http-server]
  (when http-server
    (log! :info "Stopping Jetty HTTP server...")
    (.stop http-server)
    (log! :info "Jetty HTTP server stopped")))
