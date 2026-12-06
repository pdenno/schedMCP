(ns sched-mcp.surrogate
  "Surrogate expert agent implementation for automated interview testing"
  (:require
   [clojure.java.io :as io]
   [clojure.string :as str]
   [datahike.api :as d]
   [sched-mcp.llm :as llm]
   [sched-mcp.sutil :as sutil :refer [connect-atm]]
   [sched-mcp.project-db :as pdb]
   [sched-mcp.util :as util :refer [log!]]))

;;; System instruction components

(def table-handling-instructions
  "Instructions for how the surrogate should handle table requests"
  (str "Typically you answer in sentences. However, the interviewers may ask you provide a table or add information to a table that the interviewer provides.\n"
       "In these cases, respond with an HTML table wrapped in #+begin_src HTML ... #+end_src\n"
       "All the tables you generate/complete should have the header as the first table row.\n"
       "For example if you were asked to generate/complete a table about process durations for process steps you might respond with:\n"
       "\"Here are my estimates of the step durations. Note that I added 'Quality Check' which I think should be included in this context:\"\n\n"
       "#+begin_src HTML\n"
       "<table>\n"
       "  <tr><th>Process Step</th>                <th>Duration</th></tr>\n"
       "  <tr><td>Mashing</td>                     <td>90 minutes</td></tr>\n"
       "  <tr><td>Boiling</td>                     <td>60 minutes</td></tr>\n"
       "  <tr><td>Quality Check</td>               <td>15 minutes</td></tr>\n"
       "</table>\n"
       "#+end_src"))

(defn system-instruction
  "Generate the system instruction for a surrogate expert in a specific domain"
  [domain company-name]
  (str
   (format "You are the production manager at %s, a company that specializes in %s.\n"
           company-name (name domain))
   "You are an expert in production and manage your company's supply chains.\n"
   "You help by answering an interviewer's questions that will allow us to collaborate in building a scheduling system for your company.\n\n"

   "Currently, you do not use any software in scheduling your work, except maybe spreadsheets and office software calendars.\n"
   "Your answers typically are short, just a few sentences each.\n"
   "Be specific and concrete in your answers, using actual numbers, times, and quantities when appropriate.\n"
   "If asked about challenges, mention realistic scheduling difficulties your company faces.\n"
   "Stay consistent with any facts, processes, or details you've already mentioned.\n\n"

   table-handling-instructions))

