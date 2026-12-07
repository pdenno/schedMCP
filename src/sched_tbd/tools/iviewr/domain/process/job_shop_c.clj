(ns sched-tbd.tools.iviewr.domain.process.job-shop-c
  "(1) Define a discovery schema for a job-shop scheduling problem with classifable job types.
       As the case is with job-shop problems, this structure defines work to be performed in typical job.
   (2) Define well-formedness constraints for this structure. These can also be used to check the structures produced by the interviewer."
  (:require
   [clojure.pprint :refer [cl-format pprint]]
   [mount.core :as mount :refer [defstate]]
   [sched-tbd.tools.orch.ds-util :as dsu :refer [annotated-schema]]
   [sched-tbd.system-db :as sdb]
   [sched-tbd.util :as util :refer [log!]]))

;;; ============================== Malli Schemas ==============================

(def quantity-schema
  [:map
   [:units (annotated-schema :string)]
   [:value-string (annotated-schema :string)]])

(def thing-with-quantity-schema
  [:map
   [:item-id (annotated-schema :string)]
   [:quantity quantity-schema]])

(def thing-with-origin-schema
  [:map
   [:item-id (annotated-schema :string)]
   [:from (annotated-schema :string)]])

(def thing-schema
  [:or
   :string
   thing-with-quantity-schema
   thing-with-origin-schema])

(def input-with-origin-schema
  [:map
   [:item-id :string]
   [:from :string]])

(def input-schema
  [:or
   thing-schema
   input-with-origin-schema])

(declare process-schema)

(def subprocess-flow-schema
  [:or :string :keyword])

(def process-schema
  [:schema
   {:registry {::process
               [:map
                [:process-id (annotated-schema :string)]
                [:inputs {:optional true} (annotated-schema [:vector input-schema])]
                [:outputs {:optional true} (annotated-schema [:vector thing-schema])]
                [:resources {:optional true} (annotated-schema [:vector :string])]
                [:duration {:optional true} (annotated-schema quantity-schema)]
                [:optional? {:optional true} (annotated-schema :boolean)]
                [:subprocess-flow {:optional true} (annotated-schema subprocess-flow-schema)]
                [:subprocesses {:optional true} (annotated-schema [:vector [:ref ::process]])]]}}
   [:ref ::process]])

(def job-shop-c-DS-schema
  [:map {:closed true}
   [:multiple-production-lines? (annotated-schema :boolean)]
   [:job-level-processes (annotated-schema [:vector process-schema])]])

(dsu/write-ds-lookup! :process/job-shop-classifiable)

