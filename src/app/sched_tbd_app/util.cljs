(ns sched-tbd-app.util
  "Small shared state for the panel: the websocket dispatch table and the project it is for.")

(def dispatch-table
  "Functions called on inbound websocket messages, keyed by :dispatch-key.
   Components register into this from their hooks, which is how a message can reach
   React state that only exists inside a component."
  (atom {}))

(defn lookup-fn [k] (get @dispatch-table k))

(defn register-fn
  [k func]
  (swap! dispatch-table assoc k func))

(defn server-port
  "The panel is served by the same Jetty that hosts /ws, so the page's own port is the one to use."
  []
  (.-port js/location))

(defn project-id
  "The project this panel is the expert for, from ?pid= on the page URL.
   It doubles as the websocket client-id: keying sessions by project means a reload or a
   second tab replaces the stale connection rather than splitting the conversation."
  []
  (-> (js/URLSearchParams. (.-search js/location))
      (.get "pid")))

(defn now [] (js/Date.))
