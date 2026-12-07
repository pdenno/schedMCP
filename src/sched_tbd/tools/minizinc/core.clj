(ns sched-tbd.tools.minizinc.core
  "Core MiniZinc execution and data formatting functionality: the mzn_run_model and mzn_format_data tools.
   Adapted from sched6.tools.minizinc.minizinc-core."
  (:require
   [clojure.java.io :as io]
   [clojure.java.shell :as sh]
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
   [sched-tbd.schema :as schema]
   [sched-tbd.tool-system :as ts]
   [sched-tbd.tools.python.core :as pyc]
   [sched-tbd.sutil :as sutil]
   [sched-tbd.util :refer [log!]]))

(def tool-types [:mzn-run-model :mzn-format-data])
(apply ts/ported-tool! tool-types)

(def default-solver
  "Current solvers are cp-sat, gecode, and chuffed."
  "cp-sat")

(def minizinc-path
  (or (System/getenv "MINIZINC_PATH")
      "/opt/minizinc/current/bin/minizinc"))

(def minizinc-solver-path
  "Path to MiniZinc solver configurations directory.
   Derived from MINIZINC_PATH or set explicitly via MZN_SOLVER_PATH."
  (or (System/getenv "MZN_SOLVER_PATH")
      (when-let [mzn-path (System/getenv "MINIZINC_PATH")]
        ;; Derive from MINIZINC_PATH: /opt/minizinc/current/bin/minizinc -> /opt/minizinc/current/share/minizinc/solvers
        (-> mzn-path
            (str/replace "/bin/minizinc" "/share/minizinc/solvers")))
      "/opt/minizinc/current/share/minizinc/solvers"))

(def minizinc-stdlib-dir
  "Path to MiniZinc standard library directory (without /std suffix - MiniZinc adds it).
   Derived from MINIZINC_PATH."
  (when-let [mzn-path (System/getenv "MINIZINC_PATH")]
    ;; Derive: /opt/minizinc/current/bin/minizinc -> /opt/minizinc/current/share/minizinc
    (str/replace mzn-path "/bin/minizinc" "/share/minizinc")))

(def default-time-limit 30000)

;;;-------- Data Formatting --------

(defn mzn-stringify-scalar
  "Format a scalar value for MiniZinc syntax"
  [x]
  (cond
    (string? x) (str "\"" x "\"")
    (keyword? x) (name x)
    (boolean? x) (if x "true" "false")
    :else (str x)))

(defn mzn-stringify-array
  "Format a 1D array for MiniZinc syntax: [1, 2, 3]"
  [arr]
  (str "[" (str/join ", " (map mzn-stringify-scalar arr)) "]"))

