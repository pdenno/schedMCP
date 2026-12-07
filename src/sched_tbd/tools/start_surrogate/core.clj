(ns sched-tbd.tools.start-surrogate.core
  "The start_surrogate_expert tool, adapted from sched6.tools.surrogate.surrogate-core.
   Its surrogate is the LangChain4j agent of sched-tbd.tools.discuss.surrogate-agent, whose canonical prompt is
   resources/agents/surrogate_expert.md; per-project enrichment is the optional :surrogate/agent-instructions,
   the project summary (set_project_summary), and project files (briefs) the agent reads with its tools.
   It is the alternative to sur_start_expert, whose surrogate is sched-tbd.surrogate. Projects of either kind
   are answered by this agent in delegate_DS_interview and discuss_with_expert."
  (:require
   [clojure.java.io :as io]
   [clojure.string :as str]
   [malli.core :as m]
   [malli.error :as me]
   [malli.json-schema :as mjson]
   [mount.core :refer [defstate]]
   [promesa.core :as p]
   [sched-tbd.json :as json]
   [sched-tbd.mcp-core :as mcore]
   [sched-tbd.mcp-util :as mutil]
   [sched-tbd.project-db :as pdb]
   [sched-tbd.surrogate :as sur]
   [sched-tbd.sutil :as sutil]
   [sched-tbd.tool-system :as ts]
   [sched-tbd.util :refer [log!]]
   [sched-tbd.web.fetcher :as wf]))

(def tool-types [:start-surrogate-expert])
(apply ts/ported-tool! tool-types)

(def ProjectFileInput
  (m/schema
   [:map {:description "A file describing the company and its goals: give its text, or the name of a brief in data/briefs."}
    [:project-file/name {:optional true :description "The file name, e.g. a brief in data/briefs such as electrical-assemblies.md"} :string]
    [:project-file/text {:optional true :description "The file's text, when it is not a brief in data/briefs"} :string]
    [:project-file/purpose {:optional true :description "project-brief (default), industry-report or input-workbook"} [:enum :project-brief :industry-report :input-workbook]]]))

(defn- resolve-project-file-source
  "Translate one project-files entry into {:pathname :purpose}, or nil (with a warning) if it can't be resolved.
   - If :project-file/text is supplied, write it to a tempfile and use that.
   - Else, look up :project-file/name in the briefs directory (sur/briefs-dir)."
  [{:project-file/keys [name text purpose] :or {purpose :project-brief}}]
  (cond
    (and text (not (str/blank? text)))
    (let [fname (or name "brief.md")
          tmp (io/file (System/getProperty "java.io.tmpdir") "sched-tbd-briefs" (str (System/currentTimeMillis)) fname)]
      (io/make-parents tmp)
      (spit tmp text)
      {:pathname (.getPath tmp) :purpose purpose})

    name
    (let [candidate (io/file (sur/briefs-dir) name)
          candidate (if (.exists candidate) candidate (io/file (sur/briefs-dir) (str name ".md")))]
      (if (.exists candidate)
        {:pathname (.getPath candidate) :purpose purpose}
        (do (log! :warn (str "Brief file not found: " name " (looked in " (sur/briefs-dir) ")"))
            nil)))

    :else
    (do (log! :warn "project-files entry has neither :project-file/text nor :project-file/name")
        nil)))

