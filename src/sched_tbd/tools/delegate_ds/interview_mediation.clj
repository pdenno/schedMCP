(ns sched-tbd.tools.delegate-ds.interview-mediation
  "Deterministic mediation layer for the stateful interviewer agent of delegate_DS_interview.
   Implements say_to_expert, submit_scr and request_exit. Adapted from sched6.interviewing.interview-mediation.

   Differences from sched6: messages go into the conversation named by the DS's namespace (cid), from :system
   (the interviewer) with :message/pursuing-DS = the ascr-id; surrogate projects are answered by the sched6-style
   surrogate agent (sched-tbd.tools.discuss.surrogate-agent), other projects by the human at the Expert Panel."
  (:require
   [clojure.java.io :as io]
   [malli.core :as m]
   [malli.error :as me]
   [sched-tbd.json :as json]
   [sched-tbd.project-db :as pdb]
   [sched-tbd.system-db :as sdb]
   [sched-tbd.sutil :refer [elide]]
   [sched-tbd.tools.discuss.surrogate-agent :as sur-agent]
   [sched-tbd.tools.orch.ds-util :as dsu]
   [sched-tbd.util :refer [log!]]
   [sched-tbd.ws :as ws]))

(defn load-interviewer-prompts
  "Load the interviewer-agent prompt."
  []
  (let [f (io/file "resources/agents/interviewer-agent.md")]
    (if (.exists f)
      (slurp f)
      (do (log! :warn "Interviewer prompt not found: resources/agents/interviewer-agent.md")
          ""))))

(defn ascr-cid
  "The conversation of a DS (or ASCR): its namespace, e.g. :process for :process/warm-up."
  [ascr-id]
  (keyword (namespace ascr-id)))

(defn ensure-conversation!
  "Make the DS's conversation active, so that the Expert Panel shows it."
  [pid ascr-id]
  (let [cid (ascr-cid ascr-id)]
    (pdb/ensure-conversation! pid cid)
    (pdb/put-active-cid! pid cid)
    cid))

(defn say-to-expert
  "Convey text to the project's expert and return the response.
   A surrogate project is answered by its agent; any other project by the human at the Expert Panel
   (which connects to the websocket as client-id = (name pid)). Either way the interviewer agent just blocks here."
  [{:keys [pid ascr-id]} text]
  (let [surrogate? (pdb/surrogate-project? pid)
        cid (ascr-cid ascr-id)
        qid (pdb/add-msg! {:pid pid :cid cid :from :system :content text :pursuing-DS ascr-id})
        result (if surrogate?
                 (sur-agent/run-surrogate pid text nil)
                 (try {:response (:text (ws/ask-expert! (name pid) text))}
                      (catch Throwable e {:error (.getMessage e)})))]
    (if-let [err (:error result)]
      (str "Error: " err)
      (let [response (str (:response result))]
        (pdb/add-msg! {:pid pid :cid cid :from (if surrogate? :surrogate :human) :answers-question qid
                       :content response :pursuing-DS ascr-id})
        (log! :info (str "Expert response: " (elide response 200)))
        response))))

(declare submit-scr)

(def say-to-expert-schema
  {:type :object
   :description "Convey text (often a question) to the expert. Returns the expert's response."
   :properties {:text {:type :string :description "The question or message to send to the expert."}}
   :required [:text]})

(def submit-scr-schema
  {:type :object
   :description "Submit a Schema-Conforming Response (SCR) derived from the expert's answer. Returns ASCR, budget, status (continue|complete|exhausted) or course-correction."
   :properties {:scr {:type :object
                      :description "The SCR object conforming to the Discovery Schema, capturing information from the expert's response."}}
   :required [:scr]})

