(ns sched-tbd.deploy
  "Generate, install and verify a project repository: the scheduler the users run on their own
   computer, built from a DPO's solution (model, pre-processing adapter, post-processor, instance)
   plus the generic pipeline in resources/deploy/. Every repository change is a git commit
   there and a :deployment record plus an :edit-deployment step here, so the orchestrator always
   knows what the users have. Adapted from sched6.deploy (without stress-case fixtures)."
  (:refer-clojure :exclude [run!])
  (:require
   [clojure.java.io :as io]
   [clojure.java.shell :as sh]
   [clojure.string :as str]
   [sched-tbd.json :as json]
   [sched-tbd.project-db :as pdb]
   [sched-tbd.tools.minizinc.core :as mzn]
   [sched-tbd.util :refer [log!]]))

(def resource-root "resources/deploy")

(defn- resource-text
  "The text of a generic file of the repository, e.g. run.py."
  [f]
  (slurp (io/file resource-root f)))

(def generic-files
  "The files every generated repository gets, verbatim or with {{PLACEHOLDERS}} filled."
  ["run.py" "lib/mzn.py" "lib/templates.py" "lib/render.py" "install.sh" "bin/run-scheduler.sh"
   "bin/launcher.desktop" ".gitignore" "requirements.txt" "tests/test_pipeline.py" "README.md"])

