(ns sched-tbd.tools.orch.ds-util
  (:require
   [clojure.edn :as edn]
   [clojure.string :as str]
   [malli.core :as m]
   [malli.error :as me]
   [malli.transform :as mt]
   [sched-tbd.project-db :as pdb]
   [sched-tbd.schema :as schema]
   [sched-tbd.sutil :as sutil]
   [sched-tbd.system-db :as sdb]
   [taoensso.telemere :refer [log!]]))

;;; ---------- These are used to check process Discovery Schema for valid graphs.
(defn list-process-ids
  "Return a vector of all process-ids defined in the graph."
  [graph]
  (let [coll (atom #{})]
    (letfn [(lp [obj]
              (cond (map? obj) (do (when (contains? obj :process-id) (swap! coll conj (:process-id obj)))
                                   (doseq [[_ v] obj] (lp v)))
                    (vector? obj) (doseq [x obj] (lp x))))]
      (lp graph)
      (-> coll deref vec))))

(defn get-process
  "Return the process with the given process id."
  [graph process-id]
  (let [found? (atom nil)]
    (letfn [(fp [obj]
              (when-not @found?
                (cond (map? obj) (if (= process-id (:process-id obj))
                                   (reset! found? obj)
                                   (doseq [[_ v] obj] (fp v)))
                      (vector? obj) (doseq [x obj] (fp x)))))]
      (fp graph)
      @found?)))

(defn process-produces-output?
  "Discovery Schema process graphs generated through conversation can use an object with :item-id and :from to indicate
   a relationship between processes. For example, {:item-id 'graphite core', :from 'graphite-core-production'}.
   This function returns true if :from process does, in fact, list the :item-id as an :output."
  [graph {:keys [item-id from]}]
  (if-let [process (get-process graph from)]
    (if (some #(= item-id %) (->> process :outputs (map #(if (map? %) (:item-id %) %))))
      true
      (log! :error (str "Process " (:process-id process) " exists but does not have " item-id " as an output.")))
    (log! :error (str "No process " from " found."))))

(defn graph-inputs-from-outputs
  "Return a vector of all the graph maps containing both :item-id and :from."
  [graph]
  (let [coll (atom #{})]
    (letfn [(fp [obj]
              (cond (map? obj) (if (and (contains? obj :item-id) (contains? obj :from))
                                 (swap! coll conj obj)
                                 (doseq [[_ v] obj] (fp v)))
                    (vector? obj) (doseq [x obj] (fp x))))]
      (fp graph)
      (-> coll deref vec))))

(defn outputs-exist-where-inputs-claim?
  "Return true if for every process that claims to get an input from a certain process, that certain process in fact produces the item as output.
   Error messages are generated wherever this is not true."
  [graph]
  (every? #(process-produces-output? graph %) (graph-inputs-from-outputs graph)))

(defn inputs-match-in-hierarchy?
  "Return true if inputs of a superprocess collects the inputs of subprocesses.
   Error messages are generated wherever this is not true."
  [graph]
  (let [ok? (atom true)]
    (doseq [process-id (list-process-ids graph)]
      (let [inputs (->> process-id (get-process graph) :inputs (filter map?))]
        (doseq [{:keys [item-id from] :as input} inputs]
          (if-let [feeding-process (get-process graph from)]
            (when-not (some #(= item-id %) (->> feeding-process :outputs (map #(if (string? %) % (:item-id %)))))
              (log! :error (str "No matching output for input " input))
              (reset! ok? false))
            (do (log! :error (str "Could not find process " from " using " input))
                (reset! ok? false))))))
    @ok?))

(defn graph-semantics-ok?
  "This is used in spec testing of :flow-shop/graph. (See flow_shop.clj)."
  [graph]
  (and
   (= #{:DS-ref :process-id :inputs :outputs :resources :duration :subprocesses}
      (-> graph keys set))
   (outputs-exist-where-inputs-claim? graph)
   (inputs-match-in-hierarchy? graph)))

;;; --------------------------- The following are more generally applicable -----------------------------

(defn dispatch-ds-combine
  "Dispatch function for ds-combine - a pure function that combines SCR with ASCR"
  [tag _scr _ascr]
  (assert ((sdb/system-DS?) tag))
  tag)

(defmulti ds-combine
  "Pure function to combine a Schema-Conforming Response (SCR) with an existing
   Aggregated Schema-Conforming Response (ASCR). Returns the updated ASCR.
   This is a pure function with no side effects - no database operations."
  #'dispatch-ds-combine)

(defn dispatch-ds-complete?
  "Dispatch function for ds-complete? - a pure function that checks if an ASCR is complete"
  [tag _ascr]
  (assert ((sdb/system-DS?) tag))
  tag)

(defmulti ds-complete?
  "Pure function to check if an ASCR represents a complete Discovery Schema.
   Takes a DS tag and an ASCR, returns true if the DS is complete.
   This is a pure function with no side effects - no database operations."
  #'dispatch-ds-complete?)

(defmethod ds-combine :default
  [_tag scr ascr]
  (if (empty? ascr) scr (merge ascr scr)))

(defn dispatch-ascr-post-process!
  [tag _info]
  (assert ((sdb/system-DS?) tag))
  tag)

(defmulti ascr-post-process!
  "Perform project-related tasks on the project DB after completion of an ASCR (claims, SASTs).
   info: {:pid <project-id> :ascr-id <ascr-id>}. For a non-parametric DS, ascr-id = ds-id.
   For a parametric DS, ascr-id = :<ds-namespace>/<ds-name>--<question-topic>. From sched6."
  #'dispatch-ascr-post-process!)

(defmethod ascr-post-process! :default [_ _] nil)

(defn post-process-ascr!
  "Run ascr-post-process! for the completed ASCR, logging rather than throwing on failure."
  [pid ascr-id]
  (let [ds-id (pdb/ascr-id->ds-id ascr-id)]
    (try (when ((sdb/system-DS?) ds-id)
           (ascr-post-process! ds-id {:pid pid :ascr-id ascr-id}))
         (catch Exception e
           (log! :error (str "ascr-post-process! failed for " ascr-id ": " (.getMessage e)))))))

(defn dispatch-ds-transformer
  [tag]
  (when-not (= tag :default)
    (assert ((sdb/system-DS?) tag)))
  tag)

(defmulti ds-transformer
  "Return a Malli transformer for schema-driven JSON->EDN conversion of SCRs: JSON strings to (namespaced) keywords
   where the DS's schema says keyword, etc. From sched6."
  #'dispatch-ds-transformer)

(defmethod ds-transformer :default
  [_tag]
  (mt/transformer
   (mt/key-transformer {:decode keyword})
   {:name :ds-json
    :decoders
    {:keyword {:enter (fn [x]
                        (if (string? x)
                          (keyword (if (str/starts-with? x ":") (subs x 1) x))
                          x))
               ;; A keyword that won't read back (e.g. :labor hours/day) becomes a string again; validation rejects it.
               :leave (fn [x]
                        (if (and (keyword? x) (not= x (try (edn/read-string (str x)) (catch Exception _ nil))))
                          (subs (str x) 1)
                          x))}}
    :encoders
    {:keyword (fn [x]
                (if (keyword? x) (str x) x))}}
   (mt/json-transformer)))

(defn decode-scr
  "Decode an SCR (as the interviewer LLM wrote it) with the DS's Malli schema, when it has one; otherwise return it unchanged."
  [ds-id scr]
  (if-let [schema (sdb/get-DS-malli-schema ds-id)]
    (try (m/decode schema scr (ds-transformer ds-id))
         (catch Exception _ scr))
    scr))

(defn write-ds-lookup!
  "Make ds-id known to the system DB before its instructions are written."
  [ds-id]
  (sdb/write-ds-lookup! ds-id))

(defn annotated-schema
  "A Malli schema that accepts either a plain value or an annotated map {:val v :comment c}. From sched6."
  [value-schema]
  [:or
   value-schema
   [:map
    [:val value-schema]
    [:comment :string]]])

(defn validate-DS-instructions
  "Malli validate DS instructions (sched6 form) and the DS itself against its schema."
  [instructions ds-schema]
  (when-not (m/validate schema/DSinstructions instructions)
    (throw (ex-info "DS failed validation (instructions)" {:errors (me/humanize (m/explain schema/DSinstructions instructions))})))
  (when-not (m/validate ds-schema (:DS instructions))
    (throw (ex-info "DS failed validation (:DS itself)" {:errors (me/humanize (m/explain ds-schema (:DS instructions)))}))))

(defn dispatch-ds-valid?
  [tag _pid]
  (assert ((sdb/system-DS?) tag))
  tag)

(defmulti ds-valid? #'dispatch-ds-valid?)

(defn strip-annotations
  "Transfom the Discovery Schema argument in the following ways:
     1) Replace {:val v :comment c} maps with v.
     2) Remove property :comment wherever it occurs.
     3) Remove property :invented.
   This is typically used to make s/valid?-dation easier."
  [obj]
  (cond (and (map? obj)
             (contains? obj :val)) (strip-annotations (:val obj)) ; Sometimes they won't contain :comment.
        (map? obj) (reduce-kv (fn [m k v]
                                                             ;; Sometimes interviewers think we allow comment like this; we don't!
                                (if (#{:comment :invented} k)
                                  m
                                  (assoc m k (strip-annotations v))))
                              {} obj)
        (vector? obj) (mapv strip-annotations obj)
        :else obj))

(defn collect-keys-vals
  "Collect the values of the argument property, which is a key to some nested object in the argument obj."
  [obj prop]
  (let [result (atom #{})]
    (letfn [(ck [obj]
              (cond (map? obj) (doseq [[k v] obj] (if (= k prop) (swap! result conj v) (ck v)))
                    (vector? obj) (doseq [v obj] (ck v))))]
      (ck obj))
    @result))

(defn insert-by-id
  "The argument obj has a key SOMEWHERE, prop, the value of which is a vector.
   Conj the third argument object onto that vector.
   Return the modified object."
  [obj vec-prop add-this]
  (letfn [(i-by-i [obj]
            (cond (map? obj) (reduce-kv (fn [m k v]
                                          (if (= k vec-prop)
                                            (assoc m k (conj v add-this))
                                            (assoc m k (i-by-i v))))
                                        {} obj)
                  (vector? obj) (mapv i-by-i obj)
                  :else obj))]
    (i-by-i obj)))

(defn remove-by-id
  "The argument obj has a key SOMEWHERE, vec-prop, the value of which is a vector.
   There should be in that vector an element with that has and elem-prop of value elem-id.
   Remove the object that has that elem id and return the modified top-level object, obj"
  [obj vec-prop elem-prop elem-id]
  (letfn [(r-by-i [obj]
            (cond (map? obj) (reduce-kv (fn [m k v]
                                          (if (= k vec-prop)
                                            (assoc m k (reduce (fn [rr vv]
                                                                 (if (= elem-id (get vv elem-prop))
                                                                   rr
                                                                   (conj rr vv)))
                                                               [] v))
                                            (assoc m k (r-by-i v))))
                                        {} obj)
                  (vector? obj) (mapv r-by-i obj)
                  :else obj))]
    (r-by-i obj)))

(defn replace-by-id
  [obj vec-prop elem-prop add-this]
  (if-let [elem-id (get add-this elem-prop)]
    (-> obj
        (remove-by-id vec-prop elem-prop elem-id)
        (insert-by-id vec-prop add-this))
    (throw (ex-info "Couldn't find the elem to replace."
                    {:vec-prop elem-prop :add-this add-this}))))

(defn get-object
  "The argument object obj, contains (somewhere) a key property prop having value k,
   return the object at (prop = k)."
  [obj prop kval]
  (let [found (atom nil)]
    (letfn [(somewhere [obj]
              (or @found
                  (cond (map? obj) (doseq [[k v] obj]
                                     (when (and (= k prop) (= v kval))
                                       (reset! found obj))
                                     (somewhere v))
                        (vector? obj) (doseq [x obj] (somewhere x)))))]
      (somewhere obj)
      @found)))

(defn ^:admin rebuild-ascr-from-scrs
  "Admin function to rebuild an ASCR from all SCRs for a DS.
   Useful for testing or recovery scenarios.
   Returns the rebuilt ASCR without storing it."
  [pid ds-id]
  (let [scrs (pdb/get-msg-SCR pid ds-id)]
    (reduce (fn [ascr scr]
              (ds-combine ds-id scr ascr))
            {}
            scrs)))

;;; --------------------------- Parametric DS: question topics -----------------------------
(defn topic-string
  "A question topic as a string. Topics come from a source DS's property: usually strings, sometimes maps naming the thing."
  [x]
  (cond (string? x)  x
        (keyword? x) (name x)
        (map? x)     (some-> (some #(get x %) [:name :resource-type :area :id :title :val]) topic-string)
        :else        nil))

(defn question-topic-status
  "For parametric DS target-ds-id, the topics named so far by its source DS (e.g. :resources/warm-up :resource-types)
   in the project, and which of them have completed ASCRs. Returns a map with :ds-id :source-ds :source-property
   :remaining-question-topics :completed-question-topics."
  [pid target-ds-id]
  (let [{:DS-topics/keys [source-ds source-property]} (:question-topics (sdb/get-DS-instructions target-ds-id))
        raw (when source-ds (get (strip-annotations (:ascr/dstruct (pdb/get-ASCR pid source-ds))) source-property))
        topics (->> (if (sequential? raw) raw []) (keep topic-string) distinct vec)
        completed (->> (pdb/get-ASCRs-of-DS pid target-ds-id) (keep :ascr/question-topic) vec)
        done? (set (map sutil/safe-name completed))]
    {:ds-id target-ds-id
     :source-ds source-ds
     :source-property source-property
     :remaining-question-topics (filterv #(not (done? (sutil/safe-name %))) topics)
     :completed-question-topics completed}))

(defn available-question-topics
  "question-topic-status of every parametric DS whose source DS has an ASCR in the project."
  [pid]
  (->> (sdb/get-ds-question-topics-info)
       (filter #(pdb/ASCR-exists? pid (:source-ds %)))
       (mapv #(question-topic-status pid (:target-ds %)))))
