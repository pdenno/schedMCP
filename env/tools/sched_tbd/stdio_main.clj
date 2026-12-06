(ns sched-tbd.stdio-main
  "Entry point for running schedTBD as a STDIO MCP server (e.g. Claude Desktop via bin/mcp-wrapper.sh). Adapted from sched6.
   Like sched-tbd.main/-main, but also registers the dev-only dev_eval tool and starts an nREPL server on port 7888
   so that the developer can cider-connect to the running system.
   Runs under the :stdio deps alias, which sets -Dsched-tbd.transport=stdio (no env/dev, so no user.clj autoload)."
  (:require
   [mount.core   :as mount]
   [promesa.core :as p]
   [sched-tbd.main  :as main]
   [sched-tbd.mcp-core :as mcore]
   [sched-tbd.mcp-util :as mutil]
   [sched-tbd.util  :as util :refer [log! now]]))

(defonce nrepl-server (atom nil))

(defn start-nrepl-server!
  "Start an nREPL server (with cider middleware, if available) on port 7888. nREPL is loaded lazily."
  []
  (try
    (let [start-server (requiring-resolve 'nrepl.server/start-server)
          default-handler (requiring-resolve 'nrepl.server/default-handler)
          middleware (some-> (requiring-resolve 'cider.nrepl/cider-middleware) deref)]
      (reset! nrepl-server (start-server :port 7888
                                         :bind "127.0.0.1"
                                         :handler (apply default-handler middleware)))
      (log! :info "Started nREPL server on port 7888"))
    (catch Exception e
      (log! :warn (str "Failed to start nREPL: " (.getMessage e))))))

(defn -main
  "Start schedTBD with the STDIO transport and the dev_eval tool, then block on the server."
  [& _args]
  (util/config-log!) ; configure telemere (console -> *err*) BEFORE any log!, so nothing hits the STDIO stdout
  (log! :info (str "Starting schedTBD STDIO server from stdio-main " (now)))
  (if (main/claim-port)
    (try
      (mount/start)
      (mutil/load-components!)
      ;; requiring-resolve loads develop.eval-tool (registering its defstate) then returns the var;
      ;; mount/start it AFTER the server is up so mcp-server-atm is populated.
      (mount/start (requiring-resolve 'develop.eval-tool/dev-eval-tool))
      (start-nrepl-server!)
      (p/await mcore/server-promise)
      (catch Exception e
        (log! :error (str "***Failed to start STDIO server: " (.getMessage e)))
        (.printStackTrace e)
        (System/exit 1))
      (finally
        (mount/stop)
        (System/exit 0)))
    (do
      (log! :warn "Another schedTBD instance is already running. Exiting.")
      (System/exit 0))))
