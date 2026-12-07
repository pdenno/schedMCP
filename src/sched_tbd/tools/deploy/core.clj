(ns sched-tbd.tools.deploy.core
  "The one MCP tool of deployment, edit_deployment: generate (and install) the repository the users
   run on their own computer from a DPO, update files in it, install it, run it on the shop's
   workbooks, and report its status. Everything it does is recorded (sched-tbd.deploy): a commit in
   the repository, the :deployment record, an :edit-deployment step, and on a successful run the
   claim (deployed <dpo-id> <deployment-id>) that ends the project. Adapted from sched6.tools.deploy.deploy-core."
  (:require
   [clojure.string :as str]
   [malli.core :as m]
   [malli.error :as me]
   [malli.json-schema :as mjson]
   [mount.core :refer [defstate]]
   [sched-tbd.deploy :as deploy]
   [sched-tbd.json :as json]
   [sched-tbd.mcp-core :as mcore]
   [sched-tbd.mcp-util :as mutil]
   [sched-tbd.project-db :as pdb]
   [sched-tbd.sutil :refer [elide]]
   [sched-tbd.tool-system :as ts]
   [sched-tbd.util :refer [log!]]))

(def tool-types [:edit-deployment])
(apply ts/ported-tool! tool-types)

(def EditDeployment
  (m/schema
   [:map {:closed true :description "Parameters of the edit_deployment tool"}
    ts/project-id-entry
    [:action {:description "generate | update | install | run | status"} [:enum :generate :update :install :run :status]]
    [:dpo_id {:optional true :description "generate: the DPO whose solution (model, data, pre- and post-processing code) becomes the repository; normally the one (ready-for-pilot n) names."} :int]
    [:app_name {:optional true :description "generate: kebab-case name of the repository and desktop icon (default <project>-scheduler). Generating again under an existing app_name regenerates that repository."} :string]
    [:title {:optional true :description "generate: the title shown on the desktop icon and in the report."} :string]
    [:config {:optional true :description "generate: overrides for config.toml, e.g. {\"horizon_days\": 10, \"time_limit_ms\": 30000}. Defaults come from the DPO's time base (shift, working days) and the :operations/cadence ASCR."}
     [:map-of :keyword [:or :string :int :double :boolean]]]
    [:deployment_id {:optional true :description "update, install, run, status: the deployment (db_query :deployment/id). Defaults to the only or latest one."} :int]
    [:files {:optional true :description "update: the files to write, repository-relative paths with full contents."}
     [:vector [:map [:path :string] [:content :string]]]]
    [:message {:optional true :description "update: the commit message, saying why."} :string]
    [:inputs_dir {:optional true :description "run: a directory of workbooks to run on. Default: the workbooks the expert shared (share_workbook), else the repository's inputs/."} :string]
    [:planning_start {:optional true :description "run: YYYY-MM-DD, the plan's first day (default: config.toml's planning_start)."} :string]]))

