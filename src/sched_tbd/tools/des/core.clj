(ns sched-tbd.tools.des.core
  "Discrete Event Simulation engine for multi-job production flow lines.
   Ported and adapted from MJPdes (github.com/usnistgov/MJPdes), by way of sched6.tools.des.des-core.
   It is pure computation: unlike the other tools ported from sched6 it takes no project_id."
  {:author "Peter Denno"}
  (:require
   [clojure.set]
   [fastmath.random :as r]
   [malli.core :as m]
   [malli.error :as me]
   [malli.json-schema :as mjson]
   [mount.core :refer [defstate]]
   [sched-tbd.json :as json]
   [sched-tbd.mcp-core :as mcore]
   [sched-tbd.mcp-util :as mutil]
   [sched-tbd.tool-system :as ts]
   [sched-tbd.util :refer [log!]]))

(def tool-types [:des-run-simulation])
(apply ts/ported-tool! tool-types)

;;; ===================== Records =====================

(defrecord Model [line entry-point jobmix params topology])
(defrecord ExpoMachine [name lambda mu W status up&down future discipline])
(defrecord ReliableMachine [name status future])
(defrecord Buffer [name N holding])
(defrecord JobType [portion w])
(defrecord Job [type id enters starts ends])

(defn machine? [m]
  (or (instance? ExpoMachine m)
      (instance? ReliableMachine m)))

(defn buffer? [b]
  (instance? Buffer b))

;;; ===================== stats =====================
(defn sample-exp
  "Sample from exponential distribution with given rate."
  [rate]
  (if (zero? rate)
    Double/POSITIVE_INFINITY
    (r/sample (r/distribution :exponential {:mean (/ 1.0 rate)}))))
(defn mean
  "Calculate mean of a sequence."
  [v]
  (if (empty? v)
    0.0
    (double (/ (apply + v) (count v)))))

(defn variance
  "Calculate variance of a sequence: Var(X) = E[(X - mu)^2]"
  [v]
  (if (empty? v)
    0.0
    (let [avg (mean v)]
      (mean (map (fn [x]
                   (let [dif (- x avg)]
                     (* dif dif)))
                 v)))))

;;; ===================== Up/Down Event Generation =====================

(defn expo-up&down-init-event
  "Return the initial event for an exponential machine."
  [lambda mu]
  (let [up? (< (rand) (/ mu (+ lambda mu)))]
    [0 (if up? :down :up) (sample-exp (if up? lambda mu))]))

(defn expo-up&down
  "Return a lazy-seq generator for the up/down events of an exponential machine.
   Events look like: [<index> (:up | :down) <time-point>]"
  [lambda mu start]
  (if (zero? lambda)
    '([0 :down ##Inf])
    (iterate (fn [[n event etime]]
               [(inc n)
                (if (= :up event) :down :up)
                (+ etime (sample-exp (if (= :up event) lambda mu)))])
             start)))

