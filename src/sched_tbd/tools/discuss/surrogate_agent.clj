(ns sched-tbd.tools.discuss.surrogate-agent
  "Surrogate-expert agent, adapted from sched6's. The agent's system prompt is built from
   resources/agents/surrogate_expert.md plus the project-DB's :project/summary
   (always-on framing) and any per-project :surrogate/agent-instructions
   (optional, set via start_surrogate_expert's agent-instructions parameter).
   The agent retrieves additional context on demand via three tools:
     - get_project_brief    (read the latest :project-file/purpose=:project-brief)
     - relevant_q_and_a     (semantic search of prior conversation)
     - db_query             (Datalog over project or system DB)
   and hands over files with one:
     - share_workbook       (write a spreadsheet into the project's files, purpose :input-workbook)"
  (:require
   [clojure.edn :as edn]
   [clojure.java.io :as io]
   [clojure.pprint :refer [cl-format]]
   [clojure.string :as str]
   [sched-tbd.agent.core :as agent-core]
   [sched-tbd.json :as json]
   [sched-tbd.project-db :as pdb]
   [sched-tbd.surrogate :as sur]
   [sched-tbd.sutil :as sutil]
   [sched-tbd.util :refer [log!]]
   [sched-tbd.ws :as ws]
   [sched-tbd.xlsx :as xlsx]))

;;; ===================== Prompt loading =====================
(defn load-system-prompt
  "Compose the surrogate system message:
     1) resources/agents/surrogate_expert.md (canonical prompt)
     2) ## Established project framing — the project's :project/summary
     3) ## Domain-specific surrogate notes — :surrogate/agent-instructions (if any)
     4) Optional reviewer enrichment text (e.g., from a tech-savvy reviewer)."
  [pid enrichment-text]
  (let [base (if-let [r (let [f (io/file "resources/agents/surrogate_expert.md")] (when (.exists f) f))]
               (slurp r)
               (do (log! :warn "Surrogate prompt not found: agents/surrogate_expert.md")
                   ""))
        summary (or (pdb/get-project-summary pid) "(no :project/summary set yet)")
        agent-instructions (pdb/get-surrogate-agent-instructions pid)]
    (cond-> (str base
                 "\n\n## Established project framing\n\n"
                 summary)
      (and agent-instructions (not (str/blank? agent-instructions)))
      (str "\n\n## Domain-specific surrogate notes\n\n" agent-instructions)

      (and enrichment-text (not (str/blank? enrichment-text)))
      (str "\n\n" enrichment-text))))

;;; ===================== Tool helpers =====================
(defn- clean-query-result
  [result]
  (cond
    (nil? result) "No results."
    (string? result) result
    :else (pr-str result)))

