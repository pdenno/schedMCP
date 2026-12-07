(ns sched-tbd.tools.iviewr.domain.process.flow-shop
  "(1) Define a Discovery Schema for questioning about a flow-shop scheduling problem.
       As the case is with flow-shop problems, this structure defines the flow of work through resources.
   (2) Define well-formedness constraints for this structure. These can also be used to check the structures produced by the interviewer."
  (:require
   [mount.core :as mount :refer [defstate]]
   [sched-tbd.tools.orch.ds-util :as dsu :refer [annotated-schema]]
   [sched-tbd.system-db :as sdb]
   [sched-tbd.util :as util :refer [log!]]))

;;; ============================== Malli Schemas ==============================

(def quantity-schema
  [:map {:closed true}
   [:units (annotated-schema :string)]
   [:value-string (annotated-schema :string)]])

(def thing-with-quantity-schema
  [:map {:closed true}
   [:item-id (annotated-schema :string)]
   [:quantity quantity-schema]])

(def thing-with-origin-schema
  [:map {:closed true}
   [:item-id (annotated-schema :string)]
   [:from (annotated-schema :string)]])

(def thing-schema
  [:or
   :string
   thing-with-quantity-schema
   thing-with-origin-schema])

(def input-with-origin-schema
  [:map {:closed true}
   [:item-id :string]
   [:from :string]])

(def input-schema
  [:or
   thing-schema
   input-with-origin-schema])

(def subprocess-flow-schema
  [:or :string :keyword])

(def process-schema
  [:schema
   {:registry {::process
               [:map {:closed true}
                [:process-id (annotated-schema :string)]
                [:inputs {:optional true} (annotated-schema [:vector input-schema])]
                [:outputs {:optional true} (annotated-schema [:vector thing-schema])]
                [:resources {:optional true} (annotated-schema [:vector :string])]
                [:duration {:optional true} (annotated-schema quantity-schema)]
                [:optional? {:optional true} (annotated-schema :boolean)]
                [:subprocess-flow {:optional true} (annotated-schema subprocess-flow-schema)]
                [:subprocesses (annotated-schema [:vector [:ref ::process]])]]}}
   [:ref ::process]])

(def flow-shop-DS-schema
  [:map {:closed true}
   [:exhausted? {:optional true} (annotated-schema :boolean)]
   [:process-id (annotated-schema :string)]
   [:inputs (annotated-schema [:vector input-schema])]
   [:outputs (annotated-schema [:vector thing-schema])]
   [:resources (annotated-schema [:vector :string])]
   [:duration {:optional true} (annotated-schema quantity-schema)]
   [:subprocesses {:optional true} [:vector process-schema]]])

;;; ============================== DS Definition ==============================
(dsu/write-ds-lookup! :process/flow-shop)

