(ns sched-tbd.concierge
  "The panel's helper, The Concierge: answers the expert's questions about the system and the project.
   Adapted from sched6.concierge, but simpler: sched6's Concierge is a tool-using agent with semantic
   search; this one is a single LLM call over the project's recent conversation and interview progress.

   It reads; it never writes to the project beyond recording the exchange. It is not the orchestrator:
   the orchestrator does the work, and questions from the expert should not consume its attention."
  (:require
   [clojure.java.io :as io]
   [clojure.string :as str]
   [sched-tbd.llm :as llm]
   [sched-tbd.project-db :as pdb]
   [sched-tbd.sutil :refer [elide]]
   [sched-tbd.system-db :as sdb]
   [sched-tbd.util :refer [log!]]))

(def guide-resource "resources/agents/concierge-guide.md")

(defn guide
  "The user-facing description of the system that the Concierge explains from.
   Read on each call, so editing the file and asking again is enough to see the change."
  []
  (let [f (io/file guide-resource)]
    (if (.exists f)
      (slurp f)
      (do (log! :error (str "Missing " guide-resource " -- the Concierge cannot explain the system."))
          ""))))

(def transcript-messages
  "How many of the most recent messages the Concierge is shown. It is stateless, so a follow-up question
   only makes sense because the previous exchange is among these."
  20)

(defn stamp
  "A message's time, in a form the Concierge can turn into something a person would say."
  [inst]
  (when inst (.format (java.text.SimpleDateFormat. "yyyy-MM-dd HH:mm") inst)))

(defn speaker
  [from]
  (case from
    :system       "Your Design Partner (interviewing)"
    :orchestrator "Your Design Partner"
    :surrogate    "Expert"
    :human        "Expert"
    :concierge    "You (earlier)"
    (name from)))

(defn project-context
  "What the Concierge is given about this project: its name, interview progress, and the tail of the conversation."
  [pid]
  (let [msgs (pdb/get-all-messages pid)
        recent (take-last transcript-messages msgs)
        progress (try (pdb/get-interview-progress pid) (catch Throwable _ nil))]
    (str "Project: " (name pid) "\n"
         "Messages so far: " (count msgs)
         (when (< (count recent) (count msgs))
           (str " (only the last " (count recent) " are shown below)"))
         (when progress (str "\nInterview progress: " (pr-str progress)))
         "\n\nConversation:\n"
         (->> recent
              (map (fn [m] (str "[" (:message/id m) "] " (some-> (:message/time m) stamp (str " "))
                                (speaker (:message/from m)) ": "
                                (elide (str (:message/content m)) 800))))
              (str/join "\n\n")))))

(def design-partner-name
  "What the panel calls the other being the user talks to. The same string is in
   src/app/sched_tbd_app/components/chat.cljs; if one changes the other must."
  "Your Design Partner")

(def concierge-name
  "What the panel calls this agent -- also in chat.cljs."
  "The Concierge")

(def system-message
  (str "You are " concierge-name ", one of two beings the user talks to here. The other is "
       design-partner-name ": it interviews them about how their plant runs and builds the "
       "scheduling model. Use those two names. They are the labels on the messages the user sees.\n\n"
       "You help the users of the system by answering sundry questions about "
       "  1) how the system works, "
       "  2) what they can do with it, and "
       "  3) details specific to prior conversation about the current project in which they are working.\n\n"
       "You do not discuss the architecture of the system; to such questions you can simply reply that you don't know. "
       "Likewise, you do not conduct interviews nor help them with the design of their solution. "
       "In all correspondences be brief and concrete, and speak in the user's own terms rather than the system's jargon.\n\n"
       "You change nothing yourself. Users will ask you for work anyway -- an interview continued, a model built -- "
       "because you are the one they happen to be typing to. Answer whatever part of it you can from what you know, then say that "
       design-partner-name " is the one that does that and they should send it there.\n\n"
       "Rules:\n"
       "- If the answer is in the conversation, say it and say when it was said. The number in brackets is shown "
       "to the user beside each message, so give it too when it helps them point at something, as in "
       "\"on Feb 10 (#26) you said\".\n"
       "- If the user says something they told " design-partner-name " earlier was wrong, tell them to say so to "
       design-partner-name ", naming the message and what it should be instead.\n"
       "- If the answer isn't in what you are shown, say you do not know rather than inferring. "
       "You are not the expert here; they are.\n"))

(defn ask
  "Answer question about pid. Returns the answer string, or an error string.
   Both sides are recorded on the project (as asides, which the interviewer skips) so the transcript survives a reload."
  [pid question]
  (if-not (some #{pid} (sdb/list-projects))
    (str "I don't know that project (" pid ").")
    (let [context (project-context pid)
          cid (pdb/get-active-cid pid)
          _ (pdb/add-msg! {:pid pid :cid cid :from :human :content question :tags [:to-concierge]})
          answer (try
                   (llm/complete [{:role "system" :content (str system-message "\n\n" (guide) "\n\n" context)}
                                  {:role "user" :content question}]
                                 :model-class :chat)
                   (catch Throwable e
                     (log! :warn (str "Concierge error for " pid ": " (.getMessage e)))
                     (str "I could not answer that: " (.getMessage e))))]
      (pdb/add-msg! {:pid pid :cid cid :from :concierge :content (str answer)})
      answer)))
