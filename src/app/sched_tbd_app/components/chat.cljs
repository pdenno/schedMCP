(ns sched-tbd-app.components.chat
  "Where the discussion lands.

   The user meets two beings, not three. Your Design Partner asks about the plant and builds the
   scheduling model -- that it is an interviewer agent at one moment and the orchestrator at
   another is our concern, not theirs. The Concierge explains things and advances nothing.

   So the left button always addresses the Design Partner; its label only says whose turn it is.
   The right button always addresses the Concierge. Nothing about who receives a message is
   inferred from what was typed."
  (:require
   ["@mui/material/Box$default" :as Box]
   ["@mui/material/Button$default" :as Button]
   ["@mui/material/Chip$default" :as Chip]
   ["@mui/material/Divider$default" :as Divider]
   ["@mui/material/Paper$default" :as Paper]
   ["@mui/material/Stack$default" :as Stack]
   ["@mui/material/TextField$default" :as TextField]
   ["@mui/material/Tooltip$default" :as Tooltip]
   ["@mui/material/Typography$default" :as Typography]
   [clojure.string :as str]
   [helix.core :refer [defnc $ <>]]
   [helix.hooks :as hooks]
   [sched-tbd-app.components.markdown :refer [Markdown]]
   [sched-tbd-app.fmt :as fmt]
   [sched-tbd-app.util :refer [register-fn]]
   [sched-tbd-app.ws :as ws]))

;;; These two names are also in sched-tbd.concierge, which puts them in the Concierge's prompt so it
;;; refers to itself and its counterpart the way these labels do. Change both together.
(def design-partner "Your Design Partner")
(def concierge-name "The Concierge")

(def partner-colour
  "Buttons take the colour of the message boxes of whoever receives them -- the design partner's
   blue, the concierge's violet -- so the eye can connect a button to a voice. The default
   action is the more saturated of the two."
  {:bg "#3f5f9e" :hover "#33507f"})

(def concierge-colour
  {:fg "#6b5b8a" :border "#c9bcd9" :hover "#f4f0f7"})

(def speaker-style
  "The interviewer and the orchestrator are one being to the user."
  {:system       {:label design-partner :bg "#e8eef7"} ; The interviewer's questions are :from :system in the project DB.
   :interviewer  {:label design-partner :bg "#e8eef7"}
   :orchestrator {:label design-partner :bg "#e8eef7"}
   :human        {:label "You"          :bg "#eef7ee"}
   :surrogate    {:label "Surrogate expert" :bg "#eef7ee"}
   :concierge    {:label concierge-name :bg "#f4f0f7"}
   :developer-injected {:label "Developer" :bg "#f7f2e8"}})

(def introduction
  "Kept at the top of the transcript rather than shown once, so it can be scrolled back to. In the
   transcript rather than a modal, because a modal is dismissed before it is read.

   It carries no timestamp: with-day-headings keys off the timestamp, and a dated greeting would
   put a day divider above the first real message."
  (str "Welcome. Two of us work with you here.\n\n"
       "**" design-partner "** learns how your plant runs and builds the scheduling model. "
       "It will ask you questions; answer in your own words, and say so if a question doesn't "
       "make sense. When you want something made or changed, tell it.\n\n"
       "**" concierge-name "** — that's me. I can explain what this system does, what's been "
       "said so far, and where the work stands. I don't change anything.\n\n"
       "**Nothing you say is final.** If you answer something and later realise it was wrong or "
       "you had it backwards, just say so — tell " design-partner " which answer to change and "
       "what it should be. Each message shows a number "
       "beside its time, so \"the answer in 26 was wrong\" is enough to point at one.\n\n"
       "Anything you tell either of us becomes part of the project record."))