(def flow-shop
  "A pprinted JSON version of this is what we'll provide to the interviewer at the start of a flow-shop problem.
   Like all DS, it is also stored in the system DB. See how at the bottom of this file.
   We use the data structure created by this DS to create something like functional flow block diagrams (FFBDs).
   In our notation, we infer concurrency by looking at relationships between inputs of one process and output of another.
   For the time being however, if the adjacent processes in the :subprocesses vector have the same inputs and outputs, we assume the are sequential.
   We aren't sure this makes sense, and it is likely that there are shortcomings in using matching on inputs and outputs to decide concurrency/sequentiality.
   For the time being we'll live with it. Maybe the ability to edit charts with help from an AI agent can be used to fix bugs."
  {:id :process/flow-shop
   :budget-decrement 0.10
   :keywords ["process sequence" "workcenter" "operation" "task duration" "operation inputs" "operation outputs"]

   :interview-objective (str "This DS assumes the interviewees' production processes are organized as a flow shop.\n"
                             "Use this DS to learn about the interviewees' production processes, their interrelation, inputs, outputs, and duration.\n"
                             "We use the information you gather to create functional flow block diagrams (FFBDs) of their processes that interviewees can review.\n"
                             "In the modeling you perform by completing this form, you represent concurrency of processes implicitly by having no value in outputs of one process as input to the next.\n"
                             "Conversely, if one element of 'subprocesses' has an 'output' that matches an 'input' of the hext process, we assume the are sequential.\n"
                             "\n"
                             "We might learn through further discussion that they actually don't want to develop a scheduling system to schedule their flow-shop.\n"
                             "For example, they might have in mind scheduling machine maintenance, not production.\n"
                             "This fact would not prevent us from pursuing the knowledge about how their production system operates captured by this DS.\n"
                             "Knowledge of the processes might prove useful later.\n")
   :DS
   {:exhausted? {:val true
                 :comment (str
                           "ITR: When you think you have all the key processes documented, including their 'inputs' 'outputs' 'resources' and 'durations', set this to true.\n"
                           "The DS example here is complete in that sense, so we set it to true.\n"
                           "You don't need to include this until you are ready to set it to true.")}
    :process-id {:val "pencil-manufacturing",
                 :comment "This is the top-level process. You can name it as you see fit; don't ask the interviewees."}

    :inputs {:val ["graphite", "clay", "water", "cedar wood", "metal", "eraser material", "paint"],
             :comment "These are all the raw materials used to make the product. It is a collection of all the raw materials in subprocesses."}

    :outputs {:val [{:item-id "finished pencils",
                     :quantity {:units "finished pencils" :value-string "100000"}}]
              :comment (str "inputs and outputs can either be simple strings like we used above, 'graphite', clay..., or objects like this, with an 'item-id' and 'quantity'.\n"
                            "Use disgression (mindful of the questioning budget) about where you ask for quantities. Start simple and pursue details were the budget allows.")}

    :resources {:val ["extruder", "kiln", "milling machine", "glue applicator", "shaping machine"],
                :comment "Resources, unlike inputs, are durable and reusable. Do not ask about quantities of resources; that's a conversation for another interviewer."},

    :duration {:val {:units "hours", :value-string "4"},
               :comment "We use a string for 'value-string' in case interviewees answer it something like 'it varies'"}

    :subprocesses [{:process-id "graphite-core-production",
                    :inputs ["graphite", "clay", "water"],
                    :outputs [{:item-id "finished graphite rods"
                               :quantity {:units "graphite cores" :value-string "100000"}}],
                    :resources ["mixer", "extruder", "kiln"],
                    :subprocesses [{:process-id "mix-graphite-and-clay",
                                    :inputs ["graphite", "clay", "water"],
                                    :outputs [{:item-id "graphite clay paste",
                                               :quantity {:units "liters", :value-string "100"}}],
                                    :resources ["mixer"],
                                    :duration {:units "hours", :value-string "1"}
                                    :subprocesses {:val []
                                                   :comment (str "We use empty array val values to signify that we don't think there are any interesting subprocess from the standpoint of scheduling.\n"
                                                                 "Of course, this could be updated later if subsequent discussion suggests we are wrong.")}}

                                   {:process-id "extrude-core",
                                    :inputs ["graphite clay paste"],
                                    :outputs [{:item-id "extruded graphite rods",
                                               :quantity {:units "extruded graphite core", :value-string "100000"}}],
                                    :resources ["extruder"],
                                    :duration {:units "minutes", :value-string "20"}
                                    :subprocesses []},

                                   {:process-id "dry-and-bake-core",
                                    :inputs ["extruded graphite rods"],
                                    :outputs [{:item-id "finished graphite rods",
                                               :quantity {:units "extruded graphite core", :value-string "100000"}}],
                                    :resources ["kiln"],
                                    :duration {:units "hours", :value-string "2"}
                                    :subprocesses []}]}

                   {:process-id "wood-casing-production",
                    :inputs ["cedar wood"],
                    :outputs ["wood slats with grooves"],
                    :resources ["milling machine"],
                    :subprocess-flow {:val "individuals-from-batch",
                                      :comment (str "The string 'individuals-from-batch' means that it isn't necessary to wait for all the slats to be created;\n"
                                                    "you can start 'cut-grooves-in-slats' as soon as the first slat is available.")}
                    :duration {:val {:units "hours", :value-string "2"}
                               :comment "Because 'individuals-from-batch', this process's duration is (roughly speaking) the same as maximum of the two subprocesses."}
                    :subprocesses [{:process-id "mill-wood-slats",
                                    :inputs ["cedar wood"],
                                    :outputs ["milled wood slats"],
                                    :resources ["milling machine"],
                                    :duration {:units "hours", :value-string "2"}
                                    :subprocess-flow {:val :individuals-from-batch,
                                                      :comment (str "'subprocess-flow' is about whether a batch must move through production steps as a batch or, alternatively, individuals from the batch can move.\n"
                                                                    "The string value 'individuals-from-batch' here means that it isn't necessary to wait for all the slats to be created, the process 'cut-grooves-in-slats'\n"
                                                                    "can start as soon as the first slat is available.")}
                                    :subprocesses []},

                                   {:process-id "cut-grooves-in-slats",
                                    :inputs ["milled wood slats"],
                                    :outputs ["wood slats with grooves"],
                                    :resources ["groove cutter"],
                                    :duration {:units "hours", :value-string "2"}
                                    :subprocesses []}]},

                   {:process-id "assemble",
                    :inputs {:val [{:item-id "finished graphite rods", :from "graphite-core-production"},
                                   {:item-id "wood slats with grooves", :from "wood-casing-production"}
                                   "metal", "erasers", "paint"]
                             :comment (str "The 'from' property names a process that must occur before a process that uses it as an input (e.g. this 'assembly' process).\n"
                                           "The 'from' property is essential to understanding process ordering and potential for concurrency.")}
                    :outputs ["finished pencil"],
                    :resources ["glue applicator", "shaping machine"],
                    :subprocesses [{:process-id "insert-core-into-slats",
                                    :inputs ["graphite core", "wood slats with grooves"],
                                    :outputs ["pencil blanks"],
                                    :resources ["glue applicator"],
                                    :subprocesses []},

                                   {:process-id "shape-and-paint-pencil",
                                    :inputs ["pencil blanks", "paint"],
                                    :outputs ["shaped and painted pencils"],
                                    :resources ["shaping machine", "painting station"],
                                    :subprocesses []},

                                   {:process-id "attach-eraser",
                                    :optional? {:val true,
                                                :comment "'optional?' means that the process does not occur for every product. Not every pencil has an eraser."}
                                    :inputs ["shaped and painted pencils", "metal", "erasers"],
                                    :outputs ["finished pencils"],
                                    :resources ["crimping tool"],
                                    :subprocesses []}]}]}})

