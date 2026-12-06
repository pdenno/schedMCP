(ns sched-tbd.panel
  "Serves the expert panel (resources/public, built by shadow-cljs) at /panel/, and registers the
   websocket dispatches that need the project DB; sched-tbd.ws stays free of DB knowledge.
   Adapted from sched6.panel.

   The MCP transport servlet is mapped at /*, so the panel lives under a longer path prefix
   rather than competing with it for the root.

   HTTP API (EDN bodies):
     GET  /panel/api/projects  -> {:projects [{:id :name :msg-cnt :last-time :surrogate?} ...]}
     POST /panel/api/projects  {:name \"My Shop\"} -> {:ok? true :pid :my-shop} or {:ok? false :message ..}
     GET  /panel/api/keys      -> sched-tbd.secrets/status
     POST /panel/api/keys      {:name \"SCHEDTBD_REASON_KEY\" :value \"...\"} -> {:ok? .. :status ..}"
  (:require
   [clojure.edn :as edn]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [promesa.core :as p]
   [sched-tbd.concierge :as concierge]
   [sched-tbd.orchestrator :as orch]
   [sched-tbd.project-db :as pdb]
   [sched-tbd.secrets :as secrets]
   [sched-tbd.system-db :as sdb]
   [sched-tbd.util :refer [log!]]
   [sched-tbd.ws :as ws])
  (:import
   [jakarta.servlet.http HttpServlet HttpServletRequest HttpServletResponse]
   [org.eclipse.jetty.ee10.servlet ServletContextHandler ServletHolder]))

(def panel-root
  "Where shadow-cljs writes the panel. A directory on disk, not a classpath resource, because
   a watch build rewrites it constantly."
  (atom "resources/public"))

(def content-types
  {"html" "text/html; charset=utf-8"
   "js"   "text/javascript; charset=utf-8"
   "css"  "text/css; charset=utf-8"
   "json" "application/json; charset=utf-8"
   "map"  "application/json; charset=utf-8"
   "edn"  "application/edn; charset=utf-8"
   "svg"  "image/svg+xml"
   "png"  "image/png"
   "ico"  "image/x-icon"})

(defn- content-type
  [^String path]
  (get content-types (str/lower-case (or (last (str/split path #"\.")) "")) "application/octet-stream"))

(defn served-file
  "The file under panel-root that path-info names, or nil when there is none or the path
   escapes the root. Returning nil for an escape is what keeps ../.. out of the response."
  [path-info]
  (let [root (.getCanonicalFile (io/file @panel-root))
        rel (if (or (str/blank? path-info) (= "/" path-info)) "/index.html" path-info)
        f (.getCanonicalFile (io/file root (subs rel 1)))]
    (when (and (str/starts-with? (.getPath f) (str (.getPath root) java.io.File/separator))
               (.isFile f))
      f)))

(defn- write-edn!
  [^HttpServletResponse resp ^String body]
  (.setContentType resp "application/edn; charset=utf-8")
  (.setCharacterEncoding resp "UTF-8")
  (.print (.getWriter resp) body))

(defn- read-edn-body
  [^HttpServletRequest req]
  (try (edn/read-string (slurp (.getReader req))) (catch Throwable _ nil)))

(defn name->pid
  "A project ID from a project name: lower-case letters, digits and single hyphens."
  [s]
  (-> (str/lower-case (str s))
      (str/replace #"[^a-z0-9]+" "-")
      (str/replace #"^-+|-+$" "")
      keyword))

(defn create-project-from-panel!
  "Body is EDN {:name \"My Shop\"}. Makes a project with a human expert, who answers in this panel."
  [^HttpServletRequest req]
  (let [{:keys [name]} (read-edn-body req)]
    (if (str/blank? (str name))
      {:ok? false :message "A project needs a name."}
      (let [pid (name->pid name)]
        (if (str/blank? (clojure.core/name pid))
          {:ok? false :message "That name has no letters or digits in it."}
          (let [{:keys [pid]} (pdb/create-project-db! {:pid pid :project-name (str name)})]
            (log! :info (str "Panel created project " pid))
            {:ok? true :pid pid}))))))

(defn set-key-from-panel!
  "Body is EDN {:name \"SCHEDTBD_REASON_KEY\" :value \"...\"}. The value is held in memory for this
   process only and is never echoed back -- the reply is the same status everyone else gets."
  [^HttpServletRequest req]
  (let [{:keys [name value]} (read-edn-body req)]
    (if (and (contains? (secrets/known-keys) name) (secrets/set-key! name value))
      {:ok? true :status (secrets/status)}
      {:ok? false :message "Unknown key name, or an empty value." :status (secrets/status)})))

(defn- panel-servlet
  []
  (proxy [HttpServlet] []
    (doGet [^HttpServletRequest req ^HttpServletResponse resp]
      (let [path (.getPathInfo req)]
        (cond
          (= "/api/projects" path) (write-edn! resp (pr-str {:projects (pdb/project-summaries)}))
          (= "/api/keys" path)     (write-edn! resp (pr-str (secrets/status)))
          :else
          (if-let [f (served-file path)]
            (do (.setContentType resp (content-type (.getName f)))
                (.setContentLengthLong resp (.length f))
                (with-open [in (io/input-stream f)]
                  (io/copy in (.getOutputStream resp))))
            (.sendError resp 404)))))
    (doPost [^HttpServletRequest req ^HttpServletResponse resp]
      (case (.getPathInfo req)
        "/api/keys"     (write-edn! resp (pr-str (set-key-from-panel! req)))
        "/api/projects" (write-edn! resp (pr-str (create-project-from-panel! req)))
        (.sendError resp 404)))))

;;; ------------------------------ Websocket dispatches ------------------------------
(defn send-transcript!
  "Send the project's conversation so far, oldest first, plus the keys of any question outstanding,
   so a reload neither loses the thread of the discussion nor strands a waiting question."
  [{:keys [client-id]}]
  (let [pid (keyword client-id)]
    (if (some #{pid} (sdb/list-projects))
      (ws/send-to-client! {:client-id client-id
                           :dispatch-key :transcript
                           :design-partner-available? (orch/available?)
                           :surrogate? (pdb/surrogate-project? pid)
                           :pending-promise-keys (ws/pending-promise-keys client-id)
                           :messages (->> (pdb/get-all-messages pid)
                                          (mapv #(select-keys % [:message/id :message/from :message/content
                                                                 :message/time :message/tags])))})
      (ws/send-to-client! {:client-id client-id :dispatch-key :transcript :messages [] :unknown-project? true}))))

(defn ask-concierge!
  "The expert asked The Concierge something. Runs on its own thread: the Concierge calls a model,
   and a Jetty websocket thread must not block on that."
  [{:keys [client-id text]}]
  (let [pid (keyword client-id)]
    (p/future
      (try
        (ws/send-to-client! {:client-id client-id
                             :dispatch-key :concierge-says
                             :text (concierge/ask pid text)})
        (catch Throwable e
          (log! :error (str "Concierge failed for " pid ": " (.getMessage e)))
          (ws/send-to-client! {:client-id client-id
                               :dispatch-key :concierge-says
                               :text "Something went wrong answering that."}))))
    nil))

(defn ask-design-partner!
  "The expert asked the orchestrator (in OpenClaw) to do something. Its own thread: an agent run here
   can include a whole interview, during which iviewr_ask_expert puts questions to this same panel."
  [{:keys [client-id text]}]
  (let [pid (keyword client-id)]
    (p/future
      (try
        (let [cid (pdb/get-active-cid pid)]
          (pdb/add-msg! {:pid pid :cid cid :from :human :content text :tags [:to-design-partner]})
          (let [on-tool (fn [tool-name]
                          ;; Say what it is doing while it does it. A turn can run for minutes.
                          (ws/send-to-client! {:client-id client-id
                                               :dispatch-key :design-partner-working
                                               :tool tool-name}))
                {:keys [text error tools]} (orch/ask-streaming pid text on-tool)
                said (or text error)]
            (pdb/add-msg! {:pid pid :cid (pdb/get-active-cid pid) :from :orchestrator :content said})
            (ws/send-to-client! {:client-id client-id
                                 :dispatch-key :design-partner-says
                                 :text said
                                 :tools tools
                                 :error? (boolean error)})))
        (catch Throwable e
          (log! :error (str "Design partner failed for " pid ": " (.getMessage e)))
          (ws/send-to-client! {:client-id client-id
                               :dispatch-key :design-partner-says
                               :text "Something went wrong reaching the design partner."
                               :error? true}))))
    nil))

(defn end-interview!
  "The expert pressed End interview. Reject the outstanding question so iviewr_ask_expert returns a refusal."
  [{:keys [client-id]}]
  (let [n (ws/cancel-question! client-id "The expert ended the interview.")]
    (ws/send-to-client! {:client-id client-id
                         :dispatch-key :interview-ended
                         :had-question? (pos? n)})))

(defn register-dispatches!
  []
  (ws/register-ws-dispatch :get-transcript send-transcript!)
  (ws/register-ws-dispatch :ask-concierge ask-concierge!)
  (ws/register-ws-dispatch :ask-design-partner ask-design-partner!)
  (ws/register-ws-dispatch :end-interview end-interview!))

(defn add-panel!
  "Mount the panel's files at /panel/* on the context that hosts /mcp and /ws."
  [^ServletContextHandler context]
  (.addServlet context (ServletHolder. ^HttpServlet (panel-servlet)) "/panel/*")
  (register-dispatches!)
  (log! :info "Expert panel served at /panel/"))