(defn machine-future
  "Return the next event for the machine."
  [model m]
  (let [now (:clock model)]
    (first (drop-while #(< (nth % 2) now) (-> model :line m :up&down)))))

;;; ===================== End Time Calculation =====================

(defn end-time
  "Calculate when the job will end, accounting for machine up/down events."
  [model dur m]
  (loop [not-achieved dur
         now (:clock model)
         up&down (drop-while #(< (nth % 2) now) (-> model :line m :up&down))]
    (let [[_ event etime] (first up&down)]
      (if (= event :up)
        (recur not-achieved etime (rest up&down))
        (if (> (- etime now) not-achieved)
          (+ now not-achieved)
          (recur (- not-achieved (- etime now))
                 etime
                 (rest up&down)))))))

;;; ===================== Clock Management =====================

(defn advance-clock
  "Move clock forward in time."
  [model new-clock]
  (when (> (:clock model) new-clock)
    (throw (ex-info "clock running backwards"
                    {:clock (:clock model) :new-clock new-clock})))
  (assoc model :clock new-clock))

;;; ===================== Actions =====================

(defn bring-machine-up
  "Update :future on a down machine."
  [model m]
  (let [[n _ _] (-> model :line m :future)
        next-state (first (drop-while #(<= (first %) n)
                                      (-> model :line m :up&down)))]
    (assoc-in model [:line m :future] next-state)))

(defn bring-machine-down
  "Update :future on an up machine."
  [model m]
  (let [[n _ _] (-> model :line m :future)
        next-state (first (drop-while #(<= (first %) n)
                                      (-> model :line m :up&down)))]
    (assoc-in model [:line m :future] next-state)))

(defn new-job
  "Randomly provide a new job type according to jobmix."
  [model]
  (let [choose (rand)
        jtype (loop [portions (map (fn [[k v]] [k (:portion v)]) (:jobmix model))
                     accum (second (first portions))]
                (when (seq portions)
                  (let [[jobtype portion] (first portions)]
                    (if (<= choose accum)
                      jobtype
                      (recur (rest portions)
                             (+ accum portion))))))]
    (map->Job {:type jtype :id (inc (:current-job (:params model)))})))

;;; ===================== Topology Navigation =====================

(defn buffers-to
  "Return the name of the buffer that the named machine buffers to.
   (Returns the element after the argument in topology.)"
  [model m-name]
  (let [top (:topology model)
        pos (.indexOf ^clojure.lang.PersistentVector top m-name)]
    (when (and (>= pos 0) (< pos (dec (count top))))
      (nth top (inc pos)))))

(defn takes-from
  "Return the buffer that the named machine takes work from.
   (Returns the element before the argument in topology.)"
  [model m-name]
  (let [top (:topology model)
        pos (.indexOf ^clojure.lang.PersistentVector top m-name)]
    (when (> pos 0)
      (nth top (dec pos)))))

;;; ===================== Machine State =====================

(defn up?
  "Returns true if the machine is currently up (next event is :down)."
  [mach]
  (= :down (second (:future mach))))

(defn down?
  "Returns true if the machine is currently down (next event is :up)."
  [mach]
  (= :up (second (:future mach))))

(defn finished?
  "Returns true if the machine either does not have a job
   or has one that is complete (clock >= ends)."
  [model mach]
  (let [status (:status mach)]
    (or (not status)
        (>= (:clock model) (:ends status)))))

(defn occupied?
  "Returns true if machine has a job (running or blocked)."
  [mach]
  (some? (:status mach)))

;;; ===================== Buffer State =====================

(defn feed-buffer-empty?
  "Returns true if buffer feeding machine is empty."
  [model mach]
  (when (not= (:name mach) (:entry-point model))
    (let [buf (get (:line model) (takes-from model (:name mach)))]
      (zero? (count (:holding buf))))))

(defn buffer-full?
  "Returns true if the buffer that machine places completed work on is full."
  [model mach]
  (when-let [buf (get (:line model) (buffers-to model (:name mach)))]
    (== (count (:holding buf)) (:N buf))))

;;; ===================== Processing Time =====================
(defn job-requires
  "Total time that job j requires on machine m: (w_{ij}/W_i)"
  [model job m]
  (let [mach (-> model :line m)
        W (or (:W mach) 1.0)
        w (get-in (:jobmix model) [(:type job) :w m])]
    (/ w W)))

;;; ===================== Statistics =====================
(defn add-job
  "Add a job to the line entry point machine."
  [model j m]
  (let [ends (end-time model (job-requires model j m) m)
        job (-> j
                (assoc :enters (:clock model))
                (assoc :starts (:clock model))
                (assoc :ends ends))]
    (-> model
        (update-in [:params :current-job] inc)
        (assoc-in [:line m :status] job)
        (assoc-in [:line m :future] (machine-future model m)))))

(defn advance2machine
  "Move a job off the buffer onto a machine."
  [model m]
  (let [b-name (takes-from model m)
        b (-> model :line b-name)
        job (-> (first (:holding b))
                (assoc :starts (:clock model)))
        ends (end-time model (job-requires model job m) m)
        job (assoc job :ends ends)]
    (-> model
        (assoc-in [:line m :status] job)
        (assoc-in [:line m :future] (machine-future model m))
        (update-in [:line b-name :holding] #(vec (rest %))))))

(defn advance2buffer
  "Move a job from machine to buffer (or exit the system)."
  [model m]
  (let [mach (-> model :line m)
        job (:status mach)
        b? (buffers-to model m)]
    (as-> model ?m
      (assoc-in ?m [:line m :status] nil)
      (if b?
        (update-in ?m [:line b? :holding] conj job)
        ;; Job exits the system - record for statistics
        (-> ?m
            (update-in [:params :completed-jobs] (fnil inc 0))
            (update-in [:params :residence-sum] (fnil + 0)
                       (- (:clock ?m) (:enters job))))))))

;;; ===================== State Tracking =====================

(defn new-blocked [model m]
  (update model :blocked conj m))

(defn new-unblocked [model m]
  (update model :blocked disj m))

(defn new-starved [model m]
  (update model :starved conj m))

(defn new-unstarved [model m]
  (update model :starved disj m))

;;; ===================== Action Discovery =====================

(defn machines
  "Return the machine maps of the model."
  [model]
  (map #(get (:line model) %) (:machines model)))

(defn add-job?
  "Return action to start a job on entry-point machine."
  [model]
  (let [m (:entry-point model)
        mach (-> model :line m)]
    (when (and (not (occupied? mach))
               (not ((:blocked model) m))
               (up? mach)
               (or (= :BAS (:discipline mach))
                   (and (= :BBS (:discipline mach))
                        (not (buffer-full? model mach)))))
      [{:time (:clock model) :fn add-job :args (list (new-job model) m)}])))

(defn bring-machine-up?
  "Return actions to bring down machines up."
  [model]
  (let [bring-up (filter down? (machines model))]
    (when (seq bring-up)
      (mapv (fn [mn] {:time (nth (:future mn) 2)
                      :fn bring-machine-up :args (list (:name mn))})
            bring-up))))

(defn bring-machine-down?
  "Return actions to bring up machines down."
  [model]
  (let [bring-down (filter up? (machines model))]
    (when (seq bring-down)
      (mapv (fn [mn] {:time (nth (:future mn) 2)
                      :fn bring-machine-down :args (list (:name mn))})
            bring-down))))

(defn advance2buffer?
  "Return actions to move jobs to buffers."
  [model]
  (let [blocked (:blocked model)
        advance (filter #(and (occupied? %)
                              (not (blocked (:name %)))
                              (not (buffer-full? model %)))
                        (machines model))]
    (when (seq advance)
      (mapv (fn [mn] {:time (max (:clock model) (:ends (:status mn)))
                      :fn advance2buffer :args (list (:name mn))})
            advance))))

(defn advance2machine?
  "Return actions to move jobs onto machines."
  [model]
  (let [entry-machine (:entry-point model)
        blocked (:blocked model)
        starved (:starved model)
        jm2dm? (:jm2dm model)
        advance (filter #(let [m (:name %)]
                           (and (or (up? %) jm2dm?)
                                (not= m entry-machine)
                                (not (blocked m))
                                (not (starved m))
                                (not (occupied? %))
                                (not (feed-buffer-empty? model %))
                                (or (= :BAS (:discipline %))
                                    (and (= :BBS (:discipline %))
                                         (not (buffer-full? model %))))))
                        (machines model))]
    (when (seq advance)
      (mapv (fn [mn] {:time (:clock model) :fn advance2machine :args (list (:name mn))})
            advance))))

(defn new-blocked?
  "Return actions for newly blocked machines."
  [model]
  (let [new-block (filter #(and (not ((:blocked model) (:name %)))
                                (buffer-full? model %)
                                (occupied? %))
                          (machines model))]
    (when (seq new-block)
      (mapv (fn [mn] {:time (-> mn :status :ends)
                      :fn new-blocked :args (list (:name mn))})
            new-block))))

(defn new-unblocked?
  "Return actions for newly unblocked machines."
  [model]
  (let [new-unblock (filter #(and ((:blocked model) (:name %))
                                  (not (buffer-full? model %)))
                            (machines model))]
    (when (seq new-unblock)
      (mapv (fn [mn] {:time (:clock model) :fn new-unblocked :args (list (:name mn))})
            new-unblock))))

(defn new-starved?
  "Return actions for newly starved machines."
  [model]
  (let [new-starve (filter #(and (not ((:starved model) (:name %)))
                                 (finished? model %)
                                 (feed-buffer-empty? model %))
                           (machines model))]
    (when (seq new-starve)
      (mapv (fn [mn] {:time (:clock model) :fn new-starved :args (list (:name mn))})
            new-starve))))

(defn new-unstarved?
  "Return actions for newly unstarved machines."
  [model]
  (let [new-unstarve (filter #(and ((:starved model) (:name %))
                                   (not (feed-buffer-empty? model %)))
                             (machines model))]
    (when (seq new-unstarve)
      (mapv (fn [mn] {:time (:clock model) :fn new-unstarved :args (list (:name mn))})
            new-unstarve))))

(defn get-time
  "Get time from action (may be number or function)."
  [model act]
  (if (number? (:time act))
    (:time act)
    ((:time act) model act)))

(defn runables
  "Return all actions that can occur at the next time increment."
  [model]
  (let [all (concat (add-job? model)
                    (bring-machine-up? model)
                    (bring-machine-down? model)
                    (advance2buffer? model)
                    (advance2machine? model)
                    (new-starved? model)
                    (new-unstarved? model)
                    (new-blocked? model)
                    (new-unblocked? model))]
    (when (seq all)
      (let [min-time (apply min (map #(get-time model %) all))]
        (filter #(= (get-time model %) min-time) all)))))

(defn run-action
  "Run a single action, returning the model."
  [model act]
  (apply (partial (:fn act) model) (:args act)))

;;; ===================== Model Preprocessing =====================

(defn preprocess-equip
  "Initialize equipment for simulation."
  [[k e]]
  (cond
    (instance? ExpoMachine e)
    (let [lambda (:lambda e)
          mu (:mu e)
          discipline (or (:discipline e) :BAS)
          first-event (expo-up&down-init-event lambda mu)]
      [k (-> e
             (assoc :name k)
             (assoc :discipline discipline)
             (assoc :up&down (expo-up&down lambda mu first-event))
             (assoc :future first-event))])

    (instance? ReliableMachine e)
    [k (-> e
           (assoc :future [0 :down Double/POSITIVE_INFINITY])
           (assoc :name k))]

    (instance? Buffer e)
    [k (-> e
           (assoc :holding [])
           (assoc :name k))]

    :else [k e]))

(defn preprocess-model
  "Initialize model for simulation."
  [model]
  (-> model
      (assoc :line (into (sorted-map) (map preprocess-equip (:line model))))
      (assoc :machines (filterv #(machine? (get (:line model) %)) (:topology model)))
      (assoc :buffers (filterv #(buffer? (get (:line model) %)) (:topology model)))
      (assoc :clock 0.0)
      (assoc :blocked #{})
      (assoc :starved #{})
      (assoc :jm2dm false)
      (assoc-in [:params :current-job] 0)
      (assoc-in [:params :completed-jobs] 0)
      (assoc-in [:params :residence-sum] 0.0)))

;;; ===================== Results Calculation =====================

(defn calc-basics
  "Produce results containing throughput, blocked/starved percentages."
  [model log]
  (let [warm-up-time (:warm-up-time (:params model))
        run-time (- (:run-to-time (:params model)) warm-up-time)
        completed (get-in model [:params :completed-jobs] 0)
        residence-sum (get-in model [:params :residence-sum] 0.0)]
    {:runtime run-time
     :throughput (if (zero? run-time) 0.0 (float (/ completed run-time)))
     :number-of-jobs completed
     :observed-residence-time (if (zero? completed) 0.0 (/ residence-sum completed))
     :blocked (into {} (map #(vector % (/ (get-in log [% :blocked] 0) run-time))
                            (:machines model)))
     :starved (into {} (map #(vector % (/ (get-in log [% :starved] 0) run-time))
                            (:machines model)))
     :avg-buffer-occupancy (into {} (map #(vector % (/ (get-in log [% :occupancy-sum] 0)
                                                       run-time))
                                         (:buffers model)))}))

(defn calc-bneck
  "Identify bottleneck machine."
  [res model]
  (let [m-order (:machines model)]
    (if (< (count m-order) 2)
      res
      (let [severity (into {}
                           (map-indexed
                            (fn [i m]
                              [m (+ (Math/abs (- (get-in res [:blocked m] 0)
                                                 (get-in res [:starved (get m-order (inc i) m)] 0))))])
                            (butlast m-order)))
            max-val (apply max (vals severity))]
        (assoc res :bottleneck-machine
               (ffirst (filter (fn [[_ v]] (= v max-val)) severity)))))))

(defn analyze-results
  "Analyze simulation results."
  [model log]
  (-> (calc-basics model log)
      (calc-bneck model)))

;;; ===================== Main Loop =====================

(defn main-loop
  "Run the simulation to completion."
  [model]
  (let [warm-up-time (:warm-up-time (:params model))
        run-to-time (:run-to-time (:params model))
        model (preprocess-model model)]
    (loop [model model
           log {}
           last-clock 0.0]
      (if-let [acts (runables model)]
        (let [act-time (get-time model (first acts))
              model (advance-clock model act-time)
              model (reduce run-action model acts)
              ;; Update log after warm-up
              log (if (> (:clock model) warm-up-time)
                    (let [dt (- (:clock model) (max last-clock warm-up-time))]
                      (as-> log ?log
                        ;; Track blocked time
                        (reduce (fn [l m]
                                  (if ((:blocked model) m)
                                    (update-in l [m :blocked] (fnil + 0) dt)
                                    l))
                                ?log (:machines model))
                        ;; Track starved time
                        (reduce (fn [l m]
                                  (if ((:starved model) m)
                                    (update-in l [m :starved] (fnil + 0) dt)
                                    l))
                                ?log (:machines model))
                        ;; Track buffer occupancy
                        (reduce (fn [l b]
                                  (update-in l [b :occupancy-sum] (fnil + 0)
                                             (* dt (count (get-in model [:line b :holding])))))
                                ?log (:buffers model))))
                    log)]
          (if (>= (:clock model) run-to-time)
            (analyze-results model log)
            (recur model log (:clock model))))
        ;; No more actions possible
        (analyze-results model log)))))

;;; ===================== API =====================

(defn run-simulation
  "Run a DES simulation with given model parameters.
   Returns results map with throughput, blocked/starved percentages, etc."
  [{:keys [line topology entry-point jobmix warm-up-time run-to-time]}]
  (let [model (map->Model
               {:line (into {} (map (fn [[k v]] [k v]) line))
                :topology (vec topology)
                :entry-point entry-point
                :jobmix (into {} (map (fn [[k v]] [k (map->JobType v)]) jobmix))
                :params {:warm-up-time warm-up-time
                         :run-to-time run-to-time}})]
    (main-loop model)))

;;; ===================== Helper Functions =====================

(defn parse-machine
  "Convert MCP input machine to DES record."
  [{:keys [type name lambda mu W]}]
  (let [k (keyword name)]
    (case type
      :expo [k (map->ExpoMachine {:name k :lambda lambda :mu mu :W (or W 1.0)})]
      :reliable [k (map->ReliableMachine {:name k})]
      (throw (ex-info "Unknown machine type" {:type type})))))

(defn parse-buffer
  "Convert MCP input buffer to DES record."
  [{:keys [name capacity]}]
  (let [k (keyword name)]
    [k (map->Buffer {:name k :N capacity})]))

(defn parse-jobtype
  "Convert MCP input job type to DES record."
  [{:keys [name portion processing_times]}]
  [(keyword name) {:portion portion
                   :w (into {} (map (fn [[k v]] [(keyword k) v]) processing_times))}])

(defn build-model-from-params
  "Build a DES model from MCP tool parameters."
  [{:keys [line topology entry_point jobmix warm_up_time run_to_time]}]
  (let [machines (filter #(#{:expo :reliable} (:type %)) line)
        buffers (filter #(= :buffer (:type %)) line)]
    {:line (merge (into {} (map parse-machine machines))
                  (into {} (map parse-buffer buffers)))
     :topology (mapv keyword topology)
     :entry-point (keyword entry_point)
     :jobmix (into {} (map parse-jobtype jobmix))
     :warm-up-time (or warm_up_time 1000)
     :run-to-time (or run_to_time 10000)}))

;;; ===================== MCP Tool: des_run_simulation =====================

(defmethod ts/tool-description :des-run-simulation [_]
  (str "Run a discrete event simulation of a manufacturing flow line. "
       "Simulates multi-job production with stochastic machine failures and repairs. "
       "Returns throughput, blocked/starved percentages, buffer occupancy, and bottleneck identification."))

(def DesRunSimulation
  (m/schema
   [:map {:closed true :description "Parameters to the des_run_simulation tool"}
    [:line {:description "Array of equipment (machines and buffers) in the line"}
     [:vector [:map
               [:type {:description "Equipment type: expo (exponential machine), reliable (never fails), or buffer"}
                ;; Keyword enum: json/mcp-json2clj decodes an enum value to a keyword, so a
                ;; string enum here rejected every call.
                [:enum :expo :reliable :buffer]]
               [:name {:description "Unique identifier for this equipment"} :string]
               [:lambda {:optional true :description "Failure rate (expo machines only)"} number?]
               [:mu {:optional true :description "Repair rate (expo machines only)"} number?]
               [:W {:optional true :description "Work capacity multiplier (machines, default 1.0)"} number?]
               [:capacity {:optional true :description "Buffer capacity (buffers only)"} :int]]]]
    [:topology {:description "Ordered list of equipment names defining the flow line"}
     [:vector :string]]
    [:entry_point {:description "Name of the first machine where jobs enter"} :string]
    [:jobmix {:description "Array of job types with portions and processing times"}
     [:vector [:map
               [:name {:description "Job type name"} :string]
               [:portion {:description "Fraction of jobs of this type (0-1)"} number?]
               [:processing_times {:description "Map of machine name to processing time"} :map]]]]
    [:warm_up_time {:optional true :description "Simulation warm-up time (statistics collected after this)"} number?]
    [:run_to_time {:optional true :description "Total simulation time"} number?]
    [:num_runs {:optional true :description "Number of simulation runs to average (default 1)"} :int]]))

(defmethod ts/tool-schema :des-run-simulation [_]
  (mjson/transform DesRunSimulation))

(defmethod ts/validate-inputs :des-run-simulation [_ inputs]
  ;; Every branch has to answer {:valid? true/false}: tool-system reads :valid? and throws on
  ;; anything falsey, so falling off the end with nil rejected the inputs it had just approved.
  (let [decoded (m/decode DesRunSimulation inputs json/mcp-json2clj)
        jobmix (:jobmix decoded)
        portions (when jobmix (reduce + 0 (map :portion jobmix)))]
    (cond
      (not (m/validate DesRunSimulation decoded))
      {:valid? false :error (str (me/humanize (m/explain DesRunSimulation decoded)))}

      (and portions (> (Math/abs (- portions 1.0)) 0.01))
      {:valid? false :error (str "jobmix portions must sum to 1.0, got " portions)}

      :else {:valid? true})))

(defmethod ts/execute-tool :des-run-simulation
  [_ inputs]
  (try
    (let [{:keys [num_runs] :as decoded} (m/decode DesRunSimulation inputs json/mcp-json2clj)
          num-runs (or num_runs 1)
          model-params (build-model-from-params decoded)
          _ (log! :info (str "Running DES simulation: "
                             (count (:line model-params)) " equipment, "
                             num-runs " run(s), "
                             "run-to-time=" (:run-to-time model-params)))
          ;; Run simulation(s)
          results (if (= 1 num-runs)
                    (run-simulation model-params)
                    ;; Average multiple runs
                    (let [all-results (repeatedly num-runs #(run-simulation model-params))]
                      {:runtime (:runtime (first all-results))
                       :throughput (/ (reduce + (map :throughput all-results)) num-runs)
                       :number-of-jobs (/ (reduce + (map :number-of-jobs all-results)) num-runs)
                       :observed-residence-time (/ (reduce + (map :observed-residence-time all-results)) num-runs)
                       :blocked (let [machines (keys (:blocked (first all-results)))]
                                  (into {} (map (fn [m]
                                                  [m (/ (reduce + (map #(get-in % [:blocked m] 0) all-results))
                                                        num-runs)])
                                                machines)))
                       :starved (let [machines (keys (:starved (first all-results)))]
                                  (into {} (map (fn [m]
                                                  [m (/ (reduce + (map #(get-in % [:starved m] 0) all-results))
                                                        num-runs)])
                                                machines)))
                       :avg-buffer-occupancy (let [buffers (keys (:avg-buffer-occupancy (first all-results)))]
                                               (into {} (map (fn [b]
                                                               [b (/ (reduce + (map #(get-in % [:avg-buffer-occupancy b] 0) all-results))
                                                                     num-runs)])
                                                             buffers)))
                       :bottleneck-machine (:bottleneck-machine (first all-results))
                       :num-runs num-runs}))]
      (log! :info (str "DES simulation complete: TP=" (format "%.4f" (:throughput results))
                       " bottleneck=" (:bottleneck-machine results)))
      {:status "success"
       :results results})
    (catch Exception e
      (log! :error (str "DES simulation error: " (.getMessage e)))
      {:status "error"
       :message (str "Simulation error: " (.getMessage e))})))

(defmethod ts/format-results :des-run-simulation [_ result]
  (if (= "error" (:status result))
    {:result [(str "Error: " (:message result))]
     :error true}
    {:result [(json/write-str
               {:status "success"
                :throughput (get-in result [:results :throughput])
                :number-of-jobs (get-in result [:results :number-of-jobs])
                :observed-residence-time (get-in result [:results :observed-residence-time])
                :blocked (get-in result [:results :blocked])
                :starved (get-in result [:results :starved])
                :avg-buffer-occupancy (get-in result [:results :avg-buffer-occupancy])
                :bottleneck-machine (get-in result [:results :bottleneck-machine])
                :runtime (get-in result [:results :runtime])})]
     :error false}))

;;; ===================== Tool Registration =====================
(defstate des-tools
  :start (mutil/add-tools    @mcore/mcp-server-atm tool-types)
  :stop  (mutil/remove-tools @mcore/mcp-server-atm tool-types))