(defnc Message
  [{:keys [from id content timestamp tools]}]
  (let [{:keys [label bg]} (get speaker-style from {:label (str from) :bg "#f0f0f0"})]
    ($ Paper {:elevation 1 :sx #js {:p 1.5 :mb 1 :backgroundColor bg}}
       ($ Stack {:direction "row" :spacing 1 :alignItems "baseline"}
          ($ Typography {:variant "caption" :color "text.secondary"} label)
          (when timestamp
            ($ Typography {:variant "caption" :color "text.disabled"} (fmt/date-time timestamp)))
          ;; The number is how a user points at a message they want changed -- see `introduction`.
          ;; Dim, because it is a handle, not something they should have to care about.
          (when id
            ($ Typography {:variant "caption" :color "text.disabled"} (str "#" id))))
       ($ Markdown {:text content})
       (when (seq tools)
         ($ Stack {:direction "row" :spacing 0.5 :sx #js {:mt 1 :flexWrap "wrap"}}
            (map-indexed (fn [i t] ($ Chip {:key i :size "small" :variant "outlined" :label t})) tools))))))

(defnc DayHeading
  [{:keys [date]}]
  ($ Divider {:textAlign "center" :sx #js {:my 2}}
     ($ Typography {:variant "caption" :color "text.secondary"} (fmt/day date))))

(defn with-day-headings
  "Interleave a heading wherever the day changes, so a long conversation reads as a history."
  [msgs]
  (->> msgs
       (reduce (fn [{:keys [out prev]} m]
                 (let [d (some-> (:timestamp m) fmt/day)]
                   {:prev (or d prev)
                    :out (cond-> out
                           (and d (not= d prev)) (conj {:heading d :date (:timestamp m)})
                           true (conj m))}))
               {:out [] :prev nil})
       :out))

(defnc Elapsed
  "How long it has been baking. OpenClaw does not report the tools it runs internally, so this
   is what tells the user the difference between working and hung."
  [{:keys [since]}]
  (let [[now set-now] (hooks/use-state (js/Date.now))]
    (hooks/use-effect :once
      (let [t (js/setInterval #(set-now (js/Date.now)) 1000)]
        (fn [] (js/clearInterval t))))
    (let [secs (js/Math.floor (/ (- now since) 1000))]
      ($ Typography {:variant "caption" :color "text.disabled"}
         (if (< secs 60)
           (str secs "s")
           (str (js/Math.floor (/ secs 60)) "m " (mod secs 60) "s"))))))

(defnc StatusLine
  [{:keys [awaiting? busy-with busy-since tools-run on-stop]}]
  ($ Stack {:direction "row" :spacing 2 :alignItems "center" :sx #js {:px 1 :py 0.5}}
     ($ Typography {:variant "caption" :color (if awaiting? "primary.main" "text.secondary")}
        (cond
          busy-with (str busy-with " is working…"
                         (when (pos? (or tools-run 0))
                           (str " (" tools-run (if (= 1 tools-run) " step" " steps") " so far)")))
          awaiting? (str design-partner " is waiting for your reply.")
          :else     "Tell your Design Partner what you want done, or ask the Concierge anything:"))
     (when (and busy-with busy-since) ($ Elapsed {:since busy-since}))
     (when awaiting?
       ($ Button {:size "small" :color "inherit" :onClick on-stop} "End interview"))))

(defnc Chat
  []
  (let [[msgs set-msgs] (hooks/use-state [])
        [draft set-draft] (hooks/use-state "")
        [awaiting? set-awaiting?] (hooks/use-state false)
        [busy-with set-busy-with] (hooks/use-state nil)
        [busy-since set-busy-since] (hooks/use-state nil)
        [tools-run set-tools-run] (hooks/use-state 0)
        [partner-up? set-partner-up?] (hooks/use-state false)
        bottom (hooks/use-ref nil)
        add-msg (hooks/use-callback :once
                                    (fn [m] (set-msgs (fn [prior] (conj prior m)))))]
    (hooks/use-effect :once
      ;; The panel's React state only exists in here, so the websocket reaches it through
      ;; the dispatch table rather than the other way around.
                      (register-fn :transcript
                                   (fn [{:keys [messages design-partner-available? pending-promise-keys]}]
                                     (set-partner-up? (boolean design-partner-available?))
                                     ;; A question outstanding from before a reload can still be answered.
                                     (when (seq pending-promise-keys)
                                       (doseq [k pending-promise-keys] (ws/remember-promise! k))
                                       (set-awaiting? true))
                                     (set-msgs (into [{:from :concierge :content introduction}]
                                                     (mapv (fn [m] {:from (:message/from m)
                                                                    :id (:message/id m)
                                                                    :content (:message/content m)
                                                                    :timestamp (:message/time m)})
                                                           messages)))))
                      (register-fn :iviewr-says
                                   (fn [{:keys [text promise-key]}]
                                     (ws/remember-promise! promise-key)
                                     (add-msg {:from :interviewer :content text :timestamp (js/Date.)})
                                     (set-busy-with nil)
                                     (set-awaiting? true)))
                      (register-fn :concierge-says
                                   (fn [{:keys [text]}]
                                     (add-msg {:from :concierge :content text :timestamp (js/Date.)})
                                     (set-busy-with nil)))
                      (register-fn :design-partner-working
                   (fn [_] (set-tools-run inc)))
      (register-fn :design-partner-says
                                   (fn [{:keys [text tools]}]
                                     (add-msg {:from :orchestrator :content text :timestamp (js/Date.) :tools tools})
                                     (set-busy-with nil)))
                      (register-fn :interview-ended
                                   (fn [{:keys [had-question?]}]
                                     (set-awaiting? false)
                                     (set-busy-with nil)
                                     (when had-question?
                                       (add-msg {:from :concierge :timestamp (js/Date.)
                                                 :content (str "Interview ended. Tell " design-partner
                                                               " when you want to pick it up again.")})))))
    (hooks/use-effect [msgs]
                      (when-let [el (.-current bottom)] (.scrollIntoView el #js {:behavior "smooth"})))
    (letfn [(send-to [who]
              (let [text (.trim draft)]
                (when (seq text)
                  (case who
                    :design-partner (if awaiting?
                                      (do (ws/answer-expert! text) (set-awaiting? false))
                                      (do (ws/ask-design-partner! text)
                                          (set-tools-run 0)
                                          (set-busy-since (js/Date.now))
                                          (set-busy-with design-partner)))
                    :concierge (do (ws/ask-concierge! text)
                                   (set-tools-run 0)
                                   (set-busy-since (js/Date.now))
                                   (set-busy-with concierge-name)))
                  (add-msg {:from :human :content text :timestamp (js/Date.)})
                  (set-draft ""))))
            (stop [] (ws/end-interview!) (set-awaiting? false))]
      (let [empty-draft? (empty? (.trim draft))
            partner-disabled? (or empty-draft? (and (not awaiting?) (not partner-up?)))]
        ($ Stack {:direction "column" :sx #js {:height "100%" :p 1}}
           ($ Box {:sx #js {:flexGrow 1 :overflowY "auto" :pr 1}}
              (map-indexed (fn [i m]
                             (if (:heading m)
                               ($ DayHeading {:key (str "d" i) :date (:date m)})
                               ($ Message {:key i :from (:from m) :id (:id m) :content (:content m)
                                           :timestamp (:timestamp m) :tools (:tools m)})))
                           (with-day-headings msgs))
              ($ "div" {:ref bottom}))
           ($ StatusLine {:awaiting? awaiting? :busy-with busy-with :busy-since busy-since
                        :tools-run tools-run :on-stop stop})
           ($ Stack {:direction "column" :spacing 1 :sx #js {:pt 0.5}}
              ($ TextField {:fullWidth true
                            :multiline true
                            :maxRows 6
                            :size "small"
                            :placeholder (if awaiting?
                                           "Reply in your own words…"
                                           "Say what you want done, or ask a question…")
                            :value draft
                            :onChange (fn [e] (set-draft (.. e -target -value)))
                            :onKeyDown (fn [e]
                                         ;; Enter does the left-hand action; shift-Enter is a new line.
                                         (when (and (= "Enter" (.-key e)) (not (.-shiftKey e)))
                                           (.preventDefault e)
                                           (when-not partner-disabled? (send-to :design-partner))))})
              ($ Stack {:direction "row" :spacing 1 :justifyContent "flex-end"}
                 ($ Tooltip {:title (if (or awaiting? partner-up?) ""
                                        "No design partner is running. Start the full system to use this.")}
                    ($ "span"
                       ($ Button {:variant "contained"
                                  :size "large"
                                  :sx #js {:backgroundColor (:bg partner-colour)
                                           :fontWeight 600
                                           :px 3
                                           "&:hover" #js {:backgroundColor (:hover partner-colour)}}
                                  :disabled partner-disabled?
                                  :onClick #(send-to :design-partner)}
                          (if awaiting? "Reply" (str "Tell " design-partner)))))
                 ($ Button {:variant "outlined"
                            :size "large"
                            :sx #js {:color (:fg concierge-colour)
                                     :borderColor (:border concierge-colour)
                                     :fontWeight 600
                                     :px 3
                                     "&:hover" #js {:backgroundColor (:hover concierge-colour)
                                                    :borderColor (:fg concierge-colour)}}
                            :disabled empty-draft?
                            :onClick #(send-to :concierge)}
                    (str "Ask " concierge-name)))))))))