(defmethod ts/tool-description :edit-deployment [_]
  (str
   "Generate, update, install, run and inspect the DEPLOYMENT: the scheduler the users run on their own computer,\n"
   "built from a DPO's solution and run from workbooks they keep current, with no schedTBD or LLM in the loop.\n"
   "Use it once a DPO's solution has been accepted and the :operations conversation has settled the inputs.\n"
   "Every call is recorded: a commit in the repository, the :deployment record and an\n"
   ":edit-deployment step, so the project never changes under you.\n"
   "\n"
   "edit_deployment({action: 'generate', dpo_id: 3, app_name: 'electrical-assemblies-scheduler', title: '...'})\n"
   "  Writes the repository from DPO 3 (model, adapter, post-processor, accepted instance as seed, template\n"
   "  workbooks that rebuild the seed, OPERATIONS.md from the\n"
   "  :operations ASCRs, config.toml from the DPO's time base and :operations/cadence), commits it, then installs it on this computer\n"
   "  (Python environment, desktop icon, self-tests). Requires the DPO to carry pre_processing_code (edit_DPO).\n"
   "edit_deployment({action: 'update', deployment_id: 1, files: [{path: 'adapter.py', content: '...'}], message: 'why'})\n"
   "  THE way a repository changes after generation: writes the files and commits them. To change the model,\n"
   "  adapter or post-processor, prefer edit_DPO then generate again (same app_name), so the DPO stays the source.\n"
   "edit_deployment({action: 'install', deployment_id: 1})   re-runs install.sh and the self-tests.\n"
   "edit_deployment({action: 'run', deployment_id: 1})       runs the pipeline on the shared workbooks (or inputs_dir)\n"
   "  and returns the report, or the input problems / decisions a person must make. A run that produces a plan\n"
   "  asserts (deployed <dpo-id> <deployment-id>): the end of the project.\n"
   "edit_deployment({action: 'status', deployment_id: 1})    the record, git log, files, shared workbooks, latest run.\n"
   "\n"
   "THE ADAPTER (edit_DPO pre_processing_code) is Python the repository imports as adapter.py. It must define:\n"
   "  CONTRACT = {'orders.xlsx': {'sheet': 'Orders', 'key': 'job',\n"
   "                              'columns': [('job', 'text', 'the job number'), ('qty', 'int', 'units'),\n"
   "                                          ('promised_ship_date', 'date', '...'), ('expedite', 'bool', '(optional) yes when...')]}, ...}\n"
   "      one entry per workbook; column types text, int, number, date, bool; a description starting '(optional)'\n"
   "      makes the column optional. Match the :operations/inputs ASCRs (sheet, key column, columns) exactly.\n"
   "  build(inputs, cfg) -> instance        inputs = {workbook: [row dicts]} already validated against CONTRACT;\n"
   "      returns the model's instance (same keys as the DPO's data). cfg is config.toml as a dict, with\n"
   "      planning_start (a date), shift_start_hour, shift_hours, horizon_days, frozen_hours.\n"
   "  seed(instance, cfg) -> inputs         the inverse of build, used to write the template workbooks from the\n"
   "      seed instance; build(seed(seed_instance)) must equal seed_instance (a self-test checks it).\n"
   "  needs_decision(inputs, cfg) -> [str]  the human gate: non-empty stops the run with DECISIONS-NEEDED.txt.\n"
   "  timeline(instance, solution, cfg) -> {'figures': [{'title': str, 'bars': [{'lane': str, 'label': str,\n"
   "      'start_h': num, 'end_h': num, 'kind': str, 'text': str}], 'milestones': [{'lane', 'label', 'at_h'}]}],\n"
   "      'load': {'title': str, 'periods': [str], 'series': {name: [num per period]}, 'capacity': [num per period]}}\n"
   "      the plan as bars for the Gantt and load charts (hours from the plan's start).\n"
   "  hour_to_datetime(h, instance, cfg, end=False) -> datetime   maps plan hours to calendar time.\n"
   "Use only the standard library and openpyxl. Never hard-code the seed's jobs or dates.\n"))

(defmethod ts/tool-schema :edit-deployment [_]
  (mjson/transform EditDeployment))

(defmethod ts/validate-inputs :edit-deployment [_ inputs]
  (let [{:keys [action dpo_id files message] :as decoded} (m/decode EditDeployment inputs json/mcp-json2clj)]
    (if-not (m/validate EditDeployment decoded)
      {:valid? false :error (str (me/humanize (m/explain EditDeployment decoded)))}
      (case action
        :generate (if dpo_id {:valid? true} {:valid? false :error "dpo_id is required for generate"})
        :update   (cond (empty? files)        {:valid? false :error "files is required for update"}
                        (str/blank? message)  {:valid? false :error "message is required for update"}
                        :else {:valid? true})
        {:valid? true}))))

(defn- the-deployment-id
  "The deployment asked for, or the latest when there is only a choice of one."
  [pid deployment-id]
  (or deployment-id
      (:deployment/id (last (pdb/get-deployments pid)))
      (throw (ex-info "This project has no deployment yet; generate one." {:pid pid}))))

