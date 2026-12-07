(ns sched-tbd.tools.edit-sast.core
  "Orchestrator/agent tool for creating and tagging Scheduling Action Sentence Types (SASTs).
   A SAST is a :primary action (realized as MiniZinc decision variables, :processing) or a
   :recourse lever the scheduler recommends when objectives can't be met (contact customer,
   split lot, authorize overtime; realized advisorily in :post-processing).
   Adapted from sched6.tools.edit-sast.edit-sast-core; takes project_id."
  (:require
   [malli.core :as m]
   [malli.error :as me]
   [malli.json-schema :as mjson]
   [mount.core :refer [defstate]]
   [sched-tbd.json :as json]
   [sched-tbd.mcp-core :as mcore]
   [sched-tbd.mcp-util :as mutil]
   [sched-tbd.project-db :as pdb]
   [sched-tbd.tool-system :as ts]
   [sched-tbd.util :refer [log!]]))

(def tool-types [:edit-SAST])
(apply ts/ported-tool! tool-types)

;;; ==================== Flattened EditSAST Schema ====================

(def EditSAST
  (m/schema
   [:map {:closed true :description "Parameters to the 'edit_SAST' tool"}
    ts/project-id-entry
    [:operation {:description "One of: add, modify"} [:enum :add :modify]]
    ;; Add parameters
    [:sentence {:optional true :description "Required for add: imperative sentence template, e.g. 'Treat job $JOB as priority until $DATE' or 'When ship date > promise + 30d, flag: contact customer $CUSTOMER'"} :string]
    [:type {:optional true :description "Required for add: :primary (core action, MiniZinc decision variables) or :recourse (advisory lever - contact customer, split lot, overtime). No other types; presentation/reporting is a DPO post-processing concern, not a SAST."} [:enum :primary :recourse]]
    [:processing_stage {:optional true :description "Required for add: :pre-processing, :processing, or :post-processing. :recourse SASTs are typically :post-processing."} [:enum :pre-processing :processing :post-processing]]
    ;; Modify parameters
    [:SAST_id {:optional true :description "Required for modify: the SAST/id to update"} :int]
    [:status {:optional true :description "Modify: :active, :retracted, :superseded, or :pedagogical"} [:enum :active :retracted :superseded :pedagogical]]
    [:superseded_by {:optional true :description "Modify: the SAST/id that supersedes this one (use with status :superseded)"} :int]
    ;; Shared
    [:remarks {:optional true :description "Optional note about the SAST or the rationale for the change"} :string]
    [:reason {:optional true :description "Required to retract or supersede a :primary SAST (they are load-bearing for the DPO chain)"} :string]]))

;;; ==================== Operations ====================

(defn add-sast
  "Add a SAST. pdb/add-SAST! validates it against schema/SAST and refuses an active duplicate; either
   refusal comes back here as an :error result rather than a thrown exception."
  [pid {:keys [sentence type processing_stage remarks]}]
  (try
    (let [sast-id (pdb/add-SAST! pid {:sentence sentence
                                      :type type
                                      :processing-stage processing_stage
                                      :remarks remarks
                                      :status :active
                                      :source :edit-SAST-tool})]
      {:status :success :SAST/id sast-id :operation "add"})
    (catch clojure.lang.ExceptionInfo e
      (let [{:keys [duplicate-of]} (ex-data e)]
        {:status :error
         :message (if duplicate-of
                    (str (.getMessage e) " (SAST " duplicate-of "). To change it, use operation modify on that SAST.")
                    (.getMessage e))}))))

