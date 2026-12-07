(ns sched-tbd.tools.edit-dpo.core
  "Orchestrator tools for managing Development Plan Objects (DPOs). Adapted from sched6.tools.edit-dpo.edit-dpo-core,
   without DPAOs: a DPO cites no DPAO, and its maturity class is given rather than inferred from one."
  (:require
   [malli.core :as m]
   [malli.error :as me]
   [malli.json-schema :as mjson]
   [mount.core :as mount :refer [defstate]]
   [sched-tbd.json :as json]
   [sched-tbd.mcp-core :as mcore]
   [sched-tbd.mcp-util :as mutil]
   [sched-tbd.project-db :as pdb]
   [sched-tbd.tool-system :as ts]
   [sched-tbd.tools.minizinc.core :as mzn]
   [sched-tbd.schema :as schema]
   [sched-tbd.util :refer [log!]]))

(def tool-types [:edit-DPO])
(apply ts/ported-tool! tool-types)

;;; ==================== Flattened EditDPO Schema ====================
;;; The LLM passes simple parameters; we assemble the canonical DPO structure server-side.

(def EditDPO
  (m/schema
   [:map {:closed true :description "Parameters to the 'edit_DPO' tool"}
    ts/project-id-entry
    [:operation {:description "One of: create, modify, delete"} [:enum :create :modify :delete]]
    ;; Create parameters
    [:maturity_class {:optional true :description "Optional for create and modify: development (the default), pedagogical (a teaching example, not a candidate solution) or production"} [:enum :development :pedagogical :production]]
    [:description {:optional true :description "Required for create, optional for modify: what this DPO achieves"} :string]
    [:ascr_refs {:optional true :description "Required for create: vector of DS-id strings that founded this DPO (e.g., [\"process/flow-shop\"])"} [:vector :string]]
    [:observations {:optional true :description "Required for create: what was observed that motivated this DPO"} :string]
    [:code {:optional true :description "Optional: MiniZinc or other solution code"} :string]
    [:data {:optional true :description "Optional: the instance the code runs on, preferably a JSON object (MiniZinc reads it directly), else .dzn. New code on modify keeps the DPO's data unless data is given too."} :string]
    [:code_execution {:optional true :description "Optional: output from running the code"} :string]
    [:post_processing_code {:optional true :description "Optional: Python :post-processing stage — reads {instance, status, message, solution} as JSON on stdin and prints the user-facing report (real dates, recourse instructions). sched-tbd runs it and records its output."} :string]
    [:pre_processing_code {:optional true :description "Optional: Python :pre-processing stage (the adapter a deployment runs): turns the shop's workbooks into the model's instance. Must define CONTRACT, build, seed, needs_decision, timeline and hour_to_datetime; see edit_deployment."} :string]
    [:time_base {:optional true :description "How the solution counts time. Should be given for every non-pedagogical solution; must agree with the :process/work-patterns ASCR."}
     [:map {:closed true}
      [:unit {:description "working-hours (hours of the shifts only), calendar-hours, working-days, shifts or slots"} [:enum :working-hours :calendar-hours :working-days :shifts :slots]]
      [:shift_start_hour {:optional true :description "the hour (0-23) the first shift starts"} :int]
      [:shift_hours {:optional true :description "working hours per working day the model counts"} number?]
      [:working_days {:optional true :description "days with work, e.g. [\"Mon\", \"Tue\", \"Wed\", \"Thu\", \"Fri\"]"} [:vector :string]]
      [:calendar_aware {:optional true :description "true when the model itself carries the calendar (per-day capacity, holidays, overtime as decisions); false when the post-processor maps working time to dates"} :boolean]
      [:overtime {:optional true :description "what the model assumes about overtime: 'never' (default) or how it is bounded and priced"} :string]]]
    ;; Modify/Delete parameter
    [:DPO_id {:optional true :description "Required for modify/delete: the DPO/id to operate on"} :int]]))

