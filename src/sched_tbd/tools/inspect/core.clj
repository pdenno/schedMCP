(ns sched-tbd.tools.inspect.core
  "The set_project_summary tool and inspect-project, an overview of a project for agents (the tech-savvy reviewer).
   Adapted from sched6.tools.inspect.inspect-core; sched6's inspect_project tool (with DPAOs, lint and conformance
   checking) is not ported."
  (:require
   [clojure.pprint :refer [cl-format]]
   [mount.core :refer [defstate]]
   [sched-tbd.json :as json]
   [sched-tbd.mcp-core :as mcore]
   [sched-tbd.mcp-util :as mutil]
   [sched-tbd.project-db :as pdb]
   [sched-tbd.sutil :as sutil]
   [sched-tbd.system-db :as sdb]
   [sched-tbd.tool-system :as ts]
   [sched-tbd.tools.orch.ds-util :as dsu]))

(def ^:diag diag (atom nil))

(def tool-types [:set-project-summary])
(apply ts/ported-tool! tool-types)

(defn elide-dpo
  "The DPO with its code, data and post-processor shortened."
  [dpo]
  (let [elide-in (fn [m path n] (if (get-in m path) (update-in m path #(sutil/elide % n)) m))]
    (-> dpo
        (elide-in [:DPO/solution :solution/code] 100)
        (elide-in [:DPO/solution :solution/data] 200)
        (elide-in [:DPO/solution :solution/post-processing-code] 100)
        (elide-in [:DPO/solution :solution/pre-processing-code] 100))))

(defn inspect-project
  "An overview of the project: its summary, ASCRs (completed and in progress), DS not yet started,
   question topics of parametric DS, DPOs, SASTs, deployments and steps."
  [pid]
  (let [ascrs (pdb/get-ASCR-summaries pid)
        {completed true in-progress false} (group-by #(boolean (:ascr/completed? %)) ascrs)
        started (set (map :ascr/ds-id ascrs))
        challenges (->> (pdb/unify-claim pid '(challenge-def ?term ?def))
                        (map #(update-keys % keyword))
                        (mapv (fn [{:keys [?term ?def]}] (cl-format nil "~A: ~A" ?term ?def))))
        dpos (mapv elide-dpo (pdb/get-DPOs pid))
        sasts (pdb/get-SASTs pid)
        deployments (mapv #(select-keys % [:deployment/id :deployment/app-name :deployment/repo-path :deployment/source-DPO
                                           :deployment/os :deployment/status :deployment/commit :deployment/created])
                          (pdb/get-deployments pid))
        topics (dsu/available-question-topics pid)
        steps (pdb/get-steps pid)]
    (cond-> {:project-id pid
             :project-name (pdb/get-project-name pid)
             :project-summary (pdb/get-project-summary pid)
             :ASCR-completed (vec completed)
             :ASCR-in-progress (vec in-progress)
             :DS-not-started (->> (sdb/system-DS?) (remove started) sort vec)}
      (seq challenges)  (assoc :production-challenges challenges)
      (seq topics)      (assoc :question-topics topics)
      (seq dpos)        (assoc :DPOs dpos)
      (seq sasts)       (assoc :SASTs sasts)
      (seq deployments) (assoc :deployments deployments)
      (seq steps)       (assoc :steps steps))))

;;; ========================= set-project-summary tool ================================
(defmethod ts/tool-description :set-project-summary [_]
  (str "Set the project summary: a description of the project (typically two paragraphs: the company and its products, "
       "then the scheduling problem and what they hope for) that informs the work of the interviewer, surrogate and reviewer agents "
       "of delegate_DS_interview and discuss_with_expert."))

(defmethod ts/tool-schema :set-project-summary [_]
  {:type "object"
   :properties {:project_id {:type "string" :description "The project ID"}
                :project_description {:type "string" :description "A description of the project"}}
   :required ["project_id" "project_description"]})

(defmethod ts/validate-inputs :set-project-summary [_ inputs]
  (if (and (string? (:project_id inputs)) (string? (:project_description inputs)))
    {:valid? true}
    {:valid? false :error "project_id and project_description (strings) are required."}))

(defmethod ts/execute-tool :set-project-summary
  [_ {:keys [project_id project_description]}]
  (try
    (let [pid (ts/project-pid project_id)]
      (pdb/put-project-summary! pid project_description)
      {:status "success"
       :result {:project-id pid
                :summary-set? true
                :summary-length (count project_description)}})
    (catch Exception e
      {:status "error"
       :message (str "Error setting the project summary: " (.getMessage e))})))

(defmethod ts/format-results :set-project-summary [_ result]
  (if (= "error" (:status result))
    {:result [(str "Error: " (:message result))]
     :error true}
    {:result [(json/write-str (:result result))]
     :error false}))

(defstate inspect-tools
  :start (mutil/add-tools    @mcore/mcp-server-atm tool-types)
  :stop  (mutil/remove-tools @mcore/mcp-server-atm tool-types))