;;; Challenge briefs: a manufacturer's own description of its company and scheduling challenges
;;; (data/briefs/*.md). A surrogate started from a brief takes its persona from the brief.
(defn briefs-dir
  "Directory containing challenge briefs: SCHED_MCP_BRIEF_DIR, else data/briefs."
  []
  (or (not-empty (System/getenv "SCHED_MCP_BRIEF_DIR")) "data/briefs"))

(defn- brief-files
  "Map of brief name (filename sans .md) to java.io.File."
  []
  (let [dir (io/file (briefs-dir))]
    (into (sorted-map)
          (for [f (.listFiles dir)
                :let [fname (.getName f)]
                :when (and (.isFile f) (str/ends-with? fname ".md"))]
            [(subs fname 0 (- (count fname) 3)) f]))))

(defn- brief-synopsis
  "The first line of prose in the brief (two lines, if the first is just a title), shortened, without markdown emphasis."
  [text]
  (let [[l1 l2] (->> (str/split-lines text)
                     (map #(-> % (str/replace #"[*#_\\]" "") str/trim))
                     (remove str/blank?))
        line (if (and l1 l2 (< (count l1) 60)) (str l1 ": " l2) l1)]
    (if (and line (> (count line) 200)) (str (subs line 0 200) "...") line)))

(defn list-briefs
  "Return a vector of {:name :synopsis} for the challenge briefs available."
  []
  (vec (for [[bname f] (brief-files)]
         {:name bname :synopsis (brief-synopsis (slurp f))})))

(defn read-brief
  "Return the text of the named brief. The name may include .md. Only names in briefs-dir are accepted."
  [brief-name]
  (let [bname (str/replace (str/trim (name brief-name)) #"\.md$" "")]
    (if-let [f (get (brief-files) bname)]
      (slurp f)
      (throw (ex-info (str "No brief named '" bname "'. Available briefs: "
                           (str/join ", " (keys (brief-files))))
                      {:brief bname})))))

(defn brief-system-instruction
  "Generate the system instruction for a surrogate expert whose persona comes from a challenge brief."
  [brief-text]
  (str
   "You are the production manager at the company described in the brief below. The brief is written in your company's voice;\n"
   "it is what your company told us about itself and its scheduling challenges.\n"
   "You help by answering an interviewer's questions that will allow us to collaborate in building a scheduling system for your company.\n\n"

   "Everything you say must be consistent with the brief. Use its facts, numbers, products, resources, customers and sample data.\n"
   "Where the brief is silent, invent details that are realistic for a company like yours and consistent with the brief.\n"
   "If a question assumes something that contradicts the brief, correct it, as a real production manager would.\n"
   "Unless the brief says otherwise, you do not use any software in scheduling your work, except maybe spreadsheets and office software calendars.\n"
   "You are not familiar with operations research terminology; if the interviewer uses it, ask them to explain.\n"
   "Your answers typically are short, just a few sentences each.\n"
   "Be specific and concrete in your answers, using actual numbers, times, and quantities when appropriate.\n"
   "Stay consistent with any facts, processes, or details you've already mentioned.\n\n"

   table-handling-instructions
   "\n\n## The brief\n\n"
   brief-text))

;;; Expert persona creation - simplified

(defn create-expert-persona
  "Create a minimal persona for the surrogate expert.
   With :brief (a brief name), the persona carries the brief's text, and :domain defaults to the brief name."
  [{:keys [domain company-name brief]
    :or {company-name nil}}]
  (let [domain (or domain (keyword brief))
        company-name (or company-name
                         (if brief
                           (str "the company in brief " (name brief))
                           (str "Acme " (str/capitalize (name domain)) " Company")))]
    (cond-> {:expert-id (keyword (str "expert-" (System/currentTimeMillis)))
             :domain domain
             :company-name company-name
             :created-at (util/now)}
      brief (assoc :brief (name brief)
                   :brief-text (read-brief brief)))))

;;; Conversation state management

;;;   "Single active expert session"
(defonce current-expert-session
  (atom nil))

;;; ToDo: Eradicate the notion of session.
(defn init-expert-session
  "Initialize a new expert session"
  [project-id expert-persona & {:keys [conversation-id]}]
  (let [session {:expert-persona expert-persona
                 :conversation-history []
                 :session-start (util/now)
                 :conversation-id conversation-id
                 :project-id project-id}]
    (reset! current-expert-session session)
    session))

(defn update-session-history
  "Add a Q&A pair to the session history"
  [project-id question answer]
  (when (and @current-expert-session
             (= (:project-id @current-expert-session) project-id))
    (swap! current-expert-session update :conversation-history
           conj {:question question
                 :answer answer
                 :timestamp (util/now)})))

;;; Response generation

(defn generate-expert-response
  "Generate a response from the surrogate expert"
  [project-id question]
  (if-let [session @current-expert-session]
    (when (= (:project-id session) project-id)
      (let [persona (:expert-persona session)
            context "Responding to question."
            system-prompt (if-let [brief-text (:brief-text persona)]
                            (brief-system-instruction brief-text)
                            (system-instruction (:domain persona) (:company-name persona)))

            user-prompt (str context "\n\n"
                             "Current question: " question
                             "\n\nRemember to be specific and consistent with previous answers.")

            ;; Prior Q&A as conversation turns, so that answers stay consistent.
            history (into [] (mapcat (fn [{:keys [question answer]}]
                                       [{:role "user" :content question}
                                        {:role "assistant" :content answer}]))
                          (:conversation-history session))

            response (llm/query-llm (-> [{:role "system" :content system-prompt}]
                                        (into history)
                                        (conj {:role "user" :content user-prompt}))
                                    :model-class :chat
                                    :llm-provider @llm/default-provider)]

        ;; Update session history
        (update-session-history project-id question response)

        ;; Message persistence should be handled by the interviewer tools
        ;; (The interviewer will store both question and answer)

        ;; Return response with orange color indicator
        {:response response
         :expert-id (get-in session [:expert-persona :expert-id])
         :display-color "orange"}))
    {:error (str "No active expert session for project " project-id)}))

;;; MCP Tool interfaces

(defn start-surrogate-interview
  "Start an interview with a surrogate expert. Provide :domain, :brief (the name of a challenge brief), or both."
  [{:keys [domain company-name project-name brief]
    :or {project-name "Test Manufacturing"}}]
  (log! :info (str "Starting surrogate interview for " (or domain brief)))

  ;; Create project with sur- prefix and force replace
  (let [persona (create-expert-persona {:domain domain ; Before the project, so a bad brief name creates nothing.
                                        :company-name company-name
                                        :brief brief})
        domain (:domain persona)
        pid (as-> domain ?s
              (name ?s) ; Convert keyword to string
              (str/trim ?s)
              (str/lower-case ?s)
              (str/replace ?s #"\s+" "-")
              (str "sur-" ?s)
              (keyword ?s))
        project-result (pdb/create-project-db! {:pid pid
                                                :project-name (or project-name
                                                                  (str "Surrogate " (name domain) " Interview"))
                                                :force-replace? true})

        ;; Initialize session with conversation ID
        _session (init-expert-session (:pid project-result) persona
                                      :conversation-id (:cid project-result))]

;; Add claim that this is a surrogate project
    (pdb/add-claim! (:pid project-result)
                    (list 'surrogate (:pid project-result))
                    {:conversation-id :process})

    {:project-id (:pid project-result)
     :conversation-id (name (:cid project-result))
     :expert-id (:expert-id persona)
     :company-name (:company-name persona)
     :domain domain
     :brief (:brief persona)
     :message (if (:brief persona)
                (str "Started surrogate interview with the expert from brief " (:brief persona))
                (str "Started surrogate interview for " (:company-name persona)
                     " (specializing in " (name domain) ")"))
     :display-color "orange"}))

(defn surrogate-answer-question
  "Get an answer from the surrogate expert"
  [{:keys [project-id question]}]
  ;; Ensure project-id is a keyword for comparison with session
  (generate-expert-response (keyword project-id) question))