(defn- get-latest-brief
  "Return {:text :file-id :timestamp} for the most recent :project-brief file of the project.
   A project started by sur_start_expert from a challenge brief (pid sur-<brief>) has no such file; its brief is read from data/briefs."
  [pid]
  (if-let [latest (last (sort-by :project-file/timestamp (pdb/get-project-files pid :project-brief)))]
    {:text (:project-file/text latest)
     :file-id (:project-file/id latest)
     :timestamp (str (:project-file/timestamp latest))}
    (if-let [text (when (re-matches #"sur-.+" (name pid))
                    (try (sur/read-brief (subs (name pid) 4)) (catch Exception _ nil)))]
      {:text text :file-id (str (subs (name pid) 4) ".md")}
      {:text nil
       :note "No project-brief file ingested for this project."})))

;;; ===================== Tool schemas =====================
(def ^:private get-project-brief-schema
  {:type :object
   :description "Returns the latest project-brief file ingested for this project (the partner's source-material writeup). Use when the question requires specifics not in the established framing — e.g., sample data tables, particular customers, numbers from the original brief."
   :properties {}
   :required []})

(def ^:private relevant-q-and-a-schema
  {:type :object
   :description "Search past conversations for Q&A pairs relevant to a topic."
   :properties {:query_text {:type :string :description "Domain-specific terms work best."}
                :max_pairs  {:type :integer :description "Max pairs to return (default 8)."}}
   :required [:query_text]})

(def ^:private share-workbook-schema
  {:type :object
   :description "Hand the interviewers a spreadsheet (one sheet of an .xlsx workbook) as you actually keep it: a header row of column names and one row per record. Use it when they ask for your spreadsheet, a sample of your data, or a workbook the scheduler would read. The result is the table in Markdown, which you then include in your answer together with the file name."
   :properties {:file_name {:type :string :description "The workbook's file name, e.g. orders.xlsx. Reuse the same name when sharing a newer version of the same workbook."}
                :sheet     {:type :string :description "The sheet (tab) name, e.g. Orders."}
                :columns   {:type :array :items {:type :string} :description "The header row: column names as you write them."}
                :rows      {:type :array :items {:type :array :items {}} :description "One array per record, in column order. Dates as YYYY-MM-DD; yes/no as yes or no; numbers as numbers."}
                :note      {:type :string :description "Optional: a sentence about the sheet (where it comes from, what is often blank)."}}
   :required [:file_name :sheet :columns :rows]})

(def ^:private db-query-schema
  {:type :object
   :description "Datalog query against project or system DB. Use pull syntax for full entities."
   :properties {:db_type      {:type :string :description "Either 'project' or 'system'."}
                :query_string {:type :string :description "Datalog query as a string."}}
   :required [:db_type :query_string]})

;;; ===================== Tools =====================
(defn surrogate-tools
  "Build the tool registration vector for the surrogate agent. Each tool closes
   over pid and logs its invocation to :project/log-entries."
  [pid]
  [{:name "get_project_brief"
    :description (:description get-project-brief-schema)
    :schema get-project-brief-schema
    :tool-fn (fn [_ _args callback]
               (try
                 (let [brief (get-latest-brief pid)]
                   (pdb/put-log! pid (str "surrogate-agent get_project_brief -> "
                                          (sutil/elide (str brief) 200)))
                   (callback (json/write-str brief json/pretty-mapper) false))
                 (catch Exception e
                   (callback (str "Error: " (.getMessage e)) true))))}

   {:name "relevant_q_and_a"
    :description "Search past conversations for Q&A pairs relevant to a topic."
    :schema relevant-q-and-a-schema
    :tool-fn (fn [_ args callback]
               (try
                 (let [query-text (or (:query_text args) (get args "query_text") "")
                       max-pairs (or (:max_pairs args) (get args "max_pairs") 8)
                       qa-pairs  (pdb/get-relevant-conversation pid query-text)
                       limited   (take max-pairs qa-pairs)
                       formatted (mapv (fn [{:keys [question answer]}]
                                         {:question (or (:message/content question) "")
                                          :answer   (or (:message/content answer) "")})
                                       limited)]
                   (pdb/put-log! pid (cl-format nil "surrogate-agent relevant_q_and_a query=~A returned ~A pair(s)"
                                                query-text (count limited)))
                   (callback (json/write-str formatted json/pretty-mapper) false))
                 (catch Exception e
                   (callback (str "Error: " (.getMessage e)) true))))}

   {:name "share_workbook"
    :description (:description share-workbook-schema)
    :schema share-workbook-schema
    :tool-fn (fn [_ args callback]
               (try
                 (let [arg (fn [k] (or (get args k) (get args (name k))))
                       file-name (let [n (str/trim (str (arg :file_name)))] (if (str/ends-with? n ".xlsx") n (str n ".xlsx")))
                       sheet (or (arg :sheet) "Sheet1")
                       columns (mapv str (arg :columns))
                       rows (mapv vec (arg :rows))
                       note (arg :note)
                       book {:sheet sheet :columns columns :rows rows}
                       table (xlsx/markdown-table book)
                       tmp (doto (io/file (System/getProperty "java.io.tmpdir") "sched-tbd-workbooks" (name pid)) .mkdirs)
                       path (xlsx/write-workbook! (str (io/file tmp file-name)) book)
                       text (str "Workbook " file-name ", sheet " sheet (when note (str ": " note)) "\n\n" table)
                       file-id (pdb/add-file-to-project! pid path :input-workbook {:text text})]
                   (pdb/put-log! pid (str "surrogate-agent share_workbook " file-name " (" (count rows) " rows) -> " file-id))
                   (callback (str "Shared " file-name " (sheet " sheet ", " (count rows) " rows) with the interviewers. "
                                  "Include the file name and this table in your answer:\n\n" table)
                             false))
                 (catch Exception e
                   (callback (str "Error: " (.getMessage e)) true))))}

   {:name "db_query"
    :description "Datalog query against project or system DB. Use pull syntax for full entities."
    :schema db-query-schema
    :tool-fn (fn [_ args callback]
               (try
                 (let [db-type   (keyword (or (:db_type args) (get args "db_type") "project"))
                       query-str (or (:query_string args) (get args "query_string"))
                       query     (edn/read-string query-str)
                       id        (if (= :system db-type) :system pid)
                       result    (-> (sutil/query-db id query) clean-query-result)]
                   (pdb/put-log! pid (str "surrogate-agent db_query " (name db-type) " " query-str))
                   (callback result false))
                 (catch Exception e
                   (callback (str "Error: " (.getMessage e)) true))))}])

;;; ===================== Entry =====================
(defn run-surrogate
  "Invoke the surrogate agent. Returns {:response str}."
  [pid question enrichment-text]
  (log! :info (str "surrogate-agent invoked, question: " (sutil/elide question 100)))
  (pdb/put-log! pid (str "surrogate-agent question: " (sutil/elide question 300)))
  (let [system-message (load-system-prompt pid enrichment-text)
        tools          (surrogate-tools pid)
        agent          (agent-core/create-agent
                        {:id :surrogate-expert
                         :system-message system-message
                         :tools tools
                         :memory-size 100
                         :model-class :reason})
        result         (agent-core/chat-with-agent agent question)]
    (pdb/put-log! pid (str "surrogate-agent response: " (sutil/elide (str (:result result)) 300)))
    (if (:error result)
      (do (log! :error (str "surrogate-agent error: " (:result result)))
          {:response (str "Error: " (:result result))})
      {:response (:result result)})))

(defn expert-answer
  "Put text to the project's expert: the surrogate agent for a surrogate project, otherwise the human at the Expert Panel.
   Returns {:response str :from :surrogate|:human} or {:error str}."
  ([pid text] (expert-answer pid text nil))
  ([pid text enrichment-text]
   (if (pdb/surrogate-project? pid)
     (assoc (run-surrogate pid text enrichment-text) :from :surrogate)
     (try {:response (:text (ws/ask-expert! (name pid) text)) :from :human}
          (catch Throwable e {:error (.getMessage e)})))))