(def executable-files #{"run.py" "install.sh" "bin/run-scheduler.sh"})

(def deployments-dir
  "Where repositories are written, relative to the working directory; gitignored."
  (atom "deployments"))

(def default-config
  "What config.toml says unless the caller overrides it."
  {:planning_start "auto" :shift_start_hour 7 :shift_hours 8 :horizon_days 15 :reschedule "daily"
   :frozen_hours 0 :time_limit_ms 60000 :inputs_dir "inputs"})

(defn- toml-value [v]
  (cond (string? v)  (pr-str v)
        (keyword? v) (pr-str (name v))
        (vector? v)  (str "[" (str/join ", " (map toml-value v)) "]")
        :else        (str v)))

(defn- toml-str [m]
  (str (str/join "\n" (map (fn [[k v]] (str (name k) " = " (toml-value v))) m)) "\n"))

(defn- fill
  "Replace {{KEY}} with (get m :key); unknown keys are left for a later fill."
  [s m]
  (str/replace s #"\{\{([A-Z_]+)\}\}"
               (fn [[whole k]] (let [v (get m (keyword (str/lower-case k)))] (if (nil? v) whole (str v))))))

(defn- sh!
  "Run a command in dir; throw with its output when it fails."
  [dir & args]
  (let [{:keys [exit out err] :as r} (apply sh/sh (concat args [:dir (str dir)]))]
    (when-not (zero? exit)
      (throw (ex-info (str "`" (str/join " " args) "` failed (exit " exit ") in " dir ":\n" err "\n" out)
                      {:args (vec args) :dir (str dir) :exit exit :out out :err err})))
    r))

(defn- git [dir & args] (apply sh! dir "git" args))

(defn tool-versions []
  {:minizinc (some->> (sh/sh mzn/minizinc-path "--version") :out (re-find #"\d+\.\d+\.\d+"))
   :python   (some->> (sh/sh "python3" "--version") :out (re-find #"\d+\.\d+\.\d+"))})

(defn- solution-for-deployment
  "The DPO's solution, checked for the four things a repository is built from."
  [pid dpo-id]
  (let [sol (:DPO/solution (pdb/get-DPO pid dpo-id))]
    (when-not sol (throw (ex-info (str "DPO " dpo-id " has no solution.") {:pid pid :dpo-id dpo-id})))
    (doseq [[k what] [[:solution/code "a MiniZinc model"] [:solution/data "an instance"]
                      [:solution/pre-processing-code "pre-processing code (the adapter; see pdb/put-solution-pre-processing-code!)"]
                      [:solution/post-processing-code "post-processing code"]]]
      (when (str/blank? (get sol k))
        (throw (ex-info (str "DPO " dpo-id "'s solution has no " what ", so no repository can be generated.") {:pid pid :dpo-id dpo-id :missing k}))))
    (when-not (= :python (:solution/post-processing-language sol))
      (throw (ex-info (str "DPO " dpo-id "'s post-processor is not Python.") {:pid pid :dpo-id dpo-id})))
    sol))

(defn- python [dir] (str (io/file dir ".venv" "bin" "python")))

;;; ------------------------------ What the :operations conversation settled ------------------------------
(defn- plain
  "An ASCR value without {:val ..} annotation."
  [v] (if (and (map? v) (contains? v :val)) (:val v) v))

(defn- ascr-map
  "The completed ASCR map of a non-parametric DS, or nil."
  [pid ds-id]
  (some-> (first (pdb/get-ASCRs-of-DS pid ds-id)) :ascr/dstruct (update-vals plain)))

(def ^:private day-names ["Mon" "Tue" "Wed" "Thu" "Fri" "Sat" "Sun"])

(defn- day-name
  "\"monday\", :mon or \"Mon\" -> \"Mon\"; nil when it is not a day."
  [d]
  (let [n (str/lower-case (if (keyword? d) (name d) (str d)))]
    (some #(when (str/starts-with? n (str/lower-case %)) %) day-names)))

(defn- ordered-days [days]
  (vec (sort-by #(.indexOf ^java.util.List day-names %) (distinct (keep day-name days)))))

(defn- whole [n] (if (and (number? n) (== n (Math/floor n))) (long n) n))

(defn- strip
  "Annotated {:val v :comment c} maps to v, throughout."
  [v]
  (cond (and (map? v) (contains? v :val)) (strip (:val v))
        (map? v)                          (update-vals (dissoc v :comment) strip)
        (vector? v)                       (mapv strip v)
        :else                             v))

(defn- hhmm->hours [s]
  (when-let [[_ h m] (re-matches #"\s*(\d{1,2}):(\d{2})\s*" (str s))]
    (+ (parse-long h) (/ (parse-long m) 60.0))))

(defn time-base-settings
  "config.toml's shift_start_hour, shift_hours and working_days: from the DPO's time base (what the
   solution actually counts), else from the :process/work-patterns ASCR, else from an older
   :operations/cadence ASCR that still recorded them; {} when none says."
  [pid dpo-id]
  (let [{:time-base/keys [shift-start-hour shift-hours working-days]} (some->> dpo-id (pdb/get-DPO pid) :DPO/time-base)
        wp (some-> (ascr-map pid :process/work-patterns) strip)
        shifts (filter map? (:weekly-work-hours wp))
        starts (keep #(hhmm->hours (:work-hours-start %)) shifts)
        hours (keep #(or (when (number? (:productive-hours %)) (:productive-hours %))
                         (let [a (hhmm->hours (:work-hours-start %)) b (hhmm->hours (:work-hours-end %))] (when (and a b) (- b a))))
                    shifts)
        cad (ascr-map pid :operations/cadence)]
    (cond (or shift-start-hour shift-hours (seq working-days))
          (cond-> {}
            shift-start-hour   (assoc :shift_start_hour shift-start-hour)
            shift-hours        (assoc :shift_hours (whole shift-hours))
            (seq working-days) (assoc :working_days (ordered-days working-days)))
          (seq shifts)
          (cond-> {:working_days (ordered-days (mapcat :work-days shifts))}
            (seq starts) (assoc :shift_start_hour (long (Math/floor (reduce min starts))))
            (seq hours)  (assoc :shift_hours (whole (reduce + hours))))
          :else
          (cond-> {}
            (int? (:shift-start-hour cad))   (assoc :shift_start_hour (:shift-start-hour cad))
            (number? (:shift-hours cad))     (assoc :shift_hours (:shift-hours cad))
            (seq (:working-days cad))        (assoc :working_days (ordered-days (:working-days cad)))))))

(defn operations-config
  "config.toml settings from the :operations/cadence ASCR, when it has been completed, and the shift
   pattern from time-base-settings; else {}."
  [pid dpo-id]
  (let [{:keys [scheduling-horizon-days rescheduling-interval frozen-zone-hours]} (ascr-map pid :operations/cadence)]
    (cond-> (time-base-settings pid dpo-id)
      (int? scheduling-horizon-days) (assoc :horizon_days scheduling-horizon-days)
      rescheduling-interval          (assoc :reschedule (name rescheduling-interval))
      (int? frozen-zone-hours)       (assoc :frozen_hours frozen-zone-hours))))

(defn operations-markdown
  "OPERATIONS.md for the repository: who runs the scheduler, from what, how often, where a person decides,
   and what it puts out, from the :operations ASCRs. Nil when the conversation has not happened."
  [pid dpo-id]
  (let [warm (ascr-map pid :operations/warm-up)
        cad  (ascr-map pid :operations/cadence)
        {:keys [shift_start_hour shift_hours working_days]} (time-base-settings pid dpo-id)
        gates (ascr-map pid :operations/gates)
        outs (ascr-map pid :operations/outputs)
        inputs (mapv #(update-vals (:ascr/dstruct %) plain) (pdb/get-ASCRs-of-DS pid :operations/inputs))
        row (fn [& cells] (str "| " (str/join " | " (map #(str/replace (str %) "|" "/") cells)) " |"))]
    (when (or warm cad gates outs (seq inputs))
      (str "# How this scheduler is used

"
           "What the shop told schedTBD about running it, recorded during the :operations conversation.

"
           (when warm
             (str "## Who runs it, and when

"
                  "- **Operator:** " (:operator warm) "
"
                  "- **Computer:** " (:computer warm) "
"
                  "- **Run when:** " (:run-trigger warm) "
"
                  (when-not (str/blank? (:one-more-thing warm)) (str "- " (:one-more-thing warm) "
"))
                  "
"))
           (when cad
             (str "## Cadence

"
                  "- **Scheduling horizon:** " (:scheduling-horizon-days cad) " working days
"
                  "- **Rescheduling interval:** " (some-> (:rescheduling-interval cad) name) "
"
                  "- **Frozen zone:** " (:frozen-zone-hours cad) " hours
"
                  "- **Plan starts:** " (:planning-start-rule cad) "
"
                  (when shift_hours
                    (str "- **Shift:** starts at " shift_start_hour ":00, " shift_hours " hours; working days "
                         (str/join ", " working_days) " (the solution's time base; see :process/work-patterns)
"))
                  "- **Orders beyond the horizon:** " (:beyond-horizon-rule cad) "
"
                  (when-not (str/blank? (:one-more-thing cad)) (str "- " (:one-more-thing cad) "
"))
                  "
"))
           (when (seq inputs)
             (str "## The workbooks

"
                  (str/join "
"
                            (for [{:keys [workbook source refresh sheet key-column columns shared-file one-more-thing]} inputs]
                              (str "### " workbook (when shared-file (str " (`" shared-file "`)")) "

"
                                   "- **Source:** " source "
- **Refreshed:** " refresh "
- **Sheet:** " sheet
                                   "; **key column:** " key-column "
"
                                   (when-not (str/blank? one-more-thing) (str "- " one-more-thing "
"))
                                   "
| column | type | description |
|---|---|---|
"
                                   (str/join "
" (for [c columns]
    (row (:column-id c) (some-> (:type c) name)
         (str (when (:optional? c) "(optional) ") (:description c)))))
                                   "
")))
                  "
"))
           (when gates
             (str "## Where a person decides

"
                  (if (seq (:decisions gates))
                    (str "| decision | who | when | sees | hands back |
|---|---|---|---|---|
"
                         (str/join "
" (for [d (:decisions gates)]
    (row (:decision-id d) (:who d) (some-> (:when d) name) (:sees d) (:hands-back d))))
                         "
")
                    "No gates: the scheduler runs from the workbooks as they are.
")
                  (when-not (str/blank? (:one-more-thing gates)) (str "
" (:one-more-thing gates) "
"))
                  "
"))
           (when outs
             (str "## What it puts out

"
                  "| report | for | form | content |
|---|---|---|---|
"
                  (str/join "
" (for [r (:reports outs)]
    (row (:report-id r) (:audience r) (some-> (:form r) name) (:content r))))
                  "
"
                  (when-not (str/blank? (:one-more-thing outs)) (str "
" (:one-more-thing outs) "
"))))))))

(defn write-repo!
  "Write the repository's files from the DPO's solution and the generic resources, make the Python
   environment, compute the seed's expected result and the template workbooks, and finish README.md.
   Nothing is committed or recorded; returns the absolute directory."
  [pid {:keys [dpo-id dir app-name title solver config os]}]
  (let [sol (solution-for-deployment pid dpo-id)
        dir (.getCanonicalFile (io/file dir))
        versions (tool-versions)
        config (merge default-config (operations-config pid dpo-id) {:title title :solver solver} config)
        subst {:title title :app_name app-name :project_name (pdb/get-project-name pid) :solver solver
               :os (name os) :minizinc_version (:minizinc versions) :python_version (:python versions)}]
    (.mkdirs dir)
    (doseq [f (.listFiles (io/file dir "tests" "fixtures"))] (io/delete-file f true))
    (doseq [f generic-files]
      (let [target (io/file dir f)]
        (io/make-parents target)
        (spit target (fill (resource-text f) subst))
        (when (executable-files f) (.setExecutable target true false))))
    (doseq [[f content] (cond-> {"model/model.mzn"    (:solution/code sol)
                                 "adapter.py"         (:solution/pre-processing-code sol)
                                 "post/report.py"     (:solution/post-processing-code sol)
                                 "seed/instance.json" (:solution/data sol)
                                 "config.toml"        (toml-str config)}
                          (operations-markdown pid dpo-id) (assoc "OPERATIONS.md" (operations-markdown pid dpo-id)))]
      (let [target (io/file dir f)]
        (io/make-parents target)
        (spit target content)))
    (log! :info (str "Deployment files written to " dir "; making the Python environment."))
    (sh! dir "python3" "-m" "venv" ".venv")
    (sh! dir (python dir) "-m" "pip" "install" "--quiet" "--disable-pip-version-check" "-r" "requirements.txt")
    (sh! dir (python dir) "run.py" "--write-expected")
    (sh! dir (python dir) "run.py" "--make-templates")
    (let [inputs-md (:out (sh! dir (python dir) "run.py" "--describe-inputs"))
          readme (io/file dir "README.md")]
      (spit readme (fill (slurp readme) {:inputs inputs-md})))
    (assoc versions :dir dir :config config)))

(defn generate!
  "Generate a repository for the users from DPO dpo-id, commit it, and record the deployment.
   opts: :dpo-id (required), :app-name (kebab-case, default <pid>-scheduler), :title (default from
   app-name), :dir (default <deployments-dir>/<app-name>), :os (default :linux), :solver (default
   mzn/default-solver), :config (overrides of default-config, the :operations/cadence ASCR and the time base),
   :source (who asked; default :repl).
   Generating again under an app-name that already has a deployment regenerates that repository (a
   new commit on it) and updates that deployment record rather than making a second one.
   Returns the :deployment/id."
  [pid {:keys [dpo-id app-name title dir os solver config source]
        :or {os :linux source :repl}}]
  (let [dpo-id   (long dpo-id)
        app-name (or app-name (str (name pid) "-scheduler"))
        existing (first (filter #(= app-name (:deployment/app-name %)) (pdb/get-deployments pid)))
        title    (or title (:deployment/title existing) (->> (str/split app-name #"-") (map str/capitalize) (str/join " ")))
        dir      (or dir (:deployment/repo-path existing) (io/file @deployments-dir app-name))
        solver   (or solver mzn/default-solver)
        {:keys [dir config minizinc python]}
        (write-repo! pid {:dpo-id dpo-id :dir dir :app-name app-name :title title :solver solver :config config :os os})]
    (when-not (.isDirectory (io/file dir ".git"))
      (git dir "init" "-q" "-b" "main"))
    (git dir "add" "-A")
    (git dir "-c" "user.name=schedTBD" "-c" "user.email=schedtbd@localhost" "commit" "-q" "--allow-empty"
         "-m" (str (if existing "Regenerate " "Generate ") app-name " from DPO " dpo-id "\n\nschedTBD project " (name pid) "; MiniZinc " minizinc ", Python " python "."))
    (let [commit (str/trim (:out (git dir "rev-parse" "HEAD")))
          record (cond-> #:deployment{:app-name app-name :title title :repo-path (str dir)
                                      :source-DPO dpo-id :os os :solver solver :status :generated
                                      :config (pr-str config) :commit commit}
                   minizinc (assoc :deployment/minizinc-version minizinc)
                   python   (assoc :deployment/python-version python))
          id (if existing
               (do (pdb/update-deployment! pid (:deployment/id existing) record) (:deployment/id existing))
               (pdb/put-deployment! pid record))]
      (pdb/add-step! pid {:step/action-type :edit-deployment :step/status :completed
                          :step/action-data (pr-str {:operation "generate" :deployment/id id :DPO-id dpo-id :commit commit :source source})})
      (log! :info (str "Deployment " id (if existing " regenerated at " " generated at ") dir " (" commit ")."))
      id)))

(defn install!
  "Run the repository's install.sh (Python environment, template workbooks, desktop launcher,
   self-tests) on this computer and record the outcome. Returns the install output."
  [pid deployment-id & {:keys [source] :or {source :repl}}]
  (let [{:deployment/keys [repo-path]} (or (pdb/get-deployment pid deployment-id)
                                           (throw (ex-info (str "No deployment " deployment-id) {:pid pid})))
        {:keys [exit out err]} (sh/sh "./install.sh" :dir repo-path)
        ok? (zero? exit)]
    (pdb/update-deployment! pid deployment-id {:deployment/status (if ok? :verified :installed)})
    (pdb/add-step! pid {:step/action-type :edit-deployment :step/status (if ok? :completed :failed)
                        :step/action-data (pr-str {:operation "install" :deployment/id deployment-id :exit exit :source source
                                                   :note (if ok? "install.sh ran and the self-tests passed" (str "install.sh exit " exit ": " (str/trim err)))})})
    (str out (when-not (str/blank? err) (str "\n--- stderr ---\n" err)))))

(defn verify!
  "Run the repository's self-tests; record and return the result."
  [pid deployment-id & {:keys [source] :or {source :repl}}]
  (let [{:deployment/keys [repo-path]} (pdb/get-deployment pid deployment-id)
        {:keys [exit out err]} (sh/sh (python repo-path) "-m" "unittest" "discover" "-s" "tests" :dir repo-path)
        ok? (zero? exit)]
    (when ok? (pdb/update-deployment! pid deployment-id {:deployment/status :verified}))
    (pdb/add-step! pid {:step/action-type :edit-deployment :step/status (if ok? :completed :failed)
                        :step/action-data (pr-str {:operation "verify" :deployment/id deployment-id :exit exit :source source})})
    {:ok? ok? :output (str out err)}))

(defn update-files!
  "Write files (a map of repository-relative path to content) into the deployment's repository and
   commit them with message; record the new commit on the deployment and as a step. This is the one
   way the repository changes after generation, so the orchestrator always knows what the users have.
   Returns the commit hash, or nil when the files were already as given."
  [pid deployment-id files message & {:keys [source] :or {source :repl}}]
  (let [{:deployment/keys [repo-path]} (or (pdb/get-deployment pid deployment-id)
                                           (throw (ex-info (str "No deployment " deployment-id) {:pid pid})))
        dir (io/file repo-path)]
    (doseq [[f content] files]
      (let [target (io/file dir f)]
        (io/make-parents target)
        (spit target content)
        (when (executable-files f) (.setExecutable target true false))))
    (git dir "add" "-A")
    (when-not (str/blank? (:out (git dir "status" "--porcelain")))
      (git dir "-c" "user.name=schedTBD" "-c" "user.email=schedtbd@localhost" "commit" "-q" "-m" message)
      (let [commit (str/trim (:out (git dir "rev-parse" "HEAD")))]
        (pdb/update-deployment! pid deployment-id {:deployment/commit commit :deployment/status :generated})
        (pdb/add-step! pid {:step/action-type :edit-deployment :step/status :completed
                            :step/action-data (pr-str {:operation "update" :deployment/id deployment-id :commit commit
                                                       :files (vec (keys files)) :message message :source source})})
        (log! :info (str "Deployment " deployment-id " updated (" commit "): " message))
        commit))))

(defn refresh-generic!
  "Bring the repository's generic files (the pipeline, not the project's model, adapter, post-processor
   or README) up to the current resources, as one commit. Returns the commit hash or nil."
  [pid deployment-id & {:keys [source] :or {source :repl}}]
  (let [{:deployment/keys [app-name title]} (pdb/get-deployment pid deployment-id)
        subst {:title title :app_name app-name :minizinc_version (:minizinc (tool-versions))}
        files (into {} (for [f generic-files :when (not= f "README.md")]
                         [f (fill (resource-text f) subst)]))]
    (update-files! pid deployment-id files "Update the generic pipeline files from schedTBD" :source source)))

(defn deploy!
  "generate! then install!. Returns {:deployment/id id :install <install.sh output>}."
  [pid opts]
  (let [id (generate! pid opts)]
    {:deployment/id id :install (install! pid id :source (:source opts :repl))}))

;;; ------------------------------ Running it on the shop's workbooks ------------------------------
(defn shared-workbooks-dir
  "The workbooks the expert shared (project files of purpose :input-workbook), copied under their own
   names into the repository's inputs/, so a run from the desktop icon reads the same workbooks the
   deployed run did. Same-named workbooks there are replaced. Nil when none were shared."
  [pid repo-path]
  (let [files (pdb/get-project-files pid :input-workbook)]
    (when (seq files)
      (let [dir (io/file repo-path "inputs")]
        (.mkdirs dir)
        (doseq [{:keys [path] :project-file/keys [name]} files]
          (io/copy (io/file path) (io/file dir name)))
        (.getCanonicalPath dir)))))

(defn- slurp-if [f] (when (.exists f) (slurp f)))

(defn latest-run
  "What the newest run under runs/ left behind: {:dir :report :problems :decisions :html?}, or nil."
  [repo-path]
  (let [latest (io/file repo-path "runs" "latest")]
    (when (.exists latest)
      (let [dir (.getCanonicalFile latest)]
        {:dir (str dir)
         :report (slurp-if (io/file dir "report.txt"))
         :problems (slurp-if (io/file dir "INPUT-PROBLEMS.txt"))
         :decisions (slurp-if (io/file dir "DECISIONS-NEEDED.txt"))
         :html? (.exists (io/file dir "report.html"))}))))

(def exit-meaning
  {0 :planned 2 :input-problems 3 :decisions-needed 4 :no-plan 5 :failed})

(defn run!
  "Run the pipeline (run.py) in the deployment's repository, on inputs-dir (default: the repository's own
   inputs/, after shared-workbooks-dir has copied the workbooks the expert shared into it), optionally with a
   planning start date. Records a step and, when a plan was produced, asserts the claim
   (deployed <dpo-id> <deployment-id>): the stop signal of the :operations conversation.
   Returns {:exit :outcome :run <latest-run> :stdout :stderr}."
  [pid deployment-id & {:keys [inputs-dir planning-start source] :or {source :repl}}]
  (let [{:deployment/keys [repo-path source-DPO]} (or (pdb/get-deployment pid deployment-id)
                                                      (throw (ex-info (str "No deployment " deployment-id) {:pid pid})))
        inputs-dir (or inputs-dir (shared-workbooks-dir pid repo-path))
        args (cond-> [(python repo-path) "run.py"]
               inputs-dir     (into ["--inputs" inputs-dir])
               planning-start (into ["--planning-start" planning-start]))
        {:keys [exit out err]} (apply sh/sh (concat args [:dir repo-path]))
        outcome (get exit-meaning exit :failed)
        run (latest-run repo-path)]
    (pdb/add-step! pid {:step/action-type :edit-deployment :step/status (if (#{0 2 3} exit) :completed :failed)
                        :step/action-data (pr-str (cond-> {:operation "run" :deployment/id deployment-id :exit exit :outcome outcome :source source}
                                                    inputs-dir (assoc :inputs inputs-dir)
                                                    (:dir run) (assoc :run-dir (:dir run))))})
    (when (and (zero? exit) (not-any? #(and (seq? %) (= 'deployed (first %))) (pdb/get-claims pid)))
      (pdb/add-claim! pid (list 'deployed source-DPO deployment-id))
      (log! :info (str "Claim (deployed " source-DPO " " deployment-id ") asserted for " pid ".")))
    {:exit exit :outcome outcome :run run :stdout out :stderr err}))

(defn status
  "The deployment as recorded, its repository's recent history, and what its newest run left behind."
  [pid deployment-id]
  (let [{:deployment/keys [repo-path] :as d} (or (pdb/get-deployment pid deployment-id)
                                                 (throw (ex-info (str "No deployment " deployment-id) {:pid pid})))
        log (try (:out (git repo-path "log" "--oneline" "-n" "10")) (catch Exception e (.getMessage e)))]
    {:deployment d
     :git-log (str/trim (or log ""))
     :files (->> (file-seq (io/file repo-path)) (filter #(.isFile %))
                 (map #(str (.relativize (.toPath (io/file repo-path)) (.toPath %))))
                 (remove #(re-find #"^(\.venv|\.git|runs|__pycache__)/" %)) sort vec)
     :shared-workbooks (mapv :project-file/name (pdb/get-project-files pid :input-workbook))
     :latest-run (latest-run repo-path)}))
