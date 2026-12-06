(ns user
  "Development namespace for schedMCP"
  (:require
   [clojure.pprint]
   [clojure.spec.alpha :as s]
   [clojure.tools.namespace.repl :as tools-ns :refer [refresh set-refresh-dirs]]
   [develop.repl :refer [ns-setup! undo-ns-setup!]] ; for use at REPL.
   [expound.alpha :as expound]
   [lambdaisland.classpath.watch-deps :as watch-deps] ; hot loading for deps.
   [mount.core :as mount]
   [sched-mcp.mcp-core] ; for mount
   [sched-mcp.mcp-util :as mutil]
   [sched-mcp.util :refer [log!]]
   [taoensso.telemere :as tel]))

[ns-setup! undo-ns-setup!] ; for mount

;;; uncomment to enable hot loading for deps
;;(watch-deps/start! {:aliases [:nrepl :dev :test]})

(alter-var-root #'s/*explain-out* (constantly expound/printer))
(add-tap (bound-fn* clojure.pprint/pprint))
(set-refresh-dirs "src/schedMCP" #_"test/schedMCP") ; Put here as many as you need. test messes with ns-setup!
(s/check-asserts true) ; Error on s/assert, run s/valid? rather than just returning the argument.
(tel/call-on-shutdown! tel/stop-handlers!)

(defn ^:diag start
  "Start the schedMCP system for development"
  []
  (mount/start)
  (mutil/load-components!) ; Register the tools and resources with the MCP server.
  (mount/start (requiring-resolve 'develop.eval-tool/dev-eval-tool)) ; dev-only dev_eval MCP tool
  :started)

(defn stop
  "Stop the system"
  []
  (mount/stop)
  :stopped)

(defn ^:diag restart
  "Stop, refresh code, and start again"
  []
  (stop)
  (refresh :after 'user/start))
