(ns sched-tbd.project-db
  "Database functions for projects - includes backup/restore for schema migrations"
  (:require
   [clojure.edn :as edn]
   [clojure.core.unify :as u]
   [clojure.java.io :as io]
   [clojure.pprint :refer [pprint]]
   [clojure.set]
   [clojure.string :as str]
   [datahike.api :as d]
   [datahike.pull-api :as dp]
   [malli.core :as m]
   [malli.error :as me]
   [mount.core :as mount :refer [defstate]]
   [promesa.exec :as px]
   [sched-tbd.embeddings :as emb]
   [sched-tbd.schema :as schema :refer [project-schema-key?]]
   [sched-tbd.sutil :as sutil :refer [connect-atm mocking? resolve-db-id shadow-pid]]
   [sched-tbd.system-db :as sdb]
   [sched-tbd.util :as util :refer [log! now]]))

(def ^:diag diag (atom nil))

;;; Throughout this file, variables named pid are project IDs (a keyword) and variables named cid are conversations IDs #{:process, :data, :resources, :optimality}.

(defn project-exists?
  "If a project with argument :project/id (a keyword) exists, return the root entity ID of the project
   (the entity id of the map containing :project/id in the database named by the argumen pid)."
  ([pid] (project-exists? pid nil))
  ([pid warn?]
   (let [pid (if @mocking? (shadow-pid pid) pid)]
     (assert (keyword? pid))
     (let [res (and (some #(= % pid) (sutil/db-ids))
                    (d/q '[:find ?e .
                           :in $ ?pid
                           :where
                           [?e :project/id ?pid]]
                         @(connect-atm pid) pid))]
       (when (and warn? (not res))
         (log! :warn (str "No project found for pid = " pid)))
       res))))