;;; ==================== Helper Functions ====================

(defn- next-version
  "Increment a version string like '1.0.0' -> '1.0.1'"
  [version-str]
  (if-let [[_ major minor patch] (re-matches #"(\d+)\.(\d+)\.(\d+)" (or version-str "0.0.0"))]
    (str major "." minor "." (inc (parse-long patch)))
    "1.0.0"))

(defn- time-base->db
  "The :DPO/time-base object from the tool's time_base parameter."
  [{:keys [unit shift_start_hour shift_hours working_days calendar_aware overtime]}]
  (cond-> {:time-base/unit unit}
    shift_start_hour          (assoc :time-base/shift-start-hour (long shift_start_hour))
    shift_hours               (assoc :time-base/shift-hours (double shift_hours))
    (seq working_days)        (assoc :time-base/working-days (vec working_days))
    (boolean? calendar_aware) (assoc :time-base/calendar-aware? calendar_aware)
    overtime                  (assoc :time-base/overtime overtime)))

;;; ==================== Create DPO ====================

(defn create-dpo
  "Create a DPO from flattened parameters. Assembles the canonical nested structure."
  [pid {:keys [maturity_class description ascr_refs observations code data code_execution
               post_processing_code pre_processing_code time_base]}]
  (let [dpo-id (long (inc (pdb/max-id pid :DPO/id)))
        solution-id (long (inc (pdb/max-id pid :solution/id)))
        maturity-class (or maturity_class :development)
        technology-type :minizinc
        ;; Build founding-info with ASCR refs
        ;; Note: Datahike schema uses ascr-refs (plural) with cardinality/many
        founding-info {:founding-info/observed observations
                       :founding-info/ascr-refs (mapv keyword ascr_refs)}
        ;; Build solution if we have processing code and/or a post-processing stage
        solution (when (or code post_processing_code pre_processing_code)
                   (cond-> {:solution/id solution-id
                            :solution/technology-type (or technology-type :minizinc)
                            :solution/version "1.0.0"
                            :solution/referring-dpo dpo-id}
                     code                      (assoc :solution/code code)
                     data                      (assoc :solution/data data)
                     code_execution            (assoc :solution/code-execution code_execution)
                     pre_processing_code       (assoc :solution/pre-processing-code pre_processing_code)
                     post_processing_code      (assoc :solution/post-processing-code post_processing_code
                                                      :solution/post-processing-language :python)))
        ;; Assemble the full DPO
        DPO (cond-> {:DPO/id dpo-id
                     :DPO/description description
                     :DPO/founding-info founding-info}
              maturity-class (assoc :DPO/maturity-class maturity-class)
              solution (assoc :DPO/solution solution)
              time_base (assoc :DPO/time-base (time-base->db time_base)))]
    ;; Validate and store
    (if (m/validate schema/DPO DPO)
      (do (pdb/put-DPO! pid DPO)
          {:status :success :DPO/id dpo-id :operation "create"})
      (let [err (me/humanize (m/explain schema/DPO DPO))]
        (log! :warn (str "Invalid DPO in edit_DPO (create): " err))
        {:status :error :message (str "Invalid DPO: " err)}))))

;;; ==================== Modify DPO ====================

(defn modify-dpo
  "Modify an existing DPO. description, code, data, code_execution, pre_processing_code, post_processing_code
   and time_base can be modified. New code makes a new solution, which keeps the old one's data, pre- and
   post-processor unless they are given too."
  [pid dpo-id {:keys [maturity_class description code data code_execution post_processing_code pre_processing_code time_base]}]
  (if-let [DPO (pdb/get-DPO pid (long dpo-id))]
    (let [;; Update description if provided
          DPO (if description
                (assoc DPO :DPO/description description)
                DPO)
          DPO (if maturity_class
                (assoc DPO :DPO/maturity-class maturity_class)
                DPO)
          DPO (if time_base
                (assoc DPO :DPO/time-base (time-base->db time_base))
                DPO)
          ;; Update solution: new code = new solution entity; execution/post-processing-only = update in-place
          DPO (if (or code code_execution data post_processing_code pre_processing_code)
                (let [existing-solution (:DPO/solution DPO)
                      tech-type (or (:solution/technology-type existing-solution) :minizinc)
                      updated-solution
                      (if code
                        ;; New code -> create a NEW solution entity (old one becomes orphan)
                        (let [new-id (long (inc (pdb/max-id pid :solution/id)))]
                          (cond-> (merge (select-keys existing-solution [:solution/data
                                                                         :solution/pre-processing-code
                                                                         :solution/post-processing-code
                                                                         :solution/post-processing-language])
                                         {:solution/id new-id
                                          :solution/technology-type tech-type
                                          :solution/code code
                                          :solution/version "1.0.0"
                                          :solution/referring-dpo (long dpo-id)})
                            data                      (assoc :solution/data data)
                            code_execution            (assoc :solution/code-execution code_execution)
                            pre_processing_code       (assoc :solution/pre-processing-code pre_processing_code)
                            post_processing_code      (assoc :solution/post-processing-code post_processing_code
                                                             :solution/post-processing-language :python)))
                        ;; No new code -> update existing solution in-place
                        (let [solution-id (long (or (:solution/id existing-solution)
                                                    (inc (pdb/max-id pid :solution/id))))
                              new-version (next-version (:solution/version existing-solution))]
                          (cond-> (or existing-solution
                                      {:solution/id solution-id
                                       :solution/technology-type tech-type
                                       :solution/referring-dpo (long dpo-id)})
                            data                      (assoc :solution/data data)
                            code_execution            (assoc :solution/code-execution code_execution)
                            pre_processing_code       (assoc :solution/pre-processing-code pre_processing_code)
                            post_processing_code      (assoc :solution/post-processing-code post_processing_code
                                                             :solution/post-processing-language :python)
                            true                      (assoc :solution/version new-version))))]
                  (assoc DPO :DPO/solution updated-solution))
                DPO)]
      ;; Validate and store
      (if (m/validate schema/DPO DPO)
        (do (pdb/put-DPO! pid DPO)
            {:status :success :DPO/id dpo-id :operation "modify"})
        {:status :error
         :message (str "Invalid DPO: " (me/humanize (m/explain schema/DPO DPO)))}))
    {:status :error
     :message (str "No DPO with DPO/id = " dpo-id " in edit_DPO (modify)")}))

;;; ==================== Delete DPO ====================

(defn delete-dpo [pid id]
  (if (pdb/delete-DPO! pid id)
    {:status :success :DPO/id id :operation "delete"}
    {:status :error
     :message (str "No DPO with DPO/id = " id " in edit_DPO (delete)")}))

;;; ==================== Tool System Methods ====================

(defmethod ts/tool-description :edit-DPO [_]
  (str
   "Create, modify or delete a Development Plan Object (DPO).\n"
   "\n"
   "// CREATE - system assembles full structure from these parameters:\n"
   "edit_DPO({\n"
   "  operation: 'create',\n"
   "  maturity_class: 'pedagogical',               // Optional: development (default), pedagogical or production\n"
   "  description: 'Pedagogical MiniZinc...',      // Required: what this DPO achieves\n"
   "  ascr_refs: ['process/flow-shop'],            // Required: DS-ids that founded this\n"
   "  observations: 'Flow-shop ASCR reveals...',   // Required: what motivated this DPO\n"
   "  code: '% MiniZinc code here...',             // Optional: :processing solution code\n"
   "  data: '{\"Job\": [{\"e\": \"J1\"}], ...}',     // Optional: the instance, preferably JSON\n"
   "  code_execution: 'Output from solver...',     // Optional: :processing execution output\n"
   "  post_processing_code: 'import json, sys...', // Optional: Python :post-processing stage\n"
   "  pre_processing_code: 'CONTRACT = {...}',     // Optional: Python :pre-processing stage (the deployment's adapter)\n"
   "  time_base: {unit: 'working-hours', shift_start_hour: 7, shift_hours: 8, working_days: ['Mon','Tue','Wed','Thu','Fri'],\n"
   "              calendar_aware: false, overtime: 'never'}  // How the solution counts time; see below\n"
   "})\n"
   "\n"
   "// Every non-pedagogical solution counts time in SOME unit, and the adapter, post-processor, charts and the deployment's\n"
   "// config.toml all depend on it, so say what it is in time_base. It must agree with the :process/work-patterns ASCR\n"
   "// (run that DS before the first solution DPO). A uniform pattern with overtime never assumed suits unit working-hours with\n"
   "// calendar_aware false (the post-processor maps hours to dates). A pattern that varies (seasonal second shift,\n"
   "// Saturday overtime as a decision, holidays inside the horizon, per-day capacity rows) wants calendar_aware true:\n"
   "// per-day capacity in the model, zero on non-working days, overtime as bounded, priced decision variables.\n"
   "\n"
   "// A composite DPO carries both a :processing (MiniZinc) stage and a :post-processing (Python)\n"
   "// stage; the post-processing renders real dates / recourse instructions from the solve.\n"
   "// Keep the instance in data, not in the model, so the same model and post-processor run on any instance.\n"
   "// The post-processor reads JSON on stdin and prints the report on stdout:\n"
   "//   {\"instance\": <data>, \"status\": \"success\" | \"unsatisfiable\" | \"timeout\" | \"error\",\n"
   "//    \"message\": <solver message>, \"solution\": <the model's output variables, or null>}\n"
   "// It must work for ANY instance, and when there is no solution: an overloaded instance is when\n"
   "// recourse advice matters most. Never hard-code the test instance's jobs, dates or results.\n"
   "// sched-tbd runs the model on data, then the post-processor, records both outputs, and returns the report.\n"
   "\n"
   "// The :pre-processing stage is the adapter a DEPLOYMENT runs: workbooks the shop keeps in, the model's instance out.\n"
   "// It is only needed once the pilot rehearsal has passed and the :operations conversation has settled the input\n"
   "// workbooks. It must define CONTRACT, build(inputs, cfg), seed(instance, cfg), needs_decision(inputs, cfg),\n"
   "// timeline(instance, solution, cfg) and hour_to_datetime(h, instance, cfg, end=False); edit_deployment's\n"
   "// description gives the contract. sched-tbd does not run it here; edit_deployment generate does, in the repository.\n"
   "\n"
   "// MODIFY - update maturity_class, description, code, data, code_execution, pre_processing_code, post_processing_code or time_base\n"
   "edit_DPO({\n"
   "  operation: 'modify',\n"
   "  DPO_id: 1,\n"
   "  code: '% revised MiniZinc...'                // At least one of: description, code, data, code_execution, pre_processing_code, post_processing_code, time_base\n"
   "})\n"
   "\n"
   "// DELETE\n"
   "edit_DPO({\n"
   "  operation: 'delete',\n"
   "  DPO_id: 1\n"
   "})\n"
   "\n"
   "Notes:\n"
   "- DPO/id and solution/id are auto-assigned on create\n"
   "- maturity_class defaults to development; technology-type is minizinc\n"
   "- solution/version is auto-managed (1.0.0 on create, increments on modify)\n"
   "- new code on modify keeps the DPO's data, pre- and post-processor unless you give them too\n"
   "━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━\n"))

(defmethod ts/tool-schema :edit-DPO [_]
  (mjson/transform EditDPO))

(defmethod ts/validate-inputs :edit-DPO [_ inputs]
  (let [{:keys [operation maturity_class description ascr_refs observations
                code data code_execution post_processing_code pre_processing_code time_base DPO_id] :as decoded}
        (m/decode EditDPO inputs json/mcp-json2clj)]
    (if (not (m/validate EditDPO decoded))
      {:valid? false :error (str (me/humanize (m/explain EditDPO decoded)))}
      (case operation
        :create (cond
                  (nil? description)   {:valid? false :error "description is required for create"}
                  (empty? ascr_refs)   {:valid? false :error "ascr_refs is required for create (vector of DS-id strings)"}
                  (nil? observations)  {:valid? false :error "observations is required for create"}
                  :else {:valid? true})
        :modify (cond
                  (nil? DPO_id)                                   {:valid? false :error "DPO_id is required for modify"}
                  (not (or maturity_class description code code_execution data post_processing_code pre_processing_code time_base)) {:valid? false :error "At least one of maturity_class, description, code, data, code_execution, pre_processing_code, post_processing_code or time_base required for modify"}
                  :else {:valid? true})
        :delete (cond
                  (nil? DPO_id) {:valid? false :error "DPO_id is required for delete"}
                  :else {:valid? true})))))

(defmethod ts/execute-tool :edit-DPO [_ inputs]
  (try
    (let [{:keys [project_id operation maturity_class description ascr_refs observations
                  code data code_execution post_processing_code pre_processing_code time_base DPO_id]}
          (m/decode EditDPO inputs json/mcp-json2clj)
          pid (ts/project-pid project_id)
          ;; An adapter-only change does not touch what the model and post-processor produce; nothing to rerun.
          run-solution (fn [{:keys [status] :as outcome}]
                         (if (and (= :success status) (or code data code_execution post_processing_code (= operation :create)))
                           (assoc outcome :post-result (mzn/run-dpo-solution! pid (:DPO/id outcome)))
                           outcome))]
      (case operation
        :create (let [outcome (create-dpo pid (cond-> {:maturity_class maturity_class
                                                       :description description
                                                       :ascr_refs ascr_refs
                                                       :observations observations
                                                       :code code
                                                       :code_execution code_execution
                                                       :pre_processing_code pre_processing_code
                                                       :post_processing_code post_processing_code
                                                       :time_base time_base}
                                                data   (assoc :data data)))]
                  (when (= :success (:status outcome))
                    (pdb/add-step! pid {:step/action-type :edit-DPO
                                        :step/action-data (str {:operation "create" :DPO/id (:DPO/id outcome)})}))
                  (run-solution outcome))
        :modify (run-solution
                 (modify-dpo pid DPO_id {:maturity_class maturity_class
                                         :description description
                                         :code code
                                         :data data
                                         :code_execution code_execution
                                         :pre_processing_code pre_processing_code
                                         :post_processing_code post_processing_code
                                         :time_base time_base}))
        :delete (delete-dpo pid DPO_id)))
    (catch Exception e
      (log! :error (str "Error in edit_DPO: " (.getMessage e)))
      {:error (.getMessage e)
       :status :error})))

(defmethod ts/format-results :edit-DPO [_ {:keys [status message operation post-result] :DPO/keys [id]}]
  (if (= status :error)
    {:result [(str "Error in edit_DPO: " message)]
     :error true}
    {:result [(str "edit_DPO " operation " on DPO/id = " id " was successful.\n"
                   (when post-result
                     (str "sched-tbd ran the model on the DPO's data (solver status: " (name (:mzn-status post-result))
                          "), then its post-processor. "
                          (if (= :success (:status post-result)) "The report:\n" "")
                          (mzn/post-result-text post-result) "\n"))
                   "You can see results with db_query (use pull syntax for full entities).")]
     :error false}))

(defstate edit-DPO-tools
  :start (mutil/add-tools    @mcore/mcp-server-atm tool-types)
  :stop  (mutil/remove-tools @mcore/mcp-server-atm tool-types))
