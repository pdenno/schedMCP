(ns sched-tbd.tools.db.core
  "MCP tools for querying the project and system DBs: db_query and relevant_q_and_a.
   Adapted from sched6.tools.db.db-core. Datahike queries are run by sutil/query-db."
  (:require
   [clojure.edn :as edn]
   [clojure.string :as str]
   [malli.core :as m]
   [malli.error :as me]
   [malli.json-schema :as mjson]
   [mount.core :refer [defstate]]
   [sched-tbd.json :as json]
   [sched-tbd.mcp-core :as mcore]
   [sched-tbd.mcp-util :as mutil]
   [sched-tbd.project-db :as pdb]
   [sched-tbd.schema :as schema]
   [sched-tbd.tool-system :as ts]
   [sched-tbd.util :refer [log!]]
   [sched-tbd.sutil :as sutil]))

(def tool-types [:db-query :relevant-q-and-a])
(apply ts/ported-tool! tool-types)

;;; ============================ DB query tool (for projects and system DB) =================
(defn clean-query-result
  [arg]
  (cond (map? arg)     (reduce-kv (fn [m k v] (if (= k :message/embedding) m (assoc m k (clean-query-result v)))) {} arg)
        (vector? arg)  (mapv clean-query-result arg)
        :else          arg))

(defn query-attributes
  "Return the set of attributes named in the data patterns and pull patterns of Datalog query q.
   Reverse references such as :project/_messages are returned in their forward form."
  [q]
  (let [forward (fn [k] (if (str/starts-with? (name k) "_") (keyword (namespace k) (subs (name k) 1)) k))]
    (->> (tree-seq coll? seq q)
         (mapcat (fn [x]
                   (cond (and (seq? x) (= 'pull (first x)))
                         (filter qualified-keyword? (tree-seq coll? seq (nth x 2 nil)))

                         (and (vector? x)
                              (or (symbol? (first x)) (number? (first x)))
                              (qualified-keyword? (second x)))
                         [(second x)])))
         (map forward)
         set)))

(defn unknown-attributes-msg
  "Return an error message naming the attributes of query q that the db-type schema lacks, or nil.
   A query naming a non-existent attribute does not fail in Datahike; it silently matches nothing,
   which an orchestrator can mistake for an answer."
  [db-type q]
  (let [schema (if (= :system db-type) schema/db-schema-sys+ schema/db-schema-proj+)
        same-but-case (fn [k] (some #(when (= (str/lower-case (str %)) (str/lower-case (str k))) %) (keys schema)))]
    (when-let [unknown (->> (query-attributes q)
                            (remove #(or (contains? schema %) (= "db" (namespace %))))
                            sort
                            seq)]
      (str "No such attribute in the " (name db-type) " DB: "
           (str/join ", " (map #(if-let [k (same-but-case %)] (str % " (did you mean " k "?)") (str %)) unknown))
           ". Attribute names are case-sensitive."))))

(defmethod ts/tool-description :db-query [_]
  (str "Make a datalog-style query against either a project DB (give project_id), or the system DB.\n"
       "Use pull syntax to return full entities, e.g. `[:find [(pull ?eid [*]) ...] :where [?eid :ascr/id]]` or `[:find (pull ?eid [*]) . :where [?eid :ascr/id :process/flow-shop]]` for a single entity.\n"
       "Background tasks (delegate_DS_interview etc.) are steps: `[:find [(pull ?s [*]) ...] :where [?s :step/id]]`.\n"
       "Database is clojure EDN, thus the use of `:project/active-conversation` (with a colon) and query_string must be edn/read-able.\n"
       "The result is an edn/read-able string. It may contain keywords (e.g. `:process/process-steps`) and #inst literals. Pull does not expand :db/id.\n"
       "The project and system database schemas are in src/sched_tbd/schema.clj."))

(def DbQuery
  (m/schema
   [:map {:closed true :description "Parameters to the db_query tool"}
    [:project_id {:optional true :description "The project ID. Required when db_type is project."} :string]
    [:db_type {:description "either \"project\" or \"system\""}
     [:and :keyword [:enum :project :system]]]
    [:query_string {:description "Datalog-style query e.g. \"[:find [?pid ...] :where [_ :project/id ?pid]]\" against the system DB."}
     :string]]))

(defmethod ts/tool-schema :db-query [_]
  (mjson/transform DbQuery))

(defmethod ts/validate-inputs :db-query [_ inputs]
  (let [decoded (m/decode DbQuery inputs json/mcp-json2clj)]
    (cond (not (m/validate DbQuery decoded)) {:valid? false :error (str (me/humanize (m/explain DbQuery decoded)))}
          (and (= :project (:db_type decoded)) (not (:project_id decoded))) {:valid? false :error "project_id is required when db_type is project"}
          :else {:valid? true})))

;;; (mutil/run-fun "db_query" {:db_type :system, :query_string "[:find ?text . :where [?eid :DS/id :process/scheduling-action-types] [?eid :DS/interview-objective ?text]]"})
(defmethod ts/execute-tool :db-query [_ inputs]
  (try
    (let [{:keys [project_id db_type query_string]} (m/decode DbQuery inputs json/mcp-json2clj)
          _ (log! :info (str "db_type: " db_type " query_string: " query_string))
          query (edn/read-string query_string)
          _ (when-let [msg (unknown-attributes-msg db_type query)] (throw (ex-info msg {})))
          id (if (= :system db_type) :system (ts/project-pid project_id))]
      {:status "success"
       :query-result (-> (sutil/query-db id query)
                         clean-query-result)})
    (catch Exception e
      (log! :error (str "Error in db-query: " (.getMessage e)))
      {:status "error"
       :message (str "Error in db-query: " (.getMessage e))})))

(defmethod ts/format-results :db-query [_ result]
  (if (= "error" (:status result))
    {:result [(str "Error: " (:message result))]
     :error true}
    {:result [(json/write-str {:query_result (:query-result result)})]
     :error false}))

;;; ========================= relevant_q_and_a tool ========================================
(defmethod ts/tool-description :relevant-q-and-a [_]
  (str "Retrieve relevant Q&A pairs from project conversations using semantic search.\n"
       "Use query_text (e.g. a focus hint like \"customer demand\" or \"changeover times\") to find "
       "related discussion from past interviews.\n"
       "Returns up to max_pairs (default 8) Q&A pairs as {question, answer} strings.\n"
       "Search is semantic when embeddings (Ollama) are available, otherwise by shared words."))

(def RelevantQAndA
  (m/schema
   [:map {:closed true :description "Parameters for relevant_q_and_a tool"}
    ts/project-id-entry
    [:query_text {:description "Search phrase (e.g. focus_hint) to find related Q&A from conversations"}
     :string]
    [:max_pairs {:optional true
                 :description "Maximum Q&A pairs to return (default 8)"}
     [:int {:min 1 :max 20}]]]))

(defmethod ts/tool-schema :relevant-q-and-a [_]
  (mjson/transform RelevantQAndA))

(defmethod ts/validate-inputs :relevant-q-and-a [_ inputs]
  (let [decoded (m/decode RelevantQAndA inputs json/mcp-json2clj)]
    (if (m/validate RelevantQAndA decoded)
      {:valid? true}
      {:valid? false :error (str (me/humanize (m/explain RelevantQAndA decoded)))})))

(defmethod ts/execute-tool :relevant-q-and-a [_ inputs]
  (try
    (let [{:keys [project_id query_text max_pairs]} (m/decode RelevantQAndA inputs json/mcp-json2clj)
          query_text (if (string? query_text) query_text (str query_text))
          pid (ts/project-pid project_id)
          qa-pairs (pdb/get-relevant-conversation pid query_text)
          limit (or max_pairs 8)
          limited (take limit qa-pairs)
          formatted (mapv (fn [{:keys [question answer]}]
                            {:question (some-> question :message/content (or ""))
                             :answer   (some-> answer :message/content (or ""))})
                          limited)]
      {:status "success"
       :qa_pairs formatted})
    (catch Exception e
      (log! :error (str "Error in relevant-q-and-a: " (.getMessage e)))
      {:status "error"
       :message (str "Error: " (.getMessage e))})))

(defmethod ts/format-results :relevant-q-and-a [_ result]
  (if (= "error" (:status result))
    {:result [(str "Error: " (:message result))]
     :error true}
    {:result [(json/write-str {:qa_pairs (:qa_pairs result)})]
     :error false}))

(defstate db-tools
  :start (mutil/add-tools    @mcore/mcp-server-atm tool-types)
  :stop  (mutil/remove-tools @mcore/mcp-server-atm tool-types))