(defn mzn-stringify-2d-array
  "Format a 2D array for MiniZinc syntax: [|1, 2|3, 4|]"
  [arr]
  (str "[|" (str/join "|" (map #(str/join ", " (map mzn-stringify-scalar %)) arr)) "|]"))

(defn format-mzn-data
  "Convert Clojure data structures to MiniZinc .dzn syntax.
   data-map: {:task-count 5 :durations [1 2 3] :matrix [[1 2][3 4]]}
   Returns string suitable for .dzn file"
  [data-map]
  (str/join "\n"
            (for [[k v] data-map]
              (let [var-name (-> k name (str/replace "-" "_"))]
                (cond
                  (and (sequential? v) (sequential? (first v)))
                  (str var-name " = " (mzn-stringify-2d-array v) ";")

                  (sequential? v)
                  (str var-name " = " (mzn-stringify-array v) ";")

                  :else
                  (str var-name " = " (mzn-stringify-scalar v) ";"))))))

;;;-------- File Management --------

(defn write-temp-file
  "Write content to a temporary file with given extension.
   Returns the File object"
  [content extension]
  (let [temp-file (java.io.File/createTempFile "schedmcp_" extension)]
    (spit temp-file content)
    temp-file))

(defn json-instance?
  "True when MiniZinc data is a JSON instance rather than .dzn. MiniZinc reads either, choosing by
   the file extension."
  [data]
  (and (string? data) (str/starts-with? (str/triml data) "{")))

;;;-------- MiniZinc Execution --------

(defn parse-mzn-output
  "Parse MiniZinc JSON output into structured format"
  [output]
  (try
    (let [solution-strs (str/split output #"----------")
          solutions (mapv #(json/read-str (str/trim %) :key-fn keyword)
                          (filter #(str/starts-with? (str/trim %) "{") solution-strs))]
      solutions)
    (catch Exception e
      (log! :warn (str "Failed to parse MiniZinc output: " (.getMessage e)))
      [])))

(defn categorize-result
  "Categorize MiniZinc result based on output and exit code"
  [exit-code stdout stderr]
  (cond
    (not= 0 exit-code)
    {:status :error
     :message (or stderr "MiniZinc execution failed")
     :exit-code exit-code}

    (str/includes? stdout "=====UNSATISFIABLE=====")
    {:status :unsatisfiable
     :message "No solution exists for the given constraints"
     :solutions []}

    (str/includes? stdout "=====UNBOUNDED=====")
    {:status :unbounded
     :message "Optimization problem is unbounded"
     :solutions []}

    (str/includes? stdout "=====UNKNOWN=====")
    {:status :timeout
     :message "Solver timed out before finding solution"
     :solutions []}

    :else
    (let [solutions (parse-mzn-output stdout)]
      {:status :success
       :message (str "Found " (count solutions) " solution(s)")
       :solutions solutions})))

;;; (minizinc/run-minizinc {:mzn-code "var 1..10: x; var 1..10: y; constraint x + y = 15; solve satisfy;"})
(defn run-minizinc
  "Execute MiniZinc in 'output-mode'=json with the given model and data.

   Options:
   - :mzn-code - MiniZinc model code (string)
   - :dzn-data - MiniZinc data, .dzn or a JSON instance (string, optional)
   - :solver - Solver name (see default-solver above)
   - :time-limit - Time limit in milliseconds (default: 30000)
   - :num-solutions - Number of solutions to find (default: all for satisfaction, 1 for optimization)

   Returns:
   {:status :success/:error/:timeout/:unsatisfiable/:unbounded
    :message string
    :solutions vector-of-maps
    :statistics {:time-ms number}}"
  [{:keys [mzn-code dzn-data solver time-limit num-solutions]}]
  (log! :info (str "---- run-minizinc time-limit: " time-limit "\nmzn-code: " mzn-code "\n\n dzn-data: " dzn-data "\n"))
  (let [solver (or solver default-solver)
        time-limit (or time-limit default-time-limit)
        mzn-file (write-temp-file mzn-code ".mzn")
        dzn-file (when dzn-data (write-temp-file dzn-data (if (json-instance? dzn-data) ".json" ".dzn")))
        mzn-path (.getAbsolutePath mzn-file)
        dzn-path (when dzn-file (.getAbsolutePath dzn-file))

        args (cond-> [minizinc-path
                      "--output-mode" "json"
                      "--solver" solver
                      "--time-limit" (str time-limit)]
               num-solutions (conj "-n" (str num-solutions))
               dzn-path (conj "--data" dzn-path)
               true (conj mzn-path))

        ;; Set MZN_SOLVER_PATH and MZN_STDLIB_DIR so MiniZinc finds solvers and stdlib
        env (cond-> (merge (into {} (System/getenv))
                           {"MZN_SOLVER_PATH" minizinc-solver-path})
              minizinc-stdlib-dir (assoc "MZN_STDLIB_DIR" minizinc-stdlib-dir))

        start-time (System/currentTimeMillis)
        result (apply sh/sh (concat args [:env env]))
        elapsed (- (System/currentTimeMillis) start-time)]

    (try
      (.delete mzn-file)
      (when dzn-file (.delete dzn-file))
      (catch Exception e
        (log! :warn (str "Failed to delete temp files: " (.getMessage e)))))

    (let [categorized (categorize-result (:exit result) (:out result) (:err result))]
      (assoc categorized :statistics {:time-ms elapsed}))))

;;;-------- Post-processing and the solution pipeline --------

(defn post-processor-input
  "What a post-processor reads on stdin: the instance, the solver's status and message, and its best
   (last) solution, which is null when the solver found none. A post-processor must handle that case:
   an instance with no feasible schedule is when recourse advice matters most."
  [instance-data {:keys [status message solutions]}]
  {:instance (when (json-instance? instance-data) (json/read-str instance-data))
   :status   (name (or status :error))
   :message  message
   :solution (peek (vec solutions))})

(defn run-post-processor
  "Run Python post-processor code, in data/project-repositories/<pid>/<sub-dir>, on mzn-result, the
   result of running mzn-code on instance-data. The model and instance are written beside it, so the
   directory holds everything needed to run the solution again. Returns the python-core/run-script result."
  [pid sub-dir post-code mzn-code instance-data mzn-result]
  (let [dir (pyc/work-dir pid sub-dir)]
    (spit (io/file dir "model.mzn") mzn-code)
    (when instance-data
      (spit (io/file dir (if (json-instance? instance-data) "instance.json" "instance.dzn")) instance-data))
    (pyc/run-script {:code post-code :dir dir :script-name "post_process.py"
                     :stdin-str (json/write-str (post-processor-input instance-data mzn-result) json/pretty-mapper)})))

(defn run-pipeline
  "Run a solution's stages on one instance: MiniZinc on instance-data, then, when post-code is given,
   the Python post-processor on MiniZinc's result, in data/project-repositories/<pid>/<sub-dir>.
   mzn-opts are those of run-minizinc, with :instance-data in place of :dzn-data.
   Returns {:mzn-result <run-minizinc result>, :post-result <python-core/run-script result or nil>}."
  [pid sub-dir {:keys [mzn-code instance-data post-code] :as mzn-opts}]
  (let [mzn-result (run-minizinc (-> mzn-opts (dissoc :instance-data :post-code) (assoc :dzn-data instance-data)))]
    {:mzn-result  mzn-result
     :post-result (when post-code
                    (run-post-processor pid sub-dir post-code mzn-code instance-data mzn-result))}))

(defn python-post-processor
  "The Python post-processor code of a solution, or nil. Solutions from before 2026-10 may carry a
   Clojure one, which cannot be run."
  [solution]
  (when (= :python (:solution/post-processing-language solution))
    (:solution/post-processing-code solution)))

(defn dpo-sub-dir [dpo-id] (str "dpo-" dpo-id))

(defn post-result-text
  "A post-processor run as text: its report, or how it failed (keeping the end of the traceback)."
  [{:keys [status out err exit]}]
  (let [tail (fn [s n] (if (> (count s) n) (str "..." (subs s (- (count s) n))) s))]
    (case status
      :success out
      :timeout (str "POST-PROCESSOR TIMED OUT. " err)
      (str "POST-PROCESSOR FAILED (exit " exit "):\n" (tail err 2000)
           (when-not (str/blank? out) (str "\nIts output before failing:\n" (sutil/elide out 1000)))))))

(defn code-execution-str
  "What :solution/code-execution records of a run-minizinc result."
  [mzn-result]
  (pr-str (select-keys mzn-result [:status :message :solutions :statistics])))

(defn run-dpo-solution!
  "Run DPO dpo-id's solution on its stored instance -- the model, then its Python post-processor --
   and record what they really produced on the solution, replacing any output the caller supplied.
   Returns the post-processor's run-script result with :mzn-status added, or nil when the solution
   has no Python post-processor."
  [pid dpo-id]
  (let [dpo (pdb/get-DPO pid dpo-id)
        {:solution/keys [code data] :as solution} (:DPO/solution dpo)]
    (when-let [post-code (and code (python-post-processor solution))]
      (let [{:keys [mzn-result post-result]} (run-pipeline pid (dpo-sub-dir dpo-id)
                                                           {:mzn-code code :instance-data data :post-code post-code})]
        (pdb/put-DPO! pid (update dpo :DPO/solution assoc
                                  :solution/code-execution (code-execution-str mzn-result)
                                  :solution/post-processing-execution (post-result-text post-result)))
        (assoc post-result :mzn-status (:status mzn-result))))))

;;;-------- Template Population --------

(defn populate-template
  "Populate a MiniZinc template with values from a substitution map.
   template: string with placeholders like $$TASK-LIST$$
   subs: {:task-list \"Task1, Task2\" :duration-array \"[1, 2, 3]\"}

   Returns populated template string"
  [template subs]
  (reduce (fn [text [k v]]
            (let [placeholder (str "$$" (-> k name str/upper-case (str/replace "-" "-")) "$$")]
              (str/replace text placeholder (str v))))
          template
          subs))

;;;----- Solution persistence for background results -----
(defn persist-mzn-solution!
  "Create a Solution object from a MiniZinc result and write it to the DPO.
   The old :DPO/solution becomes an orphan in Datahike, queryable via :solution/referring-dpo.
   The new solution keeps the old one's post-processor; a Python one is run on the result.
   Returns that post-processor's run-script result, or nil."
  [pid dpo-id mzn-code dzn-data result]
  (when-let [dpo (pdb/get-DPO pid dpo-id)]
    (let [solution-id (long (inc (pdb/max-id pid :solution/id)))
          old-solution (:DPO/solution dpo)
          post-code (python-post-processor old-solution)
          post-result (when post-code
                        (run-post-processor pid (dpo-sub-dir dpo-id) post-code mzn-code dzn-data result))
          solution (cond-> (merge {:solution/id solution-id
                                   :solution/technology-type :minizinc
                                   :solution/code mzn-code
                                   :solution/code-execution (code-execution-str result)
                                   :solution/referring-dpo (long dpo-id)}
                                  (select-keys old-solution [:solution/post-processing-code :solution/post-processing-language]))
                     dzn-data    (assoc :solution/data dzn-data)
                     post-result (assoc :solution/post-processing-execution (post-result-text post-result)))
          updated-dpo (assoc dpo :DPO/solution solution)]
      (if (m/validate schema/DPO updated-dpo)
        (do (pdb/put-DPO! pid updated-dpo)
            (log! :info (str "Persisted solution " solution-id " on DPO " dpo-id " (" (:status result) ")")))
        (log! :error (str "Invalid DPO after adding solution: "
                          (me/humanize (m/explain schema/DPO updated-dpo)))))
      post-result)))

;;;----- Run MiniZinc Tool -----
(defmethod ts/tool-description :mzn-run-model [_]
  (str "Execute a MiniZinc model with optional data file.\n"
       "Runs the solver and returns solutions or error information.\n"
       "Use this for testing constraint models, generating example schedules, or validating problem formulations.\n"
       "For modeling patterns (e.g. sequence-dependent setup) or if you run into problems, read the MCP resource MINIZINC_MODELING_AND_DEBUGGING.md\n"
       "Give the instance as instance_json (preferred: MiniZinc reads JSON data directly) or as dzn_data, not both.\n"
       "When background=true, dpo_id is required. The result is written to the DPO as a Solution object.\n"
       "With dpo_id, the DPO keeps its Python post-processor, which is run on the result; its report is returned too.\n"
       "You do not need to call edit_DPO afterward if the result is acceptable — it is already recorded."))

(def MznRunModel
  (m/schema
   [:map {:closed true :description "Parameters to the mzn_run_model tool"}
    [:project_id {:optional true :description "The project ID. Required with dpo_id."} :string]
    [:mzn_code {:description "The MiniZinc model code (.mzn content)"} :string]
    [:instance_json {:optional true :description "Optional instance data as a JSON object, e.g. {\"Job\": [{\"e\": \"J1\"}, {\"e\": \"J2\"}], \"hours\": [8, 5]}. Enum values are written {\"e\": \"Name\"}."} :string]
    [:dzn_data {:optional true :description "Optional MiniZinc data file content (.dzn format)"} :string]
    [:solver {:optional true :description "Solver to use (default: cp-sat, alternatives: gecode and chuffed)"} :string]
    [:time_limit {:optional true :description "Time limit in milliseconds (default: 30000)"} number?]
    [:num_solutions {:optional true :description "Maximum number of solutions to return (optional)"} number?]
    [:background {:optional true :description "If true, run solver in background thread and return promise ID immediately"} :boolean]
    [:dpo_id {:optional true :description "DPO ID to store the solution on. Required when background=true."} :int]]))

(defmethod ts/tool-schema :mzn-run-model [_]
  (mjson/transform MznRunModel))

(defmethod ts/validate-inputs :mzn-run-model [_ inputs]
  (let [decoded (m/decode MznRunModel inputs json/mcp-json2clj)]
    (cond
      (not (m/validate MznRunModel decoded))
      {:valid? false :error (str (me/humanize (m/explain MznRunModel decoded)))}

      (and (:dpo_id decoded) (not (:project_id decoded)))
      {:valid? false :error "project_id is required with dpo_id"}

      (and (:background decoded) (not (:dpo_id decoded)))
      {:valid? false :error "dpo_id is required when background=true"}

      (and (:instance_json decoded) (:dzn_data decoded))
      {:valid? false :error "Give instance_json or dzn_data, not both"}

      :else {:valid? true})))

(defmethod ts/execute-tool :mzn-run-model [_ inputs]
  (let [{:keys [project_id mzn_code instance_json dzn_data solver time_limit num_solutions background dpo_id]}
        (m/decode MznRunModel inputs json/mcp-json2clj)
        dzn_data (or instance_json dzn_data)
        pid (when project_id (ts/project-pid project_id))
        mzn-opts {:mzn-code mzn_code :dzn-data dzn_data :solver solver
                  :time-limit time_limit :num-solutions num_solutions}]
    (log! :info (str "Executing MiniZinc model" (when background " (background)")
                     (when dpo_id (str " for DPO " dpo_id))))
    (if background
      (let [step-id (pdb/add-step! pid {:step/action-type :mzn-background :step/status :pending
                                        :step/action-data (str {:DPO-id dpo_id})})]
        (-> (p/future (run-minizinc mzn-opts))
            (p/catch (fn [err]
                       (log! :error (str "Background MiniZinc error: " (.getMessage err)))
                       (pdb/finish-step! pid step-id :failed {:DPO-id dpo_id :error (.getMessage err)})
                       nil))
            (p/then (fn [result]
                      (when result
                        (persist-mzn-solution! pid dpo_id mzn_code dzn_data result)
                        (pdb/finish-step! pid step-id :completed {:DPO-id dpo_id :status (:status result)})))))
        {:status :submitted :dpo-id dpo_id :step-id step-id})
      ;; Synchronous path
      (try
        (let [result (run-minizinc mzn-opts)
              post-result (when dpo_id
                            (persist-mzn-solution! pid dpo_id mzn_code dzn_data result))]
          (cond-> result
            post-result (update :message str "\n\nThe DPO's post-processor ran on this result. Its report:\n"
                                (post-result-text post-result))))
        (catch Exception e
          (log! :error (str "MiniZinc execution failed: " (.getMessage e)))
          {:status :error
           :message (.getMessage e)
           :solutions []})))))

(defmethod ts/format-results :mzn-run-model [_ result]
  (let [{:keys [status message solutions statistics dpo-id step-id]} result]
    (case status
      :submitted
      {:result [(str "Background solver started for DPO " dpo-id " as step " step-id "."
                     "\nThe solution is written to the DPO when complete. Poll orch_get_progress:"
                     " the step's status goes from pending to completed or failed.")]
       :error false}

      :success
      {:result [(str message "\n\nSolutions:\n" (pr-str solutions)
                     "\n\nExecution time: " (:time-ms statistics) "ms")]
       :error false}

      :unsatisfiable
      {:result [(str "UNSATISFIABLE: " message)]
       :error false}

      :timeout
      {:result [(str "TIMEOUT: " message
                     "\nExecution time: " (:time-ms statistics) "ms")]
       :error false}

      :unbounded
      {:result [(str "UNBOUNDED: " message)]
       :error false}

      :error
      {:result [(str "ERROR: " message)]
       :error true})))

;;;-===================== Tool system methods ========================
(defmethod ts/tool-description :mzn-format-data [_]
  "Convert Clojure data structures to MiniZinc .dzn file format. Takes a map of variable names to values and returns properly formatted MiniZinc data declarations.")

(def MznFormatData
  (m/schema
   [:map {:closed true :description "Parameters to the mzn_format_data tool"}
    [:data_map {:description "Map of variable names (keywords/strings) to values (numbers, strings, arrays, or 2D arrays)"}
     :map]]))

(defmethod ts/tool-schema :mzn-format-data [_]
  (mjson/transform MznFormatData))

(defmethod ts/validate-inputs :mzn-format-data [_ inputs]
  (let [decoded (m/decode MznFormatData inputs json/mcp-json2clj)]
    (if (m/validate MznFormatData decoded)
      {:valid? true}
      {:valid? false :error (str (me/humanize (m/explain MznFormatData decoded)))})))

(defmethod ts/execute-tool :mzn-format-data [_ inputs]
  (let [{:keys [data_map]} (m/decode MznFormatData inputs json/mcp-json2clj)]
    (log! :info "Formatting MiniZinc data")
    (try
      {:status :success
       :formatted-data (format-mzn-data data_map)}
      (catch Exception e
        (log! :error (str "MiniZinc data formatting failed: " (.getMessage e)))
        {:status :error
         :message (.getMessage e)}))))

(defmethod ts/format-results :mzn-format-data [_ result]
  (if (= :error (:status result))
    {:result [(str "ERROR: " (:message result))]
     :error true}
    {:result [(:formatted-data result)]
     :error false}))

(defstate minizinc-tools
  :start (mutil/add-tools    @mcore/mcp-server-atm tool-types)
  :stop  (mutil/remove-tools @mcore/mcp-server-atm tool-types))