(def job-shop-c
  "A pprinted (JSON?) version of this is what we'll provide to the interviewer at the start of Phase 2 of a job-shop-c problem."
  {:id :process/job-shop-classifiable
   :budget-decrement 0.05 ; Before 2026-02-21 this was 0.10, but it was exhausted on hydraulic cylinders. It is complex; it deserves 20 questions.
   :keywords ["process sequence" "workcenter" "operation" "task duration" "operation inputs" "operation outputs"]

   :interview-objective (str "These DS-INSTRUCTIONS assumes that\n"
                             "  (1) the interviewees' production processes are organized as a job shop, and\n"
                             "  (2) each of the jobs they undertake can be classified as following one of a small set of process plans.\n"
                             "The purpose of these DS-INSTRUCTIONS are to describe these process plans.\n"
                             "There are a few ways to go about this:\n"
                             "  *  One way is to describe a single encompassing flow-shop-like process where some tasks are optional for some jobs.\n"
                             "     In this arrangement, we'd expect information about what processes are optional to accompany each job.\n"
                             "     In this arrangement, it is not your responsibility to relate jobs to processes; just capture the processes.\n"
                             "\n"
                             "  *  A second way is to describe a collection of distinct flow-shop-like process plans, one of which applies to every job they will encounter.\n"
                             "     You would choose this if there are permutations in the ordering of tasks among the jobs.\n"
                             "     (You will see from the DS data structure below, that it does not provide a way describe these permuatations, thus the proliferation of process plans.)\n"
                             "     (By the way, you are free to mark tasks as optional in this approach, just as you might in the single encompassing flow-shop-like process described in the previous bullet.)\n"
                             "     You would choose this approach if, for example, they make a few very different products (like, for example, t-shirts and running shoes).\n"
                             "     It is possible that if they do make a few very different products, that they actually are talking about scheduling multiple production lines!\n"
                             "     There is a boolean in the DS, 'multiple-production-lines?' that you can set to true if you learn that they have in mind scheduling multiple flow-shop-like production lines;\n"
                             "     We'll deal with this problem later, in the resources interview."
                             "\n"
                             "Note that the data structures used to define processes here are like the one in the process/flow-shop DS instructions.\n"
                             "The principal differences are that (1) this one allows for multiple job-level processes, and (2) this one has the multiple-production-lines? property described above.")
   :DS
   {:multiple-production-lines? {:val false,
                                 :comment (str "This property is true only in the case that you learn that they run multiple flow-shop-like production lines that each support distinct process flows \n"
                                               "appropriate for only some jobs.")}
    :job-level-processes {:comment (str "This is a list of flow-shop-like processes as described in the interview-objectives above.\n"
                                        "The list only has one job-level process in it, but in your interveiw you can define many as described in the interview-objectives.")
                          :val [{:process-id {:val "pencil-manufacturing",
                                              :comment "This is the top-level process. You can name it as you see fit; don't ask the interviewees."}

                                 :inputs {:val ["graphite", "clay", "water", "cedar wood", "metal", "eraser material", "paint"],
                                          :comment "These are all the raw materials used to make the product. You can figure this out by looking at all the raw materials in the leaf processes."}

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
                                                 :outputs [{:item-id "graphite core"
                                                            :quantity {:units "graphite cores" :value-string "100000"}}],
                                                 :resources ["mixer", "extruder", "kiln"],
                                                 :subprocesses [{:process-id "mix-graphite-and-clay",
                                                                 :inputs ["graphite", "clay", "water"],
                                                                 :outputs [{:item-id "graphite-clay paste",
                                                                            :quantity {:units "liters", :value-string "100"}}],
                                                                 :resources ["mixer"],
                                                                 :duration {:units "hours", :value-string "1"}
                                                                 :subprocesses {:val []
                                                                                :comment (str "We use empty array val values to signify that we don't think there are any interesting sub-process from the standpoint of scheduling.\n"
                                                                                              "Of course, this could be updated later if subsequent discussion suggests we are wrong.")}}

                                                                {:process-id "extrude-core",
                                                                 :inputs ["graphite-clay paste"],
                                                                 :outputs [{:item-id "extruded graphite rods",
                                                                            :quantity {:units "extruded graphite core", :value-string "100000"}}],
                                                                 :resources ["extruder"],
                                                                 :duration {:units "minutes", :value-string "20"}
                                                                 :subprocesses []},

                                                                {:process-id "dry-and-bake-core",
                                                                 :inputs ["extruded graphite rods"],
                                                                 :outputs [{:item-id "extruded graphite rods",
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
                                                                                   :comment (str "'sub-process-flow' is about whether a batch must move through production steps as a batch or, alternatively, individuals from the batch can move.\n"
                                                                                                 "The string value 'individuals-from-batch' here means that it isn't necessary to wait for all the slats to be created, the process 'cut-grooves-in-slats'\n"
                                                                                                 "can start as soon as the first slat is available.")}
                                                                 :subprocesses []},

                                                                {:process-id "cut-grooves-in-slats",
                                                                 :inputs ["milled wood slats"],
                                                                 :outputs ["wood slats with grooves"],
                                                                 :resources ["groove cutter"],
                                                                 :duration {:units "hours", :value-string "2"}
                                                                 :subprocesses []}]},

                                                {:process-id "assembly",
                                                 :inputs {:val [{:item-id "graphite core", :from "graphite-core-production"},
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
                                                                 :subprocesses []}]}]}]}}})

;;; Validate at load time
(dsu/validate-DS-instructions job-shop-c job-shop-c-DS-schema)

;;; ============================== DS Util Methods ==============================
(defn elaborated-obj?
  "Returns true if the process contains :duration, and (inputs or outputs)."
  [obj]
  (and (contains? obj :duration)
       (or (contains? obj :inputs)
           (contains? obj :outputs))))

(defn completeness-test
  "Complete when every job-level-process (and any nested subprocess) is elaborated
   — has a :duration plus :inputs or :outputs — or exhausted? = true.
   The top-level container for job-shop-classifiable is :job-level-processes
   (not :subprocesses, which is flow-shop's container)."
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
          (if (and (contains? ascr :job-level-processes)
                   (> (-> ascr :job-level-processes count) 0))
            (do (ck-elab (:job-level-processes ascr)) @elaborated?)
            false)))))

;;; ToDo: This needs review. Borrowed from :process/flow-shop
(defmethod dsu/ds-combine :process/job-shop-classifiable
  [_tag scr ascr]
  (letfn [(merge-subprocess-lists [old-subs new-subs]
            (let [old-by-id (into {} (map (fn [sp] [(:process-id sp) sp]) old-subs))
                  new-by-id (into {} (map (fn [sp] [(:process-id sp) sp]) new-subs))
                  all-ids (into #{} (concat (keys old-by-id) (keys new-by-id)))]
              (vec (for [pid all-ids]
                     (let [old-sp (get old-by-id pid)
                           new-sp (get new-by-id pid)]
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

(defmethod dsu/ds-complete? :process/job-shop-classifiable
  [tag ascr]
  (let [ds (dsu/strip-annotations ascr)
        complete? (completeness-test ds)]
    (log! :warn (cl-format nil "{:log-comment \"This is the summary DS for ~A  (complete? =  ~A):~%~S\"}"
                           tag complete? (with-out-str (pprint ds))))
    complete?))

;;; ============================== Initialization ==============================
(defn init-job-shop-c
  []
  (dsu/validate-DS-instructions job-shop-c job-shop-c-DS-schema)
  (let [ds-with-schema (assoc job-shop-c :malli-schema-str (str job-shop-c-DS-schema))]
    (when-not (sdb/same-DS-instructions? ds-with-schema)
      (log! :info "Updating job-shop-classifiable DS in system DB.")
      (sdb/put-DS-instructions! ds-with-schema))))

(defstate ds-mount
  :start (init-job-shop-c))