(defn modify-sast
  "Modify an existing SAST. Guards against silently retracting/superseding a :primary SAST
   (which the DPO chain depend on) unless a `reason` is supplied."
  [pid sast-id {:keys [status type processing_stage remarks superseded_by reason]}]
  (let [existing (some #(when (= (:SAST/id %) sast-id) %) (pdb/get-SASTs pid))]
    (cond
      (nil? existing)
      {:status :error :message (str "No SAST with SAST/id = " sast-id)}

      (and (= :primary (:SAST/type existing))
           (#{:retracted :superseded} status)
           (nil? reason))
      {:status :error
       :message (str "SAST " sast-id " is :primary; retracting/superseding it requires a `reason` "
                     "(primary SASTs are load-bearing for the DPO chain).")}

      :else
      (let [updates (cond-> {}
                      status              (assoc :status status)
                      type                (assoc :type type)
                      processing_stage    (assoc :processing-stage processing_stage)
                      superseded_by       (assoc :superseded-by superseded_by)
                      (or remarks reason) (assoc :remarks (or remarks reason)))]
        (pdb/modify-SAST! pid sast-id updates)
        {:status :success :SAST/id sast-id :operation "modify"}))))

;;; ==================== Tool System Methods ====================

(defmethod ts/tool-description :edit-SAST [_]
  (str
   "Add or tag a Scheduling Action Sentence Type (SAST).\n"
   "\n"
   "// ADD\n"
   "edit_SAST({\n"
   "  operation: 'add',\n"
   "  sentence: 'When projected ship > promise + 30d, flag: contact customer $CUSTOMER',\n"
   "  type: 'recourse',                 // 'primary' (MiniZinc decision vars) or 'recourse' (advisory lever); no other types\n"
   "  processing_stage: 'post-processing',   // pre-processing | processing | post-processing\n"
   "  remarks: 'Surfaced when the expert said they would call the customer.'\n"
   "})\n"
   "\n"
   "// MODIFY (status, type, processing_stage, remarks, superseded_by)\n"
   "edit_SAST({ operation: 'modify', SAST_id: 3, processing_stage: 'post-processing' })\n"
   "\n"
   "Notes:\n"
   "- :primary = core scheduling actions realized as MiniZinc decision variables (:processing).\n"
   "- :recourse = levers the scheduler recommends when objectives can't be met (contact customer, split lot, overtime); realized advisorily in :post-processing.\n"
   "- Retracting/superseding a :primary SAST requires a `reason` (they are load-bearing).\n"))

(defmethod ts/tool-schema :edit-SAST [_]
  (mjson/transform EditSAST))

(defmethod ts/validate-inputs :edit-SAST [_ inputs]
  (let [{:keys [operation sentence type processing_stage SAST_id] :as decoded}
        (m/decode EditSAST inputs json/mcp-json2clj)]
    (if (not (m/validate EditSAST decoded))
      {:valid? false :error (str (me/humanize (m/explain EditSAST decoded)))}
      (case operation
        :add (cond
               (nil? sentence)         {:valid? false :error "sentence is required for add"}
               (nil? type)             {:valid? false :error "type is required for add (:primary or :recourse)"}
               (nil? processing_stage) {:valid? false :error "processing_stage is required for add"}
               :else {:valid? true})
        :modify (cond
                  (nil? SAST_id) {:valid? false :error "SAST_id is required for modify"}
                  :else {:valid? true})))))

(defmethod ts/execute-tool :edit-SAST [_ inputs]
  (try
    (let [{:keys [project_id operation sentence type processing_stage SAST_id status superseded_by remarks reason]}
          (m/decode EditSAST inputs json/mcp-json2clj)
          pid (ts/project-pid project_id)
          outcome (case operation
                    :add (add-sast pid {:sentence sentence :type type
                                        :processing_stage processing_stage :remarks remarks})
                    :modify (modify-sast pid SAST_id {:status status :type type
                                                      :processing_stage processing_stage
                                                      :remarks remarks :superseded_by superseded_by
                                                      :reason reason}))]
      (when (and (= :success (:status outcome)) (= :modify operation)) ; add-SAST! records its own step
        (pdb/add-step! pid {:step/action-type :edit-SAST
                            :step/action-data (str {:operation "modify" :SAST/id (:SAST/id outcome) :source :edit-SAST-tool})}))
      outcome)
    (catch Exception e
      (log! :error (str "Error in edit_SAST: " (.getMessage e)))
      {:error (.getMessage e) :status :error})))

(defmethod ts/format-results :edit-SAST [_ {:keys [status message operation] :SAST/keys [id]}]
  (if (= status :error)
    {:result [(str "Error in edit_SAST: " message)]
     :error true}
    {:result [(str "edit_SAST " operation " on SAST/id = " id " was successful.")]
     :error false}))

(defstate edit-SAST-tools
  :start (mutil/add-tools    @mcore/mcp-server-atm tool-types)
  :stop  (mutil/remove-tools @mcore/mcp-server-atm tool-types))