;;; Validate at load time
(dsu/validate-DS-instructions flow-shop flow-shop-DS-schema)

;;; ============================== DS Util Methods ==============================
(defmethod dsu/ds-combine :process/flow-shop
  [_tag scr ascr]
  (letfn [(merge-subprocess-lists [old-subs new-subs]
            (let [old-by-id (into {} (map (fn [sp] [(:process-id sp) sp]) old-subs))
                  new-by-id (into {} (map (fn [sp] [(:process-id sp) sp]) new-subs))
                  ;; :subprocesses is the sequence of steps, so the order is data. Keep the
                  ;; order already established and append what is new, rather than iterating a
                  ;; set of ids -- that returned the steps in hash order, shuffling a flow shop
                  ;; on every combine, even when the SCR said nothing new. An SCR is usually a
                  ;; partial update (durations for two of nine steps); letting it dictate order
                  ;; would push the steps it did not mention to the end.
                  all-ids (distinct (concat (map :process-id old-subs) (map :process-id new-subs)))]
              (vec (for [sub-id all-ids]
                     (let [old-sp (get old-by-id sub-id)
                           new-sp (get new-by-id sub-id)]
                       (cond
                         (and old-sp new-sp) (merge-subprocess old-sp new-sp)
                         new-sp new-sp
                         old-sp old-sp))))))
          (merge-subprocess [old-sp new-sp]
            (let [merged (merge old-sp new-sp)]
              (if (and (:subprocesses old-sp) (:subprocesses new-sp)
                       (not-empty (:subprocesses old-sp)) (not-empty (:subprocesses new-sp)))
                (assoc merged :subprocesses
                       (merge-subprocess-lists (:subprocesses old-sp) (:subprocesses new-sp)))
                merged)))]
    (if (empty? ascr)
      scr
      (let [merged (merge ascr scr)]
        (if (and (:subprocesses ascr) (:subprocesses scr))
          (assoc merged :subprocesses
                 (merge-subprocess-lists (:subprocesses ascr) (:subprocesses scr)))
          merged)))))

(defn elaborated-obj?
  "Returns true if the process contains :duration, and (inputs or outputs)."
  [obj]
  (and (contains? obj :duration)
       (or (contains? obj :inputs)
           (contains? obj :outputs))))

(defn completeness-test
  "Check that every subprocess contains a duration or exhausted? = true."
  [{:keys [exhausted?] :as ascr}]
  (let [elaborated? (atom true)]
    (letfn [(ck-elab [obj]
              (when @elaborated?
                (cond (map? obj) (if (contains? obj :process-id)
                                   (if (elaborated-obj? obj)
                                     (doseq [[_ v] obj] (ck-elab v))
                                     (reset! elaborated? false))
                                   (doseq [[_ v] obj] (ck-elab v)))
                      (vector? obj) (doseq [v obj] (ck-elab v)))))]
      (or exhausted?
          (if (and (contains? ascr :subprocesses)
                   (> (-> ascr :subprocesses count) 0))
            (do (ck-elab (:subprocesses ascr)) @elaborated?)
            false)))))

(defmethod dsu/ds-complete? :process/flow-shop
  [_tag ascr]
  (let [stripped-ascr (dsu/strip-annotations ascr)]
    (completeness-test stripped-ascr)))

;;; ============================== Initialization ==============================
(defn init-flow-shop
  []
  (dsu/validate-DS-instructions flow-shop flow-shop-DS-schema)
  (let [ds-with-schema (assoc flow-shop :malli-schema-str (str flow-shop-DS-schema))]
    (when-not (sdb/same-DS-instructions? ds-with-schema)
      (log! :info "Updating flow-shop DS in system DB.")
      (sdb/put-DS-instructions! ds-with-schema))))

(defstate ds-mount
  :start (init-flow-shop))