(defn ds-acceptable?
  "Argument can be an SCR or ASCR. Return a map with keys
      :valid? - whether the object has the shape required by the DS (though it might be missing required keys).
      :errors - what is wrong with it (other than missing required keys).
      :to-do  - the paths that still need to be realized in the ASCR.
   A DS without a Malli schema (:data/orm) accepts anything."
  [ds-id obj]
  (if-let [schema (sdb/get-DS-malli-schema ds-id)]
    (let [explanation (or (m/explain schema obj) {:errors []})
          explanation-bad    (update explanation :errors (fn [errs] (remove #(= (:type %) :malli.core/missing-key) errs)))
          explanation-benign (update explanation :errors (fn [errs] (filter #(= (:type %) :malli.core/missing-key) errs)))]
      {:valid? (-> explanation-bad :errors empty?)
       :errors (when (seq (:errors explanation-bad)) (me/humanize explanation-bad))
       :to-do  (when (seq (:errors explanation-benign)) (me/humanize explanation-benign))})
    {:valid? true}))

(defn interviewer-tools
  "Build tool registration maps for the interviewer agent. Tools close over the context."
  [{:keys [pid ds-id ascr-id] :as _context}]
  [{:name "say_to_expert"
    :description "Convey text (often a question) to the expert. Returns the expert's response. Use this to ask the expert questions."
    :schema say-to-expert-schema
    :tool-fn (fn [_ args callback]
               (let [text (get args :text (get args "text" ""))
                     resp (say-to-expert {:pid pid :ascr-id ascr-id} text)]
                 (callback (str resp) false)))}

   {:name "submit_scr"
    :description "Submit a Schema-Conforming Response (SCR) derived from the expert's answer. Call when you have extracted information from the expert's response. Returns ascr, budget, status (continue|complete|exhausted) or course-correction."
    :schema submit-scr-schema
    :tool-fn (fn [_ args callback]
               (log! :info (str "submit_scr called with keys: " (keys args)))
               (try
                 (let [scr (get args :scr (get args "scr"))
                       scr (dsu/decode-scr ds-id scr)
                       {:keys [ascr budget status to-do] :as result} (submit-scr {:pid pid :ds-id ds-id :ascr-id ascr-id} scr)]
                   (log! :info (str "submit_scr result status: " status))
                   ;; Attach the SCR to the expert's latest answer.
                   (when (#{:completed :continue :exhausted} status)
                     (pdb/put-msg-SCR! pid (ascr-cid ascr-id) scr))
                   (cond
                     (nil? result)               (callback "Error: submit-scr returned nil. Check SCR structure." true)
                     (:course-correction result) (callback (:course-correction result) false)
                     :else                       (callback (json/write-str
                                                            {:ascr ascr
                                                             :budget budget
                                                             :to-do (str to-do)
                                                             :errors (str (:errors result))
                                                             :status (name status)})
                                                           false)))
                 (catch Exception e
                   (log! :error (str "submit_scr tool-fn exception: " (.getMessage e)))
                   (callback (str "Error in submit_scr: " (.getMessage e)) true))))}

   {:name "request_exit"
    :description "Checks whether the agent should be allowed to exit"
    :schema {:type :object :properties {} :required []}
    :tool-fn (fn [_ _args callback]
               (log! :info "request_exit called")
               (let [{:ascr/keys [budget-left completed? dstruct]} (pdb/get-ASCR pid ascr-id)
                     dstruct (or dstruct {})]
                 (if (or completed?
                         (-> (or budget-left 1.0) pos? not)
                         (dsu/ds-complete? ds-id dstruct))
                   (callback "Yes, you can exit now." false)
                   (callback (str "No, you cannot exit yet. The ASCR is not complete: " (:to-do (ds-acceptable? ds-id dstruct))) false))))}])

(defn submit-scr
  "Validate the SCR and, if acceptable, combine it into the ASCR and decrement the budget.
   Returns map with :ascr, :budget, :status (:continue | :completed | :fix-scr-and-resubmit | :exhausted) :to-do :errors."
  [{:keys [pid ds-id ascr-id]} scr]
  (let [{:ascr/keys [budget-left dstruct]} (pdb/get-ASCR pid ascr-id)
        ascr-map (or dstruct {})
        budget-left (or budget-left 1.0)
        scr-stripped (dsu/strip-annotations scr)
        new-ascr (dsu/ds-combine ds-id scr-stripped ascr-map)
        completed? (boolean (dsu/ds-complete? ds-id new-ascr))
        scr-acceptable? (ds-acceptable? ds-id scr)
        new-acceptable? (ds-acceptable? ds-id new-ascr)
        budget-decrement (or (:budget-decrement (sdb/get-DS-instructions ds-id)) 0.05)
        new-budget (- budget-left budget-decrement)
        status (cond completed?                         :completed,
                     (not (:valid? scr-acceptable?))    :fix-scr-and-resubmit
                     (pos? new-budget)                  :continue,
                     :else                              :exhausted)]
    (cond
      (and (:valid? scr-acceptable?)
           (:valid? new-acceptable?))   (do (pdb/put-ASCR! pid ascr-id new-ascr)
                                            (pdb/put-ASCR-budget-left! pid ascr-id new-budget)
                                            (cond-> {:ascr new-ascr :budget new-budget :status status}
                                              (not completed?) (assoc :to-do (:to-do new-acceptable?))))

      (-> scr-acceptable? :valid? not)  {:ascr ascr-map :budget budget-left :status status
                                         :errors (:errors scr-acceptable?)}

      :else                             {:ascr ascr-map :budget budget-left :status :fix-scr-and-resubmit
                                         :errors (:errors new-acceptable?)})))
