(ns sched-tbd-app.components.keys
  "Telling the user which API keys schedTBD has, and letting them supply a missing one.

   A key entered here lives in the server's memory for this run only -- it is never written to
   disk and never sent back to the browser. Say so plainly in the dialog: someone deciding
   whether to type a credential into a box deserves to know where it goes.

   Your Design Partner's own model key belongs to OpenClaw, which reads it from the environment
   when the stack starts, so it can't be set here. Adapted from sched6."
  (:require
   ["@mui/material/Alert$default" :as Alert]
   ["@mui/material/Button$default" :as Button]
   ["@mui/material/Dialog$default" :as Dialog]
   ["@mui/material/DialogActions$default" :as DialogActions]
   ["@mui/material/DialogContent$default" :as DialogContent]
   ["@mui/material/DialogContentText$default" :as DialogContentText]
   ["@mui/material/DialogTitle$default" :as DialogTitle]
   ["@mui/material/Stack$default" :as Stack]
   ["@mui/material/TextField$default" :as TextField]
   ["@mui/material/Typography$default" :as Typography]
   [clojure.edn :as edn]
   [helix.core :refer [defnc $ <>]]
   [helix.hooks :as hooks]))

(defn fetch-status! [k]
  (-> (js/fetch "/panel/api/keys")
      (.then #(.text %))
      (.then #(k (edn/read-string %)))
      (.catch #(js/console.warn "schedTBD panel: could not read key status" %))))

(defn submit-key! [key-name value k]
  (-> (js/fetch "/panel/api/keys"
                #js {:method "POST" :body (pr-str {:name key-name :value value})})
      (.then #(.text %))
      (.then #(k (edn/read-string %)))
      (.catch #(js/console.warn "schedTBD panel: could not set key" %))))

(defnc KeyDialog
  [{:keys [missing open on-close on-status]}]
  (let [[values set-values] (hooks/use-state {})]
    ($ Dialog {:open (boolean open) :onClose on-close :fullWidth true :maxWidth "sm"}
       ($ DialogTitle {} "API keys")
       ($ DialogContent {}
          ($ DialogContentText {:sx #js {:mb 2}}
             "A key you enter here is held in this server's memory for as long as it runs. "
             "It is not written to disk and is never sent back to this page. "
             "Restarting the server clears it — set it in the environment to avoid retyping.")
          ($ Stack {:spacing 2}
             (for [k missing]
               ($ TextField {:key (:name k)
                             :label (str (:label k) " — " (:name k))
                             :helperText (:needed-for k)
                             :type "password"
                             :fullWidth true
                             :autoComplete "off"
                             :value (get values (:name k) "")
                             :onChange (fn [e]
                                         (let [v (.. e -target -value)]
                                           (set-values #(assoc % (:name k) v))))})))
          ($ Typography {:variant "body2" :sx #js {:mt 3} :color "text.secondary"}
             "Your Design Partner's model key is a separate matter, and is not set here. "
             "It is read from the environment when the system starts — in a Docker installation "
             "that is SCHEDTBD_REASON_KEY in the .env file beside docker-compose.yml. "
             "If Your Design Partner is not answering, check that key and restart the system."))
       ($ DialogActions {}
          ($ Button {:onClick on-close} "Close")
          ($ Button {:variant "contained"
                     :disabled (empty? (remove (comp empty? val) values))
                     :onClick (fn []
                                (doseq [[nm v] values]
                                  (when (seq v)
                                    (submit-key! nm v (fn [r] (on-status (:status r))))))
                                (set-values {})
                                (on-close))}
             "Use these keys")))))

(defnc KeyBanner
  "Shown only when something schedTBD needs is missing. Names what stops working, not an error code."
  []
  (let [[status set-status] (hooks/use-state nil)
        [open set-open] (hooks/use-state false)]
    (hooks/use-effect :once (fetch-status! set-status))
    ;; Readiness is about having a model to talk to, not a key: an endpoint on your own hardware
    ;; needs none, and a key-shaped warning on a working deployment would be a lie.
    (let [unready? (and status (not (:ready? status)))]
      (<>
       (when unready?
         ($ Alert {:severity "warning"
                   :action ($ Button {:color "inherit" :size "small"
                                      :onClick #(set-open true)}
                              "Add key")}
            "No model is configured, so the interviewer and The Concierge cannot run. "
            "Supply an OpenAI key here, or set SCHEDTBD_REASON_MODEL and SCHEDTBD_REASON_BASE_URL "
            "where this system was started."))
       ($ KeyDialog {:missing (filterv #(not (:present? %)) (:keys status))
                     :open open
                     :on-close #(set-open false)
                     :on-status set-status})))))
