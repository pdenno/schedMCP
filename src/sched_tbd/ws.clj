(ns sched-tbd.ws
  "Websocket to the human expert's panel, hosted on the Jetty that serves /mcp.

   Messages both ways are EDN strings read with edn/read-string, so namespaced keywords
   survive the trip; every message carries a :dispatch-key naming its handler.

   The point of the promise stack is that the iviewr_ask_expert MCP tool can put a question to a
   human and simply block: ask-expert! pushes a p/deferred, sends the question with that promise's
   key, and p/awaits. The panel answers with :domain-expert-says carrying the keys it holds; the
   top-most matching promise resolves and the tool call returns the answer.
   Adapted from sched6.ws, where the pattern came from schedulingTBD's websockets.clj."
  (:require
   [clojure.edn     :as edn]
   [promesa.core    :as p]
   [sched-tbd.util  :refer [log! now]])
  (:import
   [java.time Duration]
   [java.util UUID]
   [org.eclipse.jetty.websocket.api Session Session$Listener]
   [org.eclipse.jetty.ee10.websocket.server JettyWebSocketCreator JettyServerUpgradeRequest]
   [org.eclipse.jetty.ee10.websocket.server.config JettyWebSocketServletContainerInitializer
    JettyWebSocketServletContainerInitializer$Configurator]))

;;; defonce, not def: these hold live state. Reloading this namespace at a REPL must not drop
;;; the panels that are connected, nor the questions agents are blocked on.
(defonce sessions (atom {}))

;;; Unresolved questions, most recent first. Each entry is
;;; {:p-key <uuid> :prom <deferred> :client-id <string> :timestamp <inst>}.
(defonce promise-stack (atom []))

;;; Handlers for inbound messages, keyed by the message's :dispatch-key.
(defonce dispatch-table (atom {}))

(defn register-ws-dispatch
  "Register handler-fn (of the message map) for messages carrying dispatch-key."
  [dispatch-key handler-fn]
  (swap! dispatch-table assoc dispatch-key handler-fn))

;;;--------------------------- Sending to the panel ---------------------------
(defn send-to-client!
  "Send msg (a map, which must name its :client-id) to that client as EDN.
   Returns true when written, nil when the client has no open session."
  [{:keys [client-id] :as msg}]
  (if-let [^Session sess (get @sessions client-id)]
    (if (.isOpen sess)
      (do (.sendText sess (pr-str msg) nil) true)
      (do (log! :warn (str "Websocket session for " client-id " is closed."))
          nil))
    (do (log! :warn (str "No websocket session for client " client-id "."))
        nil)))

(defn connected-clients
  "The client-ids with an open session."
  []
  (->> @sessions (filter (fn [[_ ^Session s]] (.isOpen s))) (mapv first)))

