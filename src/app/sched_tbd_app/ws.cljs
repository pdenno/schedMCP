(ns sched-tbd-app.ws
  "The panel's half of the expert websocket (server side: sched-tbd.ws). Adapted from sched6.

   Messages are EDN both ways, so namespaced keywords arrive intact. A question from the
   interviewer (the iviewr_ask_expert MCP tool) carries a :promise-key; we hold it until the expert
   answers, then send it back with :domain-expert-says so the server can resolve the promise the tool is blocked on."
  (:require
   [clojure.edn :as edn]
   [sched-tbd-app.util :as util :refer [lookup-fn register-fn]]))

(def channel "The js/WebSocket, once connected." (atom nil))
(def ping-process (atom nil))

;;; readyState: 0=connecting, 1=open, 2=closing, 3=closed
(defn channel-ready? [] (and @channel (= 1 (.-readyState @channel))))

(def pending-promise-keys
  "Keys of questions the server is waiting on. Normally holds at most one."
  (atom #{}))

(defn remember-promise!
  [k] (when k (swap! pending-promise-keys conj k)))

(defn clear-promise-keys!
  [ks] (doseq [k ks] (when k (swap! pending-promise-keys disj k))))

(defn ws-url []
  (str "ws://" (.-hostname js/location) ":" (util/server-port) "/ws?client-id=" (util/project-id)))

(defn send-msg!
  "Send msg to the server as EDN."
  [msg]
  (if (channel-ready?)
    (.send @channel (pr-str msg))
    (js/console.warn "schedTBD panel: socket not ready; dropped" (pr-str msg))))

(defn dispatch-msg
  [{:keys [dispatch-key] :as msg}]
  (if-let [f (lookup-fn dispatch-key)]
    (f msg)
    (js/console.warn "schedTBD panel: no handler for" (str dispatch-key))))

(register-fn :clear-promise-keys (fn [{:keys [promise-keys]}] (clear-promise-keys! promise-keys)))
(register-fn :pong (fn [_] nil))
(register-fn :welcome (fn [_] (send-msg! {:dispatch-key :get-transcript})))

(defn answer-expert!
  "Send the expert's answer, echoing the keys of whatever questions are outstanding."
  [text]
  (send-msg! {:dispatch-key :domain-expert-says
              :text text
              :promise-keys (vec @pending-promise-keys)}))

(defn ask-concierge!
  "Send what the expert typed when no interview is running."
  [text]
  (send-msg! {:dispatch-key :ask-concierge :text text}))

(defn ask-design-partner!
  "Ask for the project to be moved along -- work, not explanation."
  [text]
  (send-msg! {:dispatch-key :ask-design-partner :text text}))

(defn end-interview!
  "Stop is a control, not something to be inferred from what the expert types."
  []
  (send-msg! {:dispatch-key :end-interview}))

(defn stop!
  "Close the socket and stop pinging. Called before a hot reload."
  []
  (when-let [proc @ping-process] (js/window.clearInterval proc))
  (reset! ping-process nil)
  (when-let [chan @channel] (.close chan))
  (reset! channel nil))

(defn connect!
  []
  (stop!)
  (let [chan (js/WebSocket. (ws-url))]
    (reset! channel chan)
    (set! (.-onmessage chan)
          (fn [event]
            (let [data (.-data event)]
              (when (not-empty data)
                (try (dispatch-msg (edn/read-string data))
                     (catch :default e
                       (js/console.warn "schedTBD panel: unreadable message" data e)))))))
    (set! (.-onerror chan) (fn [e] (js/console.warn "schedTBD panel: socket error" e)))
    ;; Keep the connection alive through idle stretches. Belt and braces: a background tab's
    ;; timer gets throttled, so the server's idle timeout (sched-tbd.ws/idle-timeout-minutes) is
    ;; what actually protects a slow answer.
    (reset! ping-process (js/window.setInterval #(when (channel-ready?)
                                                   (send-msg! {:dispatch-key :ping}))
                                                20000))
    chan))