(defmethod ts/execute-tool :edit-deployment [_ inputs]
  (let [{:keys [project_id action dpo_id app_name title config deployment_id files message inputs_dir planning_start]}
        (m/decode EditDeployment inputs json/mcp-json2clj)
        pid (ts/project-pid project_id)]
    (try
      (case action
        :generate (let [{:keys [install] id :deployment/id}
                        (deploy/deploy! pid (cond-> {:dpo-id dpo_id :source :orchestrator}
                                              app_name (assoc :app-name app_name)
                                              title    (assoc :title title)
                                              config   (assoc :config config)))
                        d (pdb/get-deployment pid id)]
                    {:action action :deployment d :install-output install})
        :update   (let [id (the-deployment-id pid deployment_id)
                        commit (deploy/update-files! pid id (into {} (map (juxt :path :content) files)) message :source :orchestrator)]
                    {:action action :deployment (pdb/get-deployment pid id) :commit commit})
        :install  (let [id (the-deployment-id pid deployment_id)
                        out (deploy/install! pid id :source :orchestrator)]
                    {:action action :deployment (pdb/get-deployment pid id) :install-output out})
        :run      (let [id (the-deployment-id pid deployment_id)]
                    (assoc (deploy/run! pid id :inputs-dir inputs_dir :planning-start planning_start :source :orchestrator)
                           :action action :deployment (pdb/get-deployment pid id)))
        :status   (assoc (deploy/status pid (the-deployment-id pid deployment_id)) :action action))
      (catch Exception e
        (log! :error (str "Error in edit_deployment " (name action) ": " (.getMessage e)))
        {:error (str (.getMessage e)
                     (when-let [out (:out (ex-data e))] (str "\n" (elide out 3000))))}))))

(defn- deployment-line
  [{:deployment/keys [id app-name repo-path source-DPO status commit os minizinc-version python-version]}]
  (str "Deployment " id ": " app-name " at " repo-path " from DPO " source-DPO ", status " (name status)
       ", commit " (some-> commit (subs 0 7)) ", built for " (name os)
       (when minizinc-version (str " with MiniZinc " minizinc-version)) (when python-version (str ", Python " python-version)) "."))

(defn- run-text
  [{:keys [exit outcome run stderr]}]
  (str "run.py exit " exit " (" (name outcome) ")."
       (when-let [d (:dir run)] (str " Kept under " d (when (:html? run) " (report.html has the charts)") "."))
       "\n\n"
       (case outcome
         :planned          (str "The report:\n" (elide (or (:report run) "") 8000))
         :input-problems   (str "The workbooks do not satisfy the contract; nothing was scheduled:\n" (:problems run))
         :decisions-needed (str "A person has to decide these before a plan can be made:\n" (:decisions run))
         :no-plan          (str "No plan was found:\n" (elide (or (:report run) "") 4000))
         (str "The pipeline failed:\n" (elide (or stderr "") 3000)))))

(defmethod ts/format-results :edit-deployment [_ {:keys [error action deployment install-output commit] :as result}]
  (if error
    {:result [(str "Error in edit_deployment: " error)] :error true}
    {:result [(case action
                :generate (str (deployment-line deployment) "\n"
                               (if (= :verified (:deployment/status deployment))
                                 "install.sh ran and the self-tests passed."
                                 "install.sh or the self-tests FAILED; fix and call action=install again.")
                               "\n\n" (elide install-output 4000))
                :update   (if commit
                            (str (deployment-line deployment) "\nCommitted " (subs commit 0 7) ": " (:message result "")
                                 "\nThe deployment is back to status generated; call action=install to verify it.")
                            "Nothing changed: the files were already as given.")
                :install  (str (deployment-line deployment) "\n\n" (elide install-output 4000))
                :run      (str (deployment-line deployment) "\n" (run-text result)
                               (when (= :planned (:outcome result))
                                 (str "\n\nThe claim (deployed " (:deployment/source-DPO deployment) " " (:deployment/id deployment)
                                      ") is now asserted: the project is complete. Tell the expert what was produced and where it is.")))
                :status   (str (deployment-line (:deployment result)) "\n"
                               "config: " (:deployment/config (:deployment result)) "\n"
                               "git log:\n" (:git-log result) "\n"
                               "files: " (str/join ", " (:files result)) "\n"
                               "shared workbooks: " (if (seq (:shared-workbooks result)) (str/join ", " (:shared-workbooks result)) "none") "\n"
                               (if-let [run (:latest-run result)]
                                 (str "latest run " (:dir run) ": "
                                      (cond (:problems run) (str "input problems\n" (elide (:problems run) 1500))
                                            (:decisions run) (str "decisions needed\n" (elide (:decisions run) 1500))
                                            (:report run) (str "planned\n" (elide (:report run) 3000))
                                            :else "no report"))
                                 "no runs yet")))]
     :error false}))

(defstate deploy-tools
  :start (mutil/add-tools    @mcore/mcp-server-atm tool-types)
  :stop  (mutil/remove-tools @mcore/mcp-server-atm tool-types))