(defn ^:admin get-project
  "Return the project structure.
   Throw an error if :error is true (default) and project does not exist."
  [pid & {:keys [drop-set error?]
          :or {drop-set #{:db/id} error? true}}]
  (let [conn (connect-atm pid :error? error?)]
    (when-let [eid (project-exists? pid)]
      (resolve-db-id {:db/id eid} conn :drop-set drop-set))))

;;; Not yet implemented
(defn update-ascr!
  "Update the aggregate schema-conforming response."
  [_pid _cid _ds-id]
  nil)
;;; --------------------------------------- Messages ---------------------------------------------------------------------
(declare get-conversation)

(defn message-exists?
  "Return the :db/id if a message with the argument coordinates is found."
  [pid cid mid]
  (d/q '[:find ?eid .
         :in $ ?cid ?mid
         :where
         [?c :conversation/id ?cid]
         [?c :conversation/messages ?eid]
         [?eid :message/id ?mid]]
       @(connect-atm pid) cid mid))

(defn max-msg-id
  "Return the current highest message ID used in the project."
  [pid]
  (let [ids (d/q '[:find [?msg-id] :where [_ :message/id ?msg-id]] @(connect-atm pid))]
    (if (empty? ids) 0 (apply max ids))))

(declare get-active-DS-id conversation-exists? ensure-conversation! surrogate-project? project-exists? embed-message-async! aside-tags)

;;; See "Map forms" at https://docs.datomic.com/pro/transactions/transactions.html
;;; This is typical: You get the eid of the thing you want to add properties to.
;;; You specify that as the :db/id and then just add whatever you want for the properties.
;;; If the property is cardinality many, it will add values, not overwrite them.
(defn add-msg!
  "Create a message object and add it to current conversation of the database with :project/id = id.
   Return the :message/id.
   Note that this doesn't handle :message/answers-question. That is typically done with update-msg."
  [{:keys [pid cid from content table code tags pursuing-DS answers-question response-type embed?]
    :or {embed? true}}]
  (assert (keyword? cid))
  (assert (#{:system :human :surrogate :developer-injected :concierge :orchestrator} from))
  (assert (string? content))
  (assert (not= content "null"))
  (if-let [conn (connect-atm pid)]
    (let [msg-id (inc (max-msg-id pid))]
      (d/transact conn {:tx-data [{:db/id (ensure-conversation! pid cid)
                                   :conversation/messages (cond-> #:message{:id msg-id :from from :time (now) :content content}
                                                            table (assoc :message/table (str table))
                                                            (not-empty tags) (assoc :message/tags tags)
                                                            pursuing-DS (assoc :message/pursuing-DS pursuing-DS)
                                                            answers-question (assoc :message/answers-question answers-question)
                                                            response-type (assoc :message/response-type response-type)
                                                            code (assoc :message/code code))}]})
      ;; Embed for semantic search (relevant_q_and_a), in the background. Not the asides: what the expert says to
      ;; The Concierge or Your Design Partner, and their replies, are about the system, not about the plant.
      (when (and embed? (not (#{:concierge :orchestrator} from)) (not (some aside-tags tags)))
        (embed-message-async! pid msg-id content))
      msg-id)
    (throw (ex-info "Could not connect to DB." {:pid pid}))))

(defn get-msg
  "Return the complete message specified by the arguments."
  [pid cid mid]
  (let [conn @(connect-atm pid)
        eid (d/q '[:find ?m-ent .
                   :in $ ?cid ?mid
                   :where
                   [?c-ent :conversation/id ?cid]
                   [?c-ent :conversation/messages ?m-ent]
                   [?m-ent :message/id ?mid]]
                 conn cid mid)]
    (dp/pull conn '[*] eid)))

(defn most-recent-unanswered
  "Find the most recent unanswered question in a conversation.
   Returns the message ID or nil if no unanswered questions."
  [pid cid]
  (when-let [conn (connect-atm pid)]
    (let [unanswered-q (d/q '[:find ?mid ?time
                              :in $ ?cid
                              :where
                              [?m :message/id ?mid]
                              [?m :message/from :system]
                              [?m :message/time ?time]
                              [?c :conversation/id ?cid]
                              [?c :conversation/messages ?m]
                             ;; Not answered yet - no message has this as answers-question
                              (not-join [?mid]
                                        [_ :message/answers-question ?mid])]
                            @conn cid)]
      ;; Get the most recent unanswered question
      (when (seq unanswered-q)
        (-> (sort-by second > unanswered-q)
            first
            first)))))

(defn update-msg!
  "Update the message with given info (a merge)."
  [pid cid mid {:message/keys [answers-question graph--orm] :as info}]
  (if-let [eid (message-exists? pid cid mid)]
    (do
      ;; Special validation for answers-question
      (when answers-question
        (if (= mid answers-question)
          (throw (ex-info "Attempting to mark a message as answer the question it raises."
                          {:pid pid :cid cid :mid mid}))))
      ;; Transact all the info attributes
      (d/transact (connect-atm pid) {:tx-data [(merge {:db/id eid} info)]}))
    (log! :warn (str "Could not find msg for update-msg: pid = " pid " cid = " cid " mid = " mid))))

;;; Messages from the expert panel that are addressed to The Concierge or Your Design Partner rather than
;;; answering an interview question. They are :from :human, so the interviewer must skip them.
(def aside-tags #{:to-concierge :to-design-partner})

(defn aside?
  "True if the message is an aside: an expert's message to The Concierge or Your Design Partner, or their reply."
  [msg]
  (boolean (or (some aside-tags (:message/tags msg))
               (#{:concierge :orchestrator} (:message/from msg)))))

(defn get-all-messages
  "Return every message of the project, across its conversations, sorted by :message/id.
   Each message also has :message/conversation, the cid of the conversation it belongs to."
  [pid]
  (->> (d/q '[:find ?cid (pull ?m [*])
              :where
              [?c :conversation/id ?cid]
              [?c :conversation/messages ?m]]
            @(connect-atm pid))
       (mapv (fn [[cid m]] (-> m (dissoc :db/id) (assoc :message/conversation cid))))
       (sort-by :message/id)
       vec))

(defn project-summaries
  "Return a vector of maps {:id :name :msg-cnt :last-time :surrogate?} for the projects whose DBs exist,
   most recently active first. Used by the expert panel's project chooser."
  []
  (->> (for [pid (sdb/list-projects)
             :when (connect-atm pid :error? false)]
         (let [conn @(connect-atm pid)
               times (d/q '[:find [?t ...] :where [_ :message/time ?t]] conn)]
           {:id pid
            :name (d/q '[:find ?n . :where [_ :project/name ?n]] conn)
            :msg-cnt (count times)
            :last-time (when (seq times) (apply max-key #(.getTime ^java.util.Date %) times))
            :surrogate? (boolean (surrogate-project? pid))}))
       (sort-by #(some-> (:last-time %) .getTime) #(compare %2 %1))
       vec))

;;; --------------------------------------- Conversations ---------------------------------------------------------------------
(defn conversation-exists?
  "Return the eid of the conversation if it exists."
  [pid cid]
  (assert (#{:process :data :resources :optimality :operations} cid))
  (d/q '[:find ?eid .
         :in $ ?cid
         :where [?eid :conversation/id ?cid]]
       @(connect-atm pid) cid))

(defn ensure-conversation!
  "Return the eid of the conversation, creating it if the project doesn't have it
   (projects made before :operations was a conversation don't)."
  [pid cid]
  (or (conversation-exists? pid cid)
      (do (d/transact (connect-atm pid) {:tx-data [{:db/id (project-exists? pid)
                                                    :project/conversations {:conversation/id cid
                                                                            :conversation/status :not-started}}]})
          (conversation-exists? pid cid))))

(defn get-conversation
  "For the argument project (pid) return a map of a DB conversation object with the :conversation/messages sorted by :message/id."
  [pid cid]
  (assert (#{:process :data :resources :optimality :operations} cid))
  (if-let [eid (conversation-exists? pid cid)]
    (-> (resolve-db-id {:db/id eid} (connect-atm pid))
        (update :conversation/messages #(->> % (sort-by :message/id) vec)))
    {}))

(defn put-conversation-status!
  "Set the project' s:converation/status attribute to one of #{:ds-exhausted :not-started :in-progress}."
  [pid cid status]
  (assert (#{:ds-exhausted :not-started :in-progress} status))
  (if-let [eid (conversation-exists? pid cid)]
    (d/transact (connect-atm pid) {:tx-data [[:db/add eid :conversation/status status]]})
    (log! :error (str "No such conversation: pid = " pid " cid = " cid))))

(defn get-active-cid
  "Get what the DB asserts is the project's current conversation CID, or :process if it doesn't have a value."
  [pid]
  (let [pid (if @mocking? (shadow-pid pid) pid)]
    (or (d/q '[:find ?cid . :where [_ :project/active-conversation ?cid]] @(connect-atm pid))
        :process)))

(defn put-active-cid!
  [pid cid]
  (let [pid (if @mocking? (shadow-pid pid) pid)]
    (assert (#{:process :data :resources :optimality :operations} cid))
    (if-let [eid (project-exists? pid)]
      (d/transact (connect-atm pid) {:tx-data [{:db/id eid
                                                :project/active-conversation cid}]})
      (log! :error "Could not put-active-cid!"))))

;;;--------------------------------------- project itself --------------------------------------
(defn unique-pid
  "Generate a unique project ID. If the requested ID exists, append -1, -2, etc."
  [base-id]
  (let [base-id (keyword base-id)
        existing-ids (set (sdb/list-projects))]
    (if (not (contains? existing-ids base-id))
      base-id
      (loop [n 1]
        (let [new-id (keyword (str (name base-id) "-" n))]
          (if (not (contains? existing-ids new-id))
            new-id
            (recur (inc n))))))))

(defn delete-project-db!
  "Delete an existing project database if it exists"
  [pid]
  (let [pid (keyword pid)
        cfg (sutil/db-cfg-map {:type :project :id pid})]
    (sdb/mark-project-deleted-in-sdb! pid)
    (when (d/database-exists? cfg)
      (log! :info (str "Deleting existing database for: " pid))
      (d/delete-database cfg))))

(def conversation-defaults
  [{:conversation/id :process
    :conversation/active-DS-id :process/warm-up ; We assume things start here.
    :conversation/status :in-progress} ; We assume things start here.
   {:conversation/id :data
    :conversation/status :not-started}
   {:conversation/id :resources
    :conversation/status :not-started}
   {:conversation/id :optimality
    :conversation/status :not-started}
   {:conversation/id :operations
    :conversation/status :not-started}])

(defn create-project-db!
  "Create a new project in the system database and initialize its database to start with DS = :process/warm-up.
   Options:
   - :force-replace? - if true, delete existing project with same ID
   Returns a unique PID (might not be same as the argument)."
  [{:keys [pid project-name _domain cid force-replace? in-mem? additional-info]
    :or {project-name "Unnamed project"
         cid :process}}]
  (log! :info (str "Creating project: " pid))
  (assert (#{:process :data :resources :optimality :operations} cid))
  (let [pid (if force-replace? pid (unique-pid pid))
        cfg (sutil/db-cfg-map {:type :project :id pid :in-mem? in-mem?})
        dir (-> cfg :store :path)
        pname (as-> project-name ?s (str/split ?s #"\s+") (interpose "-" ?s) (apply str ?s))
        files-dir (-> cfg :base-dir (str "/projects/" pname "/files"))]
    (when-not in-mem?
      (when-not (-> dir io/as-file .isDirectory)
        (-> cfg :store :path io/make-parents)
        (-> cfg :store :path io/as-file .mkdir))
      (when-not (-> files-dir io/as-file .isDirectory)
        (io/make-parents files-dir)
        (-> files-dir io/as-file .mkdir))
      (sdb/add-project-to-system pid project-name dir))
    (when (d/database-exists? cfg) (d/delete-database cfg))
    (d/create-database cfg)
    (sutil/register-db pid cfg)
     ;; Add to project db
    (d/transact (connect-atm pid) schema/db-schema-proj)
    (d/transact (connect-atm pid) {:tx-data [{:project/id pid
                                              :project/name project-name
                                              ;; REMOVED :project/status - it belongs in system DB
                                              :project/execution-status :running
                                              :project/active-conversation :process
                                              :project/claims [{:claim/string (str `(~'project-id ~pid))}
                                                               {:claim/string (str `(~'project-name ~pid ~project-name))}]
                                              :project/conversations conversation-defaults}]})
    (when (not-empty additional-info)
      (d/transact (connect-atm pid) additional-info))
     ;; Add knowledge of this project to the system db.
    (log! :info (str "Created project database for " pid))
    {:pid (reset! diag pid)
     :cid cid
     :status :created}))

;;; ------------------- Discovery Schema (DS) and Schema-conforming Response (SCR) -----------------------------------------
;;; DS (interview phase) tracking
(defn ^:diag get-current-DS
  "Get the current discovery-schema (interview phase) for a conversation"
  [pid cid]
  (when-let [conn (connect-atm (keyword pid) :error? false)]
    (let [db @conn
          cid (keyword cid)]
      (d/q '[:find ?ds .
             :in $ ?cid
             :where
             [?c :conversation/id ?cid]
             [?c :conversation/current-ds ?ds]]
           db cid))))

(defn get-msg-SCR
  "Return a vector of DS data structure maps matching for the given project id and DS-id.
   The vector returned is sorted by msg-id, so it is chronological (most recent last).
   Included in the maps are :msg-id where it was found and DS-ref that it is about,
   which is the same as the argument ds-id."
  [pid ds-id]
  (let [db-res (d/q '[:find ?str ?msg-id
                      :keys s msg-id
                      :in $ ?ds-id
                      :where
                      [?e :message/pursuing-DS ?ds-id]
                      [?e :message/SCR ?str]
                      [?e :message/id ?msg-id]]
                    @(connect-atm pid) ds-id)
        dstructs (reduce (fn [r {:keys [s msg-id]}]
                           (let [data-structure (edn/read-string s)]
                             (conj r (-> data-structure
                                         (assoc :msg-id msg-id)
                                         (assoc :DS-ref ds-id)))))
                         []
                         db-res)]
    (->> dstructs (sort-by :msg-id) vec)))

(defn put-msg-SCR!
  "Attach a stringified representation of the SCR is building to the latest message.
   The data structure should have keywords for keys at this point (not checked)."
  [pid cid ds]
  (let [max-id (max-msg-id pid)
        conn-atm (connect-atm pid)
        eid (d/q '[:find ?eid .
                   :in $ ?cid ?max-id
                   :where
                   [?conv :conversation/id ?cid]
                   [?conv :conversation/messages ?eid]
                   [?eid :message/id ?max-id]] @conn-atm cid max-id)]
    (if eid
      (d/transact conn-atm {:tx-data [{:db/id eid :message/SCR (str ds)}]})
      (log! :error (str "No such conversation: " cid)))))

(defn get-active-DS-id
  "Return the DS-id (keyword) for whatever DS is active in the given project and conversation.
   See also get-project-active-DS-id."
  [pid cid]
  (d/q '[:find ?ds-id .
         :in $ ?cid
         :where
         [?e :conversation/id ?cid]
         [?e :conversation/active-DS-id ?ds-id]]
       @(connect-atm pid) cid))

(defn put-active-DS-id
  "Set :conversation/active-DS. See also put-project-active-DS-id"
  [pid cid ds-id]
  (let [eid (conversation-exists? pid cid)]
    (d/transact (connect-atm pid)
                {:tx-data [{:db/id eid :conversation/active-DS-id ds-id}]})))

(defn clear-active-DS-id!
  "Retract :conversation/active-DS-id (if any) from the conversation."
  [pid cid]
  (when-let [ds-id (get-active-DS-id pid cid)]
    (let [eid (conversation-exists? pid cid)]
      (d/transact (connect-atm pid)
                  {:tx-data [[:db/retract eid :conversation/active-DS-id ds-id]]}))))

(defn get-interview-progress
  "Get overall interview progress across all DS"
  [pid]
  (let [conn (connect-atm pid)]
    (if-not conn
      {:error "Project not found"}
      (let [;; Get all ASCRs in the project
            ascrs (d/q '[:find ?ds-id ?completed ?budget-left
                         :where
                         [?e :ascr/id ?ds-id]
                         [?e :ascr/completed? ?completed]
                         [?e :ascr/budget-left ?budget-left]]
                       @conn)
            ;; Get current active DS and conversation
            active-cid (get-active-cid pid)
            active-ds-id (when active-cid (get-active-DS-id pid active-cid))
            ;; Calculate summary stats
            total-ds (count ascrs)
            completed-ds (count (filter #(second %) ascrs))
            in-progress-ds (count (filter #(and (not (second %)) (> (nth % 2) 0)) ascrs))]
        {:total_ds total-ds
         :completed_ds completed-ds
         :in_progress_ds in-progress-ds
         :completion_percentage (if (zero? total-ds)
                                  0
                                  (int (* 100 (/ completed-ds total-ds))))
         :active_conversation (when active-cid (name active-cid))
         :current_ds (when active-ds-id (name active-ds-id))
         :ds_details (map (fn [[ds-id completed budget]]
                            {:ds_id (name ds-id)
                             :completed completed
                             :budget_left budget})
                          ascrs)}))))

;;; -------------------- Aggregate Schema Conforming Response (ASCR)  -----------------------
(defn ASCR-exists?
  [pid ds-id]
  (d/q '[:find ?eid .
         :in $ ?ds-id
         :where [?eid :ascr/id ?ds-id]]
       @(connect-atm pid) ds-id))

(defn mark-ASCR-complete!
  [pid ds-id]
  (if-let [eid (ASCR-exists? pid ds-id)]
    (d/transact (connect-atm pid) {:tx-data [{:db/id eid :ascr/completed? true}]})
    (log! :error (str "ASCR does not exist: ds-id = " ds-id " pid = " pid))))

(defn ascr-id
  "The ASCR-id for a DS and, for a parametric DS, a question topic: :<ds-ns>/<ds-name>--<topic>, otherwise the ds-id.
   The topic goes through sutil/safe-name because the keyword is stored, printed and read back."
  [ds-id question-topic]
  (if (str/blank? question-topic)
    ds-id
    (keyword (namespace ds-id) (str (name ds-id) "--" (sutil/safe-name question-topic)))))

(defn ascr-id->ds-id
  "The DS-id of an ASCR-id (the inverse of ascr-id, but losing the topic). No DS-id contains '--'."
  [ascr-id]
  (when ascr-id
    (keyword (namespace ascr-id) (first (str/split (name ascr-id) #"--" 2)))))

(defn resolve-ascr-id
  "For the step-by-step tools: ds-id (a keyword or string, either a DS-id or an ASCR-id such as
   resources/basic-inventory--forklifts) and an optional question-topic, as [ds-id ascr-id]."
  [ds-id question-topic]
  (let [kw (if (keyword? ds-id) ds-id (keyword (str/replace (str ds-id) #"^:" "")))
        ds-id (ascr-id->ds-id kw)]
    [ds-id (if (str/blank? question-topic) kw (ascr-id ds-id question-topic))]))

(defn init-ASCR!
  "Add an ASCR for ds-id with budget = 1.0 to the argument project.
   For a parametric DS, give the question-topic; the ASCR's :ascr/id is then (ascr-id ds-id question-topic)."
  ([pid ds-id] (init-ASCR! pid ds-id nil))
  ([pid ds-id question-topic]
   (if-let [eid (project-exists? pid)]
     (d/transact (connect-atm pid) {:tx-data [{:db/id eid
                                               :project/ASCRs
                                               (cond-> {:ascr/id (ascr-id ds-id question-topic)
                                                        :ascr/ds-id ds-id
                                                        :ascr/budget-left 1.0}
                                                 (not (str/blank? question-topic)) (assoc :ascr/question-topic question-topic))}]})
     (log! :error (str "Project not found " pid)))))

(defn get-questioning-budget-left!
  "The project contains dstruct objects for everything that has been started.
   If one can't be found (it hasn't started) this returns 1.0, otherwise it
   returns the value of :ascr/budget-left for the given ds-id.
   This will create the summary data structure if it doesn't exist."
  [pid ds-id]
  (assert (or (nil? ds-id) ((sdb/system-DS?) (ascr-id->ds-id ds-id))))
  (if-let [eid (ASCR-exists? pid ds-id)]
    (d/q '[:find ?left . :in $ ?eid :where [?eid :ascr/budget-left ?left]] @(connect-atm pid) eid)
    (do (when ds-id (init-ASCR! pid (ascr-id->ds-id ds-id) (second (str/split (name ds-id) #"--" 2))))
        1.0)))

(def default-DS-budget-decrement 0.05)

(defn reduce-questioning-budget!
  "The system stores DS-instructions that may or may not have an :DS/budget-decrement.
   If it does, decrement the same-named summary structure objec by that value.
   Otherwise, decrement the same-named object by the db/default-DS-budget-decrement."
  [pid ds-id]
  (assert ((sdb/system-DS?) (ascr-id->ds-id ds-id)))
  (let [val (get-questioning-budget-left! pid ds-id)
        dec-val (or (d/q '[:find ?dec-val .
                           :in $ ?ds-id
                           :where
                           [?e :DS/id ?ds-id]
                           [?e :DS/budget-decrement ?dec-val]]
                         @(connect-atm :system) (ascr-id->ds-id ds-id))
                    default-DS-budget-decrement)
        eid (d/q '[:find ?eid .
                   :in $ ?ds-id
                   :where
                   [?eid :ascr/id ?ds-id]]
                 @(connect-atm pid) ds-id)]
    (if eid
      (d/transact (connect-atm pid) {:tx-data [{:db/id eid :ascr/budget-left (- val dec-val)}]})
      (log! :error (str "No summary structure for DS id " ds-id)))))

(defn get-ASCR
  "Return the ASCR given pid and ds-id. If no such data structure yet, returns {}."
  [pid ds-id]
  (if-let [eid (ASCR-exists? pid ds-id)]
    (as-> (resolve-db-id {:db/id eid} (connect-atm pid)) ?a
      (assoc ?a :ascr/dstruct (-> ?a :ascr/str edn/read-string))
      (dissoc ?a :ascr/str))
    (do (log! :warn (str "No ASCR for " ds-id)) {})))

(defn ^:diag list-ASCR
  "Return a vector of ds-id for summary-ds of the given project."
  [pid]
  (d/q '[:find [?ds-id ...]
         :where
         [_ :ascr/id ?ds-id]]
       @(connect-atm pid)))

(defn put-ASCR!
  "Dehydrate the given summary data structure and write it to the project DB."
  [pid ds-id dstruct]
  (let [dstruct (dissoc dstruct :msg-id)
        eid (d/q '[:find ?eid . :where [?eid :project/id]] @(connect-atm pid))]
    (if eid
      (d/transact (connect-atm pid)
                  {:tx-data [{:db/id eid
                              :project/ASCRs {:ascr/id ds-id
                                              :ascr/str (str dstruct)}}]})
      (throw (ex-info "No eid" {:pid pid :eid eid})))))

(defn key-xy
  [obj]
  (cond (map? obj) (reduce-kv (fn [m k v] (if (#{"x" "y"} k)
                                            (assoc m (keyword k) v)
                                            (assoc m k (key-xy v))))
                              {}
                              obj)
        (vector? obj) (mapv key-xy obj)
        :else obj))

(defn set-orm-layout!
  "Called when a user changes the layout of an ORM diagram on the UI, this makes that data persistent
   in the stringified DS object. Note that four coordinates are needed to place it correctly!"
  [{:keys [pid cid message-id inquiry-area-id layout-data] :as msg}]
  (log! :info (str "save-orm-layout!:\n " (with-out-str (pprint msg))))
  (if-let [orm-ds (-> (get-msg pid cid message-id) :message/graph--orm edn/read-string)]
    (let [orm-ds (update orm-ds :inquiry-areas (fn [ias] (mapv #(if (= (:inquiry-area-id %) inquiry-area-id)
                                                                  (assoc % :layout (key-xy layout-data))
                                                                  %)
                                                               ias)))]
      (update-msg! pid cid message-id {:message/graph--orm (str orm-ds)}))
    (log! :error (str "Could not find ORM diagram for " msg))))

(defn get-project-active-DS-id
  [pid]
  (let [pid (if @mocking? (shadow-pid pid) pid)]
    (d/q '[:find ?ds-id .
           :where
           [_ :project/active-DS-id ?ds-id]]
         @(connect-atm pid))))

(defn put-project-active-DS-id!
  [pid ds-id]
  (let [pid (if @mocking? (shadow-pid pid) pid)]
    (assert ((sdb/system-DS?) ds-id))
    (if-let [eid (project-exists? pid)]
      (d/transact (connect-atm pid) {:tx-data [{:db/id eid
                                                :project/active-DS-id ds-id}]})
      (log! :error "Project does not exist."))))

;;; ------------------------ Project Database Utilities (schema migration, etc ) --------------------------
(defn clean-project-for-schema
  "Remove attributes that are no longer in the schema and nil values"
  [proj]
  (letfn [(clean [x]
            (cond
              (map? x)
              (reduce-kv (fn [m k v]
                           (cond
                             (nil? v) m ; Drop nil values
                             (not (project-schema-key? k))
                             (do (log! :warn (str "Dropping obsolete attr: " k)) m)
                             :else (assoc m k (clean v))))
                         {} x)

              (vector? x)
              (->> (mapv clean x) (remove nil?) vec)

              :else x))]
    (clean proj)))

(defn backup-project-db
  "Backup a project database to EDN file"
  [pid & {:keys [target-dir clean?]
          :or {target-dir "data/projects/" clean? true}}]
  (io/make-parents (str target-dir "dummy")) ; Ensure dir exists
  (let [filename (str target-dir (name pid) ".edn")
        proj (cond-> (get-project pid)
               clean? clean-project-for-schema)
        s (with-out-str
            (println "[")
            (pprint proj)
            (println "]"))]
    (log! :info (str "Writing project to " filename))
    (spit filename s)))

(defn backup-all-projects
  "Backup all project databases"
  [& {:keys [target-dir] :or {target-dir "data/projects/"}}]
  (doseq [pid (sdb/list-projects)]
    (backup-project-db pid :target-dir target-dir)))

(defn recreate-project-db!
  "Recreate a project database from EDN backup
   Can provide content directly or read from backup file"
  ([pid] (recreate-project-db! pid nil))
  ([pid content]
   (let [backup-file (format "data/projects/%s.edn" (name pid))]
     (if (or content (.exists (io/file backup-file)))
       (let [cfg (sutil/db-cfg-map {:type :project :id pid})
             pname (or (when content (:project/name content))
                       ;; Generate name from pid if not in content
                       (as-> (name pid) ?s
                         (str/replace ?s #"-" " ")
                         (str/split ?s #"\s+")
                         (map str/capitalize ?s)
                         (str/join " " ?s)))]

         ;; Delete existing DB if present
         (when (d/database-exists? cfg)
           (d/delete-database cfg))

         ;; Create new database
         (d/create-database cfg)
         (sutil/register-db pid cfg)

         ;; Add to system DB if not already there
         (when-let [sys-conn (connect-atm :system :error? false)]
           (when-not (d/q '[:find ?e . :in $ ?pid :where [?e :project/id ?pid]]
                          @sys-conn pid)
             (d/transact sys-conn
                         [{:project/id pid
                           :project/name pname
                           :project/created-at (java.util.Date.)
                           :project/status :active}])))

         ;; Load content
         (let [content (if content
                         (-> content
                             (assoc :project/id pid)
                             (assoc :project/name pname))
                         (->> backup-file slurp edn/read-string first))]

           ;; Transact schema and content
           (d/transact (connect-atm pid) schema/db-schema-proj)
           (d/transact (connect-atm pid) [content]))

         (log! :info (str "Recreated project DB: " pid))
         cfg)
       (log! :error (str "Not recreating DB - backup file missing: " backup-file))))))

(defn update-project-for-schema!
  "Backup and recreate a project to update its schema"
  [pid]
  (backup-project-db pid)
  (recreate-project-db! pid))

(defn ^:admin update-all-projects-for-schema!
  "Update all projects for new schema"
  []
  (log! :info "Updating all projects for new schema...")
  (doseq [pid (sdb/list-projects)]
    (try
      (update-project-for-schema! pid)
      (catch Exception e
        (log! :error (str "Failed to update " pid ": " (.getMessage e)))))))

(def keep-db? #{:him})
(defn ^:admin recreate-dbs!
  "Recreate the system DB on storage from backup.
   For each project it lists, recreate it from backup if such backup exists."
  []
  (swap! sutil/databases-atm
         #(reduce-kv (fn [res k v] (if (keep-db? k) (assoc res k v) res)) {} %))
  (sdb/recreate-system-db!)
  (log! :info (str "Recreating these projects: " (sdb/list-projects)))
  (doseq [pid (sdb/list-projects)]
    (recreate-project-db! pid)))

;; ===== Claims functionality =====
(defn get-claims
  "Return the claims (ground propositions) for the argument project.
   Options:
     :objects? - if true, return full claim objects with metadata,
                 otherwise return just the predicate forms as a set."
  [pid & {:keys [objects?]}]
  (let [conn @(connect-atm pid)]
    (if objects?
      ;; Return full claim objects with metadata
      (let [eids (d/q '[:find [?eid ...] :where [?eid :claim/string]] conn)]
        (for [eid eids]
          (let [{:claim/keys [string conversation-id confidence]}
                (dp/pull conn '[*] eid)]
            (cond-> {:claim (edn/read-string string)}
              conversation-id (assoc :conversation-id conversation-id)
              confidence (assoc :confidence confidence)))))
      ;; Return just predicate forms as a set
      (if-let [facts (d/q '[:find [?s ...]
                            :where
                            [_ :project/claims ?pp]
                            [?pp :claim/string ?s]]
                          conn)]
        (-> (mapv edn/read-string facts) set)
        #{}))))

(defn add-claim!
  "Add a claim (ground proposition) to the project.
   claim - a predicate form (list) e.g. '(surrogate :sur-craft-beer)
   opts - optional map with :conversation-id and/or :confidence

   Example usage:
     (add-claim! :sur-craft-beer '(surrogate :sur-craft-beer))
     (add-claim! :my-project '(expert-type :my-project :surrogate) {:conversation-id :process})
     (add-claim! :my-project '(has-resource :my-project \"drill-press\") {:confidence 1})

   Returns the transaction result."
  ([pid claim] (add-claim! pid claim {}))
  ([pid claim {:keys [conversation-id confidence] :as opts}]
   (assert (list? claim) "Claim must be a list")
   (let [conn (connect-atm pid)
         proj-eid (d/q '[:find ?eid . :where [?eid :project/id]] @conn)]
     (if proj-eid
       (d/transact conn {:tx-data [{:db/id proj-eid
                                    :project/claims
                                    (cond-> {:claim/string (str claim)}
                                      conversation-id (assoc :claim/conversation-id conversation-id)
                                      confidence (assoc :claim/confidence confidence))}]})
       (throw (ex-info "No project entity found" {:pid pid}))))))

(defn claim-exists?
  "Check if a specific claim exists in the project.
   predicate can be either a string or a Clojure form.

   Example:
     (claim-exists? :sur-craft-beer '(surrogate :sur-craft-beer))
     (claim-exists? :sur-craft-beer \"(surrogate :sur-craft-beer)\")"
  [pid predicate]
  (let [claim-str (if (string? predicate) predicate (str predicate))
        claims (get-claims pid)]
    (contains? claims (edn/read-string claim-str))))

(defn surrogate-project?
  "Returns true if the project is using a surrogate expert.
   Checks for claims like (surrogate <pid>) or (expert-type <pid> :surrogate)."
  [pid]
  (let [claims (get-claims pid)]
    (or (contains? claims (list 'surrogate pid))
        (contains? claims (list 'expert-type pid :surrogate)))))

(defn unify-claim
  "Unify a claim pattern against all claims in the project.
   Returns a vector of non-empty binding maps, or nil if no matches.

   pid - the project ID
   pattern - a claim form with logic variables, e.g. '(project-name ?pid ?name)

   Example:
     (unify-claim :sur-craft-beer '(project-name ?pid ?name))
     => [{?pid :sur-craft-beer, ?name \"Craft Beer Interview\"}]

     (unify-claim :sur-craft-beer '(surrogate ?p))
     => [{?p :sur-craft-beer}]

     (unify-claim :sur-craft-beer '(expert-type ?p :surrogate))
     => nil  ; if no such claim exists"
  [pid pattern]
  (let [claims (get-claims pid)
        results (for [claim claims]
                  (try
                    (u/unify pattern claim)
                    (catch Exception _ nil)))]
    (when-let [bindings (seq (remove nil? results))]
      (vec bindings))))

(defn find-claims
  "Find all claims matching a pattern, returning both the claim and bindings.
   Returns a vector of maps with :claim and :bindings keys.

   Example:
     (find-claims :sur-craft-beer '(project-name ?pid ?name))
     => [{:claim '(project-name :sur-craft-beer \"Test\")
          :bindings {?pid :sur-craft-beer, ?name \"Test\"}}]"
  [pid pattern]
  (let [claims (get-claims pid)]
    (vec (for [claim claims
               :let [bindings (try (u/unify pattern claim)
                                   (catch Exception _ nil))]
               :when bindings]
           {:claim claim
            :bindings bindings}))))

(defn query-claims
  "Query claims using multiple patterns, returning bindings that satisfy all patterns.
   Patterns can share variables for joins.

   Example:
     (query-claims [['(project-name ?pid ?name)
                     '(surrogate ?pid)]]
                   :sur-craft-beer)
     => [{?pid :sur-craft-beer, ?name \"Test\"}]"
  [pid patterns]

  (let [claims (get-claims pid)
        ;; For each pattern, find all matching claims and their bindings
        pattern-results (for [pattern patterns]
                          (for [claim claims
                                :let [bindings (try (u/unify pattern claim)
                                                    (catch Exception _ nil))]
                                :when bindings]
                            bindings))]
    ;; Find bindings that work for all patterns (join on shared variables)
    (when (every? seq pattern-results)
      (let [first-results (first pattern-results)
            rest-results (rest pattern-results)]
        (vec (for [base-bindings first-results
                   :when (every? (fn [results]
                                   (some (fn [other-bindings]
                                           ;; Check if bindings are compatible
                                           (every? (fn [[var val]]
                                                     (or (not (contains? other-bindings var))
                                                         (= val (get other-bindings var))))
                                                   base-bindings))
                                         results))
                                 rest-results)]
               ;; Merge all compatible bindings
               (reduce (fn [acc results]
                         (merge acc (first (filter (fn [other]
                                                     (every? (fn [[var val]]
                                                               (or (not (contains? other var))
                                                                   (= val (get other var))))
                                                             acc))
                                                   results))))
                       base-bindings
                       rest-results)))))))

;;; ======================================================================================================
;;; The following support the tools ported from sched6 (edit_DPO, edit_SAST, edit_deployment, delegate_DS_interview,
;;; relevant_q_and_a, discuss_with_expert, start_surrogate_expert, set_project_summary). Adapted from sched6.project-db.
;;; ======================================================================================================
(defn max-id
  "Return the current highest value of the argument id attribute (e.g. :DPO/id) in the project, or 0."
  [pid id-key]
  (let [ids (d/q '[:find [?id ...] :in $ ?id-key :where [_ ?id-key ?id]] @(connect-atm pid) id-key)]
    (if (empty? ids) 0 (apply max ids))))

(defn get-msg-by-id
  "Return the message with the argument :message/id, whatever its conversation, without its embedding."
  [pid mid]
  (when-let [eid (d/q '[:find ?eid . :in $ ?mid :where [?eid :message/id ?mid]] @(connect-atm pid) mid)]
    (-> (dp/pull @(connect-atm pid) '[*] eid) (dissoc :db/id :message/embedding))))

(defn get-project-name
  [pid]
  (d/q '[:find ?name . :where [_ :project/name ?name]] @(connect-atm pid)))

;;; ------------------------------- project summary, surrogate agent instructions, log --------------------
(defn add-claim!
  "Add a claim (ground proposition, a list) to the project, e.g. (deployed 3 1)."
  ([pid claim] (add-claim! pid claim {}))
  ([pid claim {:keys [confidence]}]
   (assert (list? claim) "Claim must be a list")
   (d/transact (connect-atm pid) {:tx-data [{:db/id (project-exists? pid)
                                             :project/claims (cond-> {:claim/string (str claim)}
                                                               confidence (assoc :claim/confidence confidence))}]})))

(defn put-project-summary!
  [pid summary-text]
  (when-let [eid (project-exists? pid)]
    (d/transact (connect-atm pid) {:tx-data [{:db/id eid :project/summary summary-text}]})))

(defn get-project-summary
  "Return the :project/summary string, or nil if not set."
  [pid]
  (d/q '[:find ?s . :where [_ :project/summary ?s]] @(connect-atm pid)))

(defn get-surrogate-agent-instructions
  "Return the per-project surrogate agent-instructions string, or nil if not set."
  [pid]
  (d/q '[:find ?ai . :where [_ :surrogate/agent-instructions ?ai]] @(connect-atm pid)))

(defn put-surrogate-agent-instructions!
  [pid text]
  (when-let [eid (project-exists? pid)]
    (d/transact (connect-atm pid) {:tx-data [{:db/id eid :project/surrogate {:surrogate/agent-instructions text}}]})))

(defn put-log!
  "Create an entry in :project/log-entries."
  [pid text]
  (when-let [eid (project-exists? pid)]
    (d/transact (connect-atm pid) {:tx-data [{:db/id eid :project/log-entries {:log-entry/text text
                                                                               :log-entry/timestamp (now)}}]})))

;;; ------------------------------- ASCRs (parametric DS) ---------------------------------------------
(defn get-ASCRs-of-DS
  "Every ASCR of DS ds-id (several for a parametric DS), each as get-ASCR returns it, completed ones only
   unless all? is true. ASCRs from before :ascr/ds-id existed are found by their :ascr/id."
  [pid ds-id & {:keys [all?]}]
  (->> (d/q '[:find [?id ...] :in $ ?ds-id :where [?e :ascr/ds-id ?ds-id] [?e :ascr/id ?id]] @(connect-atm pid) ds-id)
       (into (if (ASCR-exists? pid ds-id) #{ds-id} #{}))
       sort
       (mapv #(get-ASCR pid %))
       (filterv #(or all? (:ascr/completed? %)))))

(defn get-ASCR-summaries
  "A vector of {:ascr/id :ascr/ds-id :ascr/question-topic :ascr/budget-left :ascr/completed?} for the project's ASCRs."
  [pid]
  (let [conn @(connect-atm pid)]
    (->> (d/q '[:find [?e ...] :where [?e :ascr/id]] conn)
         (mapv #(dp/pull conn [:ascr/id :ascr/ds-id :ascr/question-topic :ascr/budget-left :ascr/completed?] %))
         (mapv #(update % :ascr/ds-id (fn [d] (or d (ascr-id->ds-id (:ascr/id %))))))
         (sort-by :ascr/id)
         vec)))

(defn put-ASCR-budget-left!
  "Set the ASCR's budget-left to the given value."
  [pid ascr-id budget-left]
  (when-let [eid (ASCR-exists? pid ascr-id)]
    (d/transact (connect-atm pid) {:tx-data [{:db/id eid :ascr/budget-left budget-left}]})))

;;; ------------------------------- Steps (background tasks) ---------------------------------------------
(defn add-step!
  "Add a Step to the project. Returns its :step/id, or nil if the object was invalid.
   Background tools add a :pending step before launching and call finish-step! when it settles."
  [pid obj]
  (let [id (-> (max-id pid :step/id) inc)
        obj (-> obj (assoc :step/id id) (assoc :step/timestamp (now)))]
    (if (m/validate schema/Step obj)
      (do (d/transact (connect-atm pid) {:tx-data [{:db/id (project-exists? pid) :project/steps obj}]})
          id)
      (do (log! :error (str "Invalid Step object: " (me/humanize (m/explain schema/Step obj))))
          nil))))

(defn finish-step!
  "Record the terminal state of a background task's Step: status is :completed or :failed.
   detail, when given, replaces :step/action-data so a poller can see why it failed."
  ([pid step-id status] (finish-step! pid step-id status nil))
  ([pid step-id status detail]
   (when-let [eid (d/q '[:find ?eid . :in $ ?sid :where [?eid :step/id ?sid]] @(connect-atm pid) step-id)]
     (d/transact (connect-atm pid) {:tx-data [(cond-> {:db/id eid :step/status status}
                                                detail (assoc :step/action-data (str detail)))]}))))

(defn get-steps
  "All the project's steps, by :step/id. Each has :step/id, :step/action-type, :step/timestamp and maybe :step/status, :step/action-data."
  [pid]
  (let [conn @(connect-atm pid)]
    (->> (d/q '[:find [?eid ...] :where [?eid :step/id]] conn)
         (mapv #(-> (dp/pull conn '[*] %) (dissoc :db/id)))
         (sort-by :step/id)
         vec)))

(defn find-pending-ds-interview
  "Return the step map for a pending :ds-interview step matching the given ds-id and optional question-topic, or nil."
  [pid ds-id question-topic]
  (->> (get-steps pid)
       (filter #(and (= :ds-interview (:step/action-type %)) (= :pending (:step/status %))))
       (filter (fn [step]
                 (when-let [data (some-> (:step/action-data step) edn/read-string)]
                   (and (= (str (:ds-id data)) (str ds-id))
                        (= (:question-topic data) question-topic)))))
       first))

;;; ------------------------------- SASTs (Scheduling Action Sentence Types) ------------------------------
(defn get-SASTs
  "Get all SASTs for the project, by :SAST/id."
  [pid]
  (let [conn (connect-atm pid)]
    (->> (d/q '[:find [?eid ...] :where [?eid :SAST/id]] @conn)
         (mapv #(resolve-db-id {:db/id %} conn))
         (sort-by :SAST/id)
         vec)))

(defn normalize-sentence
  "The form in which two SAST sentences are compared for sameness: case, whitespace and trailing punctuation do not distinguish them."
  [s]
  (-> (str s) str/trim str/lower-case (str/replace #"\s+" " ") (str/replace #"[.!;:,]+$" "")))

(defn duplicate-SAST
  "The active SAST whose sentence is the same (normalize-sentence) as the argument, or nil."
  [pid sentence]
  (let [target (normalize-sentence sentence)]
    (some #(when (and (= :active (:SAST/status %)) (= target (normalize-sentence (:SAST/sentence %)))) %)
          (get-SASTs pid))))

(defn add-SAST!
  "Add a SAST to the project and record an :edit-SAST step. Returns the assigned :SAST/id.
   Throws an ex-info naming the problem (:errors, or :duplicate-of an existing :SAST/id) on an invalid or duplicate SAST.
   source names who asked: the DS post-processing, the edit_SAST tool, etc."
  [pid {:keys [sentence status remarks processing-stage type source]}]
  (let [sast-id (inc (max-id pid :SAST/id))
        sast (cond-> #:SAST{:id sast-id :sentence sentence :status (or status :active)}
               remarks          (assoc :SAST/remarks remarks)
               processing-stage (assoc :SAST/processing-stage processing-stage)
               type             (assoc :SAST/type type))]
    (when-not (m/validate schema/SAST sast)
      (throw (ex-info (str "Invalid SAST: " (me/humanize (m/explain schema/SAST sast)))
                      {:errors (me/humanize (m/explain schema/SAST sast)) :sast sast})))
    (when-let [dup (duplicate-SAST pid sentence)]
      (throw (ex-info (str "SAST " (:SAST/id dup) " already says this: " (:SAST/sentence dup))
                      {:duplicate-of (:SAST/id dup) :sast sast})))
    (d/transact (connect-atm pid) {:tx-data [{:db/id (project-exists? pid) :project/SASTs sast}]})
    (add-step! pid {:step/action-type :edit-SAST
                    :step/action-data (str (cond-> {:operation "add" :SAST/id sast-id}
                                             source (assoc :source source)))})
    sast-id))

(defn modify-SAST!
  "Modify an existing SAST. Updates status, superseded-by, remarks, processing-stage, and/or type."
  [pid sast-id updates]
  (let [eid (d/q '[:find ?e . :in $ ?id :where [?e :SAST/id ?id]] @(connect-atm pid) sast-id)]
    (when-not eid (throw (ex-info (str "No SAST with id " sast-id) {:sast-id sast-id})))
    (d/transact (connect-atm pid)
                {:tx-data [(cond-> {:db/id eid}
                             (:status updates)           (assoc :SAST/status (:status updates))
                             (:superseded-by updates)    (assoc :SAST/superseded-by (:superseded-by updates))
                             (:remarks updates)          (assoc :SAST/remarks (:remarks updates))
                             (:processing-stage updates) (assoc :SAST/processing-stage (:processing-stage updates))
                             (:type updates)             (assoc :SAST/type (:type updates)))]})
    sast-id))

(def sast-suggestion-json-schema
  "JSON schema (LangChain4j tool-parameter form) for the sast_suggestions an agent returns instead of writing SASTs itself."
  {:type :array
   :description (str "SAST changes you RECOMMEND. Do not assume they will be made: the orchestrator decides. "
                     "Use action 'modify' with SAST_id to change an existing SAST (retract a duplicate, retag its type/stage); "
                     "use 'add' only for a sentence no existing SAST says.")
   :items {:type :object
           :properties {:action           {:type :string  :description "add or modify"}
                        :SAST_id          {:type :integer :description "For modify: the existing SAST/id"}
                        :sentence         {:type :string  :description "For add: an imperative template naming its variables, e.g. 'Authorize $HOURS h of overtime on $DATE for job $JOB'"}
                        :type             {:type :string  :description "primary (a MiniZinc decision) or recourse (a lever the post-processor recommends)"}
                        :processing_stage {:type :string  :description "pre-processing, processing, or post-processing"}
                        :status           {:type :string  :description "For modify: active, retracted, superseded, pedagogical"}
                        :rationale        {:type :string  :description "Why, citing what the expert said"}}
           :required [:action :rationale]}})

(defn ->sast-suggestion
  "Convert one agent JSON suggestion (string or keyword keys, string values) into a plain-keyword-keyed map with keyword enum values."
  [m]
  (let [g   (fn [k] (or (get m k) (get m (keyword k))))
        kw  (fn [v] (cond (keyword? v) v (string? v) (keyword v)))
        sid (g "SAST_id")]
    (cond-> {}
      (kw (g "action"))           (assoc :action (kw (g "action")))
      (kw (g "type"))             (assoc :type (kw (g "type")))
      (kw (g "processing_stage")) (assoc :processing-stage (kw (g "processing_stage")))
      (kw (g "status"))           (assoc :status (kw (g "status")))
      (g "sentence")              (assoc :sentence (g "sentence"))
      (integer? sid)              (assoc :sast-id (long sid))
      (g "rationale")             (assoc :rationale (g "rationale"))
      (kw (g "source"))           (assoc :source (kw (g "source"))))))

(defn read-sast-suggestions
  "The vector of suggestion maps in an EDN string, or [] when there is none or it does not read."
  [s]
  (or (try (when (string? s) (let [v (edn/read-string s)] (when (vector? v) v)))
           (catch Throwable _ nil))
      []))

;;; ------------------------------- DPOs and solutions --------------------------------------------------
(defn DPO-exists?
  [pid id]
  (d/q '[:find ?eid . :in $ ?id :where [?eid :DPO/id ?id]] @(connect-atm pid) id))

(defn get-DPO
  [pid id]
  (when-let [eid (DPO-exists? pid id)]
    (resolve-db-id {:db/id eid} (connect-atm pid))))

(defn get-DPOs
  "Get all development plans of the project."
  [pid]
  (let [conn (connect-atm pid)]
    (->> (d/q '[:find [?eid ...] :where [?eid :DPO/id]] @conn)
         (mapv #(resolve-db-id {:db/id %} conn))
         (sort-by :DPO/id)
         vec)))

(defn put-DPO!
  "Store a development plan object (DPO) for the project; it replaces the one with the same :DPO/id."
  [pid dpo]
  (when-not (m/validate schema/DPO dpo)
    (throw (ex-info (str "Invalid DPO: " (me/humanize (m/explain schema/DPO dpo))) {:dpo dpo})))
  (d/transact (connect-atm pid) {:tx-data [{:db/id (project-exists? pid) :project/DPOs dpo}]}))

(defn delete-DPO!
  [pid id]
  (when-let [eid (DPO-exists? pid id)]
    (d/transact (connect-atm pid) {:tx-data [[:db/retractEntity eid]]})
    id))

(defn put-DPO-reviewer-output!
  "Store reviewer output on a DPO. reviewer-output is a map {:to_my_colleague str :to_the_developers str}."
  [pid dpo-id reviewer-output]
  (when-let [eid (DPO-exists? pid dpo-id)]
    (d/transact (connect-atm pid) {:tx-data [{:db/id eid :DPO/reviewer-output (pr-str reviewer-output)}]})))

(defn put-DPO-sast-suggestions!
  "Append suggestions (raw agent maps or already-converted ones) to the DPO's :DPO/sast-suggestion, each tagged with source."
  [pid dpo-id source suggestions]
  (when (seq suggestions)
    (when-let [eid (DPO-exists? pid dpo-id)]
      (let [existing (read-sast-suggestions (d/q '[:find ?s . :in $ ?e :where [?e :DPO/sast-suggestion ?s]] @(connect-atm pid) eid))
            added    (mapv #(assoc (->sast-suggestion %) :source source) suggestions)]
        (d/transact (connect-atm pid) {:tx-data [{:db/id eid :DPO/sast-suggestion (pr-str (into existing added))}]})
        (count added)))))

(defn get-solutions-for-DPO
  "All solutions (current and orphaned) that refer to a DPO, sorted by :solution/id."
  [pid dpo-id]
  (->> (d/q '[:find [(pull ?s [*]) ...] :in $ ?dpo-id :where [?s :solution/referring-dpo ?dpo-id]]
            @(connect-atm pid) (long dpo-id))
       (sort-by :solution/id)
       vec))

;;; ------------------------------- Deployments ------------------------------------------------------------
(defn get-deployments
  "All deployments of the project, by :deployment/id."
  [pid]
  (let [conn (connect-atm pid)]
    (->> (d/q '[:find [?eid ...] :where [?eid :deployment/id]] @conn)
         (mapv #(resolve-db-id {:db/id %} conn))
         (sort-by :deployment/id)
         vec)))

(defn get-deployment
  [pid deployment-id]
  (when-let [eid (d/q '[:find ?eid . :in $ ?id :where [?eid :deployment/id ?id]] @(connect-atm pid) (long deployment-id))]
    (resolve-db-id {:db/id eid} (connect-atm pid))))

(defn put-deployment!
  "Record a deployment; :deployment/id and :deployment/created are assigned here. Returns the id."
  [pid obj]
  (let [id (-> (max-id pid :deployment/id) inc)
        obj (assoc obj :deployment/id id :deployment/created (now))]
    (when-let [ex (m/explain schema/Deployment obj)]
      (throw (ex-info "Invalid deployment" {:errors (me/humanize ex)})))
    (d/transact (connect-atm pid) {:tx-data [{:db/id (project-exists? pid) :project/deployments obj}]})
    id))

(defn update-deployment!
  "Merge attrs (e.g. a new :deployment/commit or :deployment/status) into an existing deployment."
  [pid deployment-id attrs]
  (if-let [eid (d/q '[:find ?eid . :in $ ?id :where [?eid :deployment/id ?id]] @(connect-atm pid) (long deployment-id))]
    (d/transact (connect-atm pid) {:tx-data [(assoc attrs :db/id eid)]})
    (throw (ex-info (str "No deployment " deployment-id) {:pid pid}))))

;;; ------------------------------- Project files --------------------------------------------------------
(declare embed-file-async!)

(defn add-file-to-project!
  "Copy the file at source-path into the project's files/ directory and record it. The stored name is the unique
   :project-file/id (filename--currentTimeMillis). Prior versions (same name) lose their embedding, so retrieval sees
   only the newest. Returns the file-id."
  ([pid source-path] (add-file-to-project! pid source-path :project-brief))
  ([pid source-path purpose] (add-file-to-project! pid source-path purpose {}))
  ([pid source-path purpose {:keys [text]}]
   (let [target-dir (sutil/files-directory (sutil/get-db-cfg pid))]
     (io/make-parents (str target-dir "dummy"))
     (if (.exists (io/file source-path))
       (let [source (io/file source-path)
             fname (.getName source)
             file-id (str fname "--" (System/currentTimeMillis))
             text (or text (when (#{:project-brief} purpose) (slurp source)))
             conn (connect-atm pid)]
         (io/copy source (io/file target-dir file-id))
         (d/transact conn {:tx-data [{:db/id (project-exists? pid)
                                      :project/files (cond-> #:project-file{:id file-id :name fname :purpose purpose :timestamp (now)}
                                                       text (assoc :project-file/text text))}]})
         (let [stale (d/q '[:find ?e ?emb :in $ ?fname ?new-id
                            :where [?e :project-file/name ?fname] [?e :project-file/id ?id] [(not= ?id ?new-id)] [?e :project-file/embedding ?emb]]
                          @conn fname file-id)]
           (when (seq stale)
             (d/transact conn {:tx-data (mapv (fn [[e v]] [:db/retract e :project-file/embedding v]) stale)})))
         (when text (embed-file-async! pid file-id text))
         file-id)
       (log! :error (str "File does not exist: " source-path))))))

(defn get-project-files
  "The project's files of the given purpose (all of them without one), newest version of each name only, each with :path."
  ([pid] (get-project-files pid nil))
  ([pid purpose]
   (let [dir (sutil/files-directory (sutil/get-db-cfg pid))
         conn @(connect-atm pid)]
     (->> (d/q '[:find [?eid ...] :where [?eid :project-file/id]] conn)
          (map #(dp/pull conn '[:project-file/id :project-file/name :project-file/purpose :project-file/timestamp :project-file/text] %))
          (filter #(or (nil? purpose) (= purpose (:project-file/purpose %))))
          (group-by :project-file/name)
          vals
          (map #(last (sort-by :project-file/timestamp %)))
          (sort-by :project-file/name)
          (mapv #(assoc % :path (str (io/file dir (:project-file/id %)))))))))

;;; ------------------------------- Web pages (start_surrogate_expert website_url) --------------------------
(defn put-web-page!
  "Add a crawled web page (a schema/WebPage-shaped map, with child pages) to the project."
  [pid page]
  (d/transact (connect-atm pid) {:tx-data [{:db/id (project-exists? pid) :project/web-pages page}]}))

;;; ------------------------------- Embeddings and semantic search -------------------------------------------
(defn embed-message-async!
  "Generate and store an embedding for a message, in the background. Returns nil at once."
  [pid mid content]
  (px/submit!
   (fn []
     (try
       (when-let [embedding (emb/embed-text content)]
         (when-let [eid (d/q '[:find ?eid . :in $ ?mid :where [?eid :message/id ?mid]] @(connect-atm pid) mid)]
           (d/transact (connect-atm pid) {:tx-data [{:db/id eid :message/embedding (emb/embedding-object embedding)}]})))
       (catch Exception e
         (log! :error (str "Exception embedding message " mid ": " (.getMessage e)))))))
  nil)

(defn embed-file-async!
  "Generate and store an embedding for a project file, in the background."
  [pid file-id content]
  (px/submit!
   (fn []
     (try
       (when-let [embedding (emb/embed-text content)]
         (when-let [eid (d/q '[:find ?eid . :in $ ?id :where [?eid :project-file/id ?id]] @(connect-atm pid) file-id)]
           (d/transact (connect-atm pid) {:tx-data [{:db/id eid :project-file/embedding (emb/embedding-object embedding)}]})))
       (catch Exception e
         (log! :error (str "Exception embedding project-file " file-id ": " (.getMessage e)))))))
  nil)

(defn find-similar-messages
  "Messages of the project semantically similar to query-text, most similar first, each with :similarity-score.
   Options :top-n (default 8) and :min-similarity (default 0.4)."
  ([pid query-text] (find-similar-messages pid query-text {}))
  ([pid query-text {:keys [top-n min-similarity] :or {top-n 8 min-similarity 0.4}}]
   (let [conn @(connect-atm pid)
         embedded (->> (d/q '[:find [(pull ?m [* {:message/embedding [*]}]) ...] :where [?m :message/embedding]] conn)
                       (keep (fn [m] (when-let [e (emb/parse-embedding (:message/embedding m))] (assoc m ::parsed e)))))
         model (->> embedded (map (comp :model ::parsed)) frequencies (sort-by val >) ffirst)]
     (when-let [query-emb (and model (emb/embed-text query-text model))]
       (->> embedded
            (filter #(= model (:model (::parsed %))))
            (map (fn [m] (-> m
                             (dissoc ::parsed :message/embedding :db/id)
                             (assoc :similarity-score (emb/cosine-similarity query-emb (:v (::parsed m)))))))
            (filter #(>= (:similarity-score %) min-similarity))
            (sort-by :similarity-score >)
            (take top-n)
            vec)))))

(defn make-Q&A-pair
  "Given a message, return {:question q :answer a}, finding its counterpart if there is one."
  [pid {:message/keys [id answers-question] :as msg}]
  (if answers-question
    (if-let [q (get-msg-by-id pid answers-question)]
      {:question q :answer msg}
      {:answer msg})
    (if-let [a-id (d/q '[:find ?a-id . :in $ ?q-id :where [?eid :message/answers-question ?q-id] [?eid :message/id ?a-id]]
                       @(connect-atm pid) id)]
      {:question msg :answer (get-msg-by-id pid a-id)}
      {:question msg})))

(defn search-with-adaptive-threshold
  "Search for similar messages, adjusting the threshold to get 10-20 of them."
  [pid context-text]
  (loop [threshold 0.5
         attempts 0]
    (let [result (find-similar-messages pid context-text {:min-similarity threshold :top-n 25})
          n (count result)]
      (cond
        (> attempts 5)  result
        (< threshold 0.0) result
        (< n 10) (recur (- threshold 0.1)  (inc attempts))
        (> n 20) (recur (+ threshold 0.05) (inc attempts))
        :else result))))

(defn get-relevant-conversation
  "Return a vector of relevant conversation Q&A pairs ({:question msg :answer msg}) for query-text.
   Without embeddings (no Ollama), falls back to the messages sharing the most words with query-text."
  [pid query-text]
  (let [candidates (search-with-adaptive-threshold pid query-text)]
    (if (seq candidates)
      (->> candidates (mapv #(make-Q&A-pair pid %)) distinct vec)
      (let [words (fn [s] (->> (str/split (str/lower-case (str s)) #"\W+") (remove #(< (count %) 4)) set))
            qw (words query-text)]
        (->> (get-all-messages pid)
             (remove aside?)
             (map #(assoc % :overlap (count (clojure.set/intersection qw (words (:message/content %))))))
             (filter #(pos? (:overlap %)))
             (sort-by :overlap >)
             (take 8)
             (mapv #(make-Q&A-pair pid (dissoc % :overlap :message/conversation :message/embedding)))
             distinct
             vec)))))

(defn get-relevant-conversation-ds
  "Relevant Q/A pairs, as [{:from .. :content ..} ...], for interviewing ds-id (and question-topic) -- at most 8 pairs."
  [pid ds-id question-topic]
  (try
    (let [context-text (or (not-empty question-topic)
                           (some->> (:keywords (sdb/get-DS-instructions ds-id)) not-empty (str/join ", ") (str "Keywords: "))
                           (:interview-objective (sdb/get-DS-instructions ds-id)))]
      (->> (get-relevant-conversation pid context-text)
           (take 8)
           (mapcat (fn [{:keys [question answer]}]
                     (cond-> []
                       question (conj {:from (:message/from question) :content (:message/content question)})
                       answer   (conj {:from (:message/from answer) :content (:message/content answer)}))))
           vec))
    (catch Exception e
      (log! :error (str "Error in get-relevant-conversation-ds: " (.getMessage e)))
      [])))

;;; -------------------------- Starting and stopping ------------------------------
(defn missing-schema-attrs
  "Attributes the current code writes that this project's DB has never heard of.
   Datahike is schema-on-write, so writing one of these throws rather than being ignored."
  [pid]
  (let [known (set (keys (d/schema @(connect-atm pid))))]
    (->> schema/db-schema-proj
         (remove #(known (:db/ident %)))
         vec)))

(defn ensure-schema!
  "Teach an existing project DB the attributes added since it was created. Returns the idents added."
  [pid]
  (let [missing (missing-schema-attrs pid)]
    (when (seq missing)
      (d/transact (connect-atm pid) (vec missing))
      (log! :info (str "Project " pid " gained " (count missing) " schema attributes.")))
    (mapv :db/ident missing)))

(defn register-project-dbs!
  "Register all project databases from the system database.
   Each is brought up to the current schema as it is registered: a project made under an older
   schema is readable but not writable (for the new attributes) until it is."
  []
  (doseq [id (sdb/list-projects)]
    (let [proj-cfg (sutil/db-cfg-map {:type :project :id id})]
      (when (d/database-exists? proj-cfg)
        (log! :info (str "Registering project database: " id))
        (sutil/register-db id proj-cfg)
        (try (ensure-schema! id)
             (catch Throwable e
               (log! :error (str "Could not bring " id " up to schema: " (.getMessage e)))))))))

(defn init-all-dbs!
  "Initialize system database and register all project databases"
  []
  (log! :info "Initializing all databases...")

  ;; Ensure system database exists
  (sdb/ensure-system-db!)

  ;; Register all project databases
  (register-project-dbs!)

  {:system-db (sutil/db-cfg-map {:type :system :id :system})
   :project-count (count (sdb/list-projects))})

;; Mount defstate for automatic database initialization
(defstate system-and-project-dbs
  :start (init-all-dbs!)
  :stop (log! :info "Shutting down database connections..."))