(defn create-surrogate-project!
  "Create the project DB, ingest any files, and record the surrogate's agent-instructions. Returns the pid."
  [{:keys [domain project-name agent-instructions file-infos]}]
  (log! :info (str "Creating surrogate project for " domain))
  (let [base-pid (keyword (str "sur-" (sutil/safe-name (name domain))))
        {:keys [pid]} (pdb/create-project-db!
                       {:pid base-pid
                        :domain domain
                        :project-name (or project-name (str "Surrogate " (name domain) " Interview"))})]
    (pdb/add-claim! pid (list 'surrogate pid))
    (when-not (str/blank? agent-instructions)
      (pdb/put-surrogate-agent-instructions! pid agent-instructions))
    (doseq [{:keys [pathname purpose]} file-infos]
      (pdb/add-file-to-project! pid pathname purpose))
    pid))

(defn populate-surrogate-content!
  "Crawl the website (if any). Safe to call inside a p/future."
  [pid {:keys [website-url]}]
  (when (and website-url (not (str/blank? website-url)))
    (log! :info (str "Crawling website: " website-url))
    (let [n-pages (wf/fetch-and-store! pid website-url :company-website)]
      (log! :info (str "Crawled " n-pages " pages from " website-url)))))

;;;----- Start Surrogate Tool-----
(defmethod ts/tool-description :start-surrogate-expert [_]
  (str "Start an interview with a surrogate expert agent that simulates a domain expert in manufacturing. "
       "The expert will answer questions about their manufacturing processes, challenges, and scheduling needs. "
       "The agent grounds its answers in the project summary (set_project_summary), the project files you give here "
       "(e.g. a challenge brief from sur_list_briefs: project-files [{\"project-file/name\": \"electrical-assemblies.md\"}]), "
       "and what it has already said. Returns the project ID that the other tools take as project_id."))

(def StartSurrogateExpert
  (m/schema
   [:map {:description "Parameters to the start_surrogate_expert tool"}
    [:domain {:description "Manufacturing domain for the surrogate expert (e.g., craft-beer, plate-glass, metal-fabrication, textiles, food-processing, etc.)"}
     :string]
    [:project_name {:optional true :description "Name for the interview project (optional)"} :string]
    [:agent-instructions {:optional true :description "Domain-specific instructions for the surrogate, added to its prompt."} :string]
    [:website_url {:optional true :description "URL of the company's website to crawl for domain knowledge (e.g., 'https://example.com')"} :string]
    [:project-files {:optional true :description "Objects referencing files that describe the company and its goals with this project"} [:vector ProjectFileInput]]]))

(defmethod ts/tool-schema :start-surrogate-expert [_]
  (mjson/transform StartSurrogateExpert))

(defmethod ts/validate-inputs :start-surrogate-expert [_ inputs]
  (let [decoded (m/decode StartSurrogateExpert inputs json/mcp-json2clj)]
    (if (m/validate StartSurrogateExpert decoded)
      {:valid? true}
      {:valid? false :error (str (me/humanize (m/explain StartSurrogateExpert decoded)))})))

(defmethod ts/execute-tool :start-surrogate-expert [_ inputs]
  (let [{:keys [domain project_name agent-instructions website_url project-files]}
        (m/decode StartSurrogateExpert inputs json/mcp-json2clj)]
    (log! :info (str "start_surrogate_expert, domain=" domain))
    (try
      (let [file-infos (->> project-files
                            (mapv resolve-project-file-source)
                            (filterv some?))
            pid (create-surrogate-project! {:domain domain
                                            :project-name project_name
                                            :agent-instructions agent-instructions
                                            :file-infos file-infos})
            background? (and website_url (not (str/blank? website_url)))]
        (when background?
          (let [step-id (pdb/add-step! pid {:step/action-type :surrogate-setup :step/status :pending
                                            :step/action-data (str {:website-url website_url})})]
            (-> (p/future (populate-surrogate-content! pid {:website-url website_url}) :crawled)
                (p/catch (fn [err]
                           (log! :error (str "start-surrogate-expert background failure for "
                                             pid ": " (.getMessage err)))
                           (pdb/finish-step! pid step-id :failed
                                             {:website-url website_url :error (.getMessage err)})
                           nil))
                (p/then (fn [result] (when result (pdb/finish-step! pid step-id :completed)))))))
        {:status (if background? "submitted" "success")
         :background? background?
         :message (if background?
                    (str "Surrogate project " (name pid) " created. Website crawl is running in the"
                         " background; poll orch_get_progress for the surrogate-setup step's"
                         " status (pending -> completed or failed).")
                    (str "Started surrogate interview for project " (name pid) " specializing in " domain "."))
         :project_id (name pid)
         :domain domain
         :brief_files_ingested (count file-infos)})
      (catch Exception e
        {:status "error"
         :message (.getMessage e)}))))

(defmethod ts/format-results :start-surrogate-expert [_ result]
  (cond
    (= "error" (:status result))
    {:result [(:message result)]
     :error true}

    :else
    {:result [(json/write-str (select-keys result [:status :message :project_id :domain :brief_files_ingested]))]
     :error false}))

(defstate start-surrogate-tools
  :start (mutil/add-tools    @mcore/mcp-server-atm tool-types)
  :stop  (mutil/remove-tools @mcore/mcp-server-atm tool-types))