;;;--------------------------- The promise stack ---------------------------
(defn push-promise!
  "Create a deferred for a question put to client-id and push it. Returns {:p-key ... :prom ...}."
  [client-id]
  (let [entry {:p-key (str (UUID/randomUUID)) :prom (p/deferred) :client-id client-id :timestamp (now)}]
    (swap! promise-stack #(into [entry] %))
    entry))

(defn remove-promise!
  [p-key]
  (swap! promise-stack (fn [stack] (vec (remove #(= p-key (:p-key %)) stack)))))

(defn select-promise
  "The most recent unresolved promise whose key the client still holds.
   Matching on a set of keys (rather than one) is what lets a client that missed a
   :clear-promise-keys still be answered correctly."
  [client-keys]
  (let [held? (set client-keys)]
    (or (some #(when (held? (:p-key %)) %) @promise-stack)
        (log! :warn (str "No promise matching any of " (pr-str client-keys))))))

(defn clear-promise-keys!
  "Forget these promises and tell the client to do the same."
  [client-id p-keys]
  (doseq [k p-keys] (remove-promise! k))
  (send-to-client! {:client-id client-id :dispatch-key :clear-promise-keys :promise-keys p-keys}))

(defn forget-client!
  "Drop the session and fail any promises awaiting that client, so an agent blocked on an
   answer from a panel that went away gets an exception rather than hanging forever.
   With a session: only if that session is still the one registered for client-id. A panel
   opened twice (a second tab, a reload whose new socket opens before the old one reports
   closed) replaces its session; when the old one then closes, the new one must survive.
   Returns true when the client was forgotten."
  ([client-id] (forget-client! client-id nil))
  ([client-id session]
   (let [current (get @sessions client-id)]
     (if (and session current (not (identical? session current)))
       (do (log! :info (str "Websocket for client " client-id " closed, but a newer session is registered; keeping it."))
           false)
       (do (swap! sessions dissoc client-id)
           (doseq [{:keys [p-key prom]} (filterv #(= client-id (:client-id %)) @promise-stack)]
             (p/reject! prom (ex-info "Expert's panel disconnected before answering." {:client-id client-id}))
             (remove-promise! p-key))
           true)))))

;;;--------------------------- Asking the expert ---------------------------
(def ask-timeout-ms
  "How long ask-expert! waits for a human answer before giving up. Humans are slow; an
   interview question left unanswered for two hours is abandoned, not pending."
  (atom (* 2 60 60 1000)))

(defn ask-expert!
  "Put question-text to the human expert at client-id and block until they answer.
   Returns the answer map, or throws on timeout or disconnect.
   Callers run on an agent's own thread (a p/future), never on a Jetty thread."
  [client-id question-text & {:keys [table]}]
  (let [{:keys [p-key prom]} (push-promise! client-id)]
    (if (send-to-client! (cond-> {:client-id client-id
                                  :dispatch-key :iviewr-says
                                  :text question-text
                                  :promise? true
                                  :promise-key p-key}
                           table (assoc :table table)))
      (try
        ;; p/await! not p/await: await RETURNS a rejection rather than throwing it, which would
        ;; hand the interviewer agent an exception object as if it were the expert's answer.
        (-> prom (p/timeout @ask-timeout-ms) p/await!)
        (finally (remove-promise! p-key)))
      (do (remove-promise! p-key)
          (throw (ex-info "No panel connected for the human expert." {:client-id client-id}))))))

(defn cancel-question!
  "Abandon whatever question client-id is being asked, with reason.
   Stopping is control, not content: an expert who types \"stop\" is relying on an agent to
   infer intent about the system's own operation, and the interviewer would as likely read it
   as a change of subject. So the panel says it with a button and it lands here, where the
   waiting agent gets a clean refusal instead of hanging until the timeout."
  [client-id reason]
  (let [waiting (filterv #(= client-id (:client-id %)) @promise-stack)]
    (doseq [{:keys [p-key prom]} waiting]
      (p/reject! prom (ex-info (or reason "The expert ended the interview.") {:client-id client-id}))
      (remove-promise! p-key))
    (when (seq waiting)
      (log! :info (str "Expert at " client-id " ended the interview (" (count waiting) " pending).")))
    (count waiting)))

(defn awaiting?
  "Is a question outstanding for client-id?"
  [client-id]
  (boolean (some #(= client-id (:client-id %)) @promise-stack)))

(defn pending-promise-keys
  "The keys of questions outstanding for client-id. Sent with the transcript, so that a panel that
   reloads while a question is outstanding can still answer it."
  [client-id]
  (->> @promise-stack (filter #(= client-id (:client-id %))) (mapv :p-key)))

;;;--------------------------- Receiving from the panel ---------------------------
(defn domain-expert-says
  "Handle the expert's answer: resolve the promise the question was asked under.
   Called 'domain-expert' rather than 'user' because the role can be filled by a human or,
   in testing, by something standing in for one."
  [{:keys [client-id text promise-keys]}]
  (if-let [{:keys [p-key prom]} (select-promise promise-keys)]
    (do (p/resolve! prom {:msg-type :expert-response :text text})
        (clear-promise-keys! client-id [p-key]))
    (log! :warn "domain-expert-says with no question in play.")))

(register-ws-dispatch :domain-expert-says domain-expert-says)
(register-ws-dispatch :ping (fn [{:keys [client-id]}] (send-to-client! {:client-id client-id :dispatch-key :pong})))

(defn dispatch-msg
  "Route an inbound message to its registered handler."
  [msg]
  (if-let [handler (get @dispatch-table (:dispatch-key msg))]
    (try (handler msg)
         (catch Throwable e
           (log! :error (str "Websocket handler for " (:dispatch-key msg) " threw: " (.getMessage e)))))
    (log! :warn (str "No websocket handler for dispatch-key " (:dispatch-key msg)))))

(defn- read-msg
  "Read an inbound EDN message, tagging it with the client-id of the session that sent it.
   Returns nil (having logged) if the text will not read."
  [client-id text]
  (try (let [msg (edn/read-string text)]
         (when (map? msg) (assoc msg :client-id client-id)))
       (catch Throwable e
         (log! :warn (str "Unreadable websocket message from " client-id ": " (.getMessage e)))
         nil)))

;;;--------------------------- Jetty wiring ---------------------------
(defn- make-listener
  "A Jetty 12 Session.Listener for one panel connection. Jetty 12 requires an explicit
   .demand for each message; without it the second message never arrives."
  [client-id]
  (let [sess-atm (atom nil)]
    (reify Session$Listener
      (onWebSocketOpen [_ session]
        (reset! sess-atm session)
        (when-let [^Session stale (get @sessions client-id)]
          (when (and (not (identical? stale session)) (.isOpen stale))
            (log! :info (str "Websocket for client " client-id " replaced by a newer connection; closing the old one."))
            (try (.close stale 1000 "replaced by a newer panel connection" nil)
                 (catch Throwable e (log! :warn (str "Could not close the stale websocket for " client-id ": " (.getMessage e)))))))
        (swap! sessions assoc client-id session)
        (log! :info (str "Websocket opened for client " client-id))
        (send-to-client! {:client-id client-id :dispatch-key :welcome})
        (.demand ^Session session))
      (onWebSocketText [_ text]
        (when-let [msg (read-msg client-id text)] (dispatch-msg msg))
        (when-let [^Session s @sess-atm] (.demand s)))
      (onWebSocketClose [_ status-code reason]
        (log! :info (str "Websocket closed for client " client-id " (" status-code " " reason ")"))
        (forget-client! client-id @sess-atm))
      (onWebSocketError [_ cause]
        (log! :warn (str "Websocket error for client " client-id ": " (.getMessage cause)))
        (forget-client! client-id @sess-atm)))))

(defn- client-id-of
  "The client-id the panel asked for (?client-id=...), else a fresh one. Reconnecting with the
   same id is what lets a panel resume after a page reload."
  [^JettyServerUpgradeRequest req]
  (or (some-> (.getParameterMap req) (get "client-id") first not-empty)
      (str (UUID/randomUUID))))

(def idle-timeout-minutes
  "Jetty closes an idle websocket after 30 seconds by default, which is hopeless here: an expert
   thinking about a question is an idle socket, and a browser throttles a background tab's
   keep-alive timer to once a minute or worse. A closed socket rejects the interviewer's pending
   question (see forget-client!), so the default would fail interviews for the sole offence of
   taking a few minutes to answer. The client still pings; this is what makes it not matter."
  (atom 30))

(defn add-endpoint!
  "Add the /ws websocket endpoint to the ServletContextHandler that hosts /mcp."
  [context]
  (JettyWebSocketServletContainerInitializer/configure
   context
   (reify JettyWebSocketServletContainerInitializer$Configurator
     (accept [_ _servlet-context container]
       (.setIdleTimeout container (Duration/ofMinutes @idle-timeout-minutes))
       (.addMapping container "/ws"
                    (reify JettyWebSocketCreator
                      (createWebSocket [_ req _resp]
                        (make-listener (client-id-of req))))))))
  (log! :info (str "Websocket endpoint registered at /ws (idle timeout "
                   @idle-timeout-minutes " minutes)")))
