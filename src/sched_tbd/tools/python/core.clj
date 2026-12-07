(ns sched-tbd.tools.python.core
  "Adapted from sched6.tools.python.python-core. Run the Python scripts a solution carries (its post-processor now, pre-processors later) with uv.
   Each run happens in a working directory under data/project-repositories/<pid>/, the seed of the
   project repository a deployment would put on the user's computer. The script reads JSON on stdin
   and writes its result on stdout; it is killed if it runs past a timeout."
  (:require
   [clojure.java.io :as io]
   [clojure.java.shell]
   [clojure.string :as str]
   [sched-tbd.util :refer [log!]])
  (:import
   [java.util.concurrent TimeUnit]))

(def repositories-dir "data/project-repositories")

(def uv-path
  "uv runs the scripts, so a script can declare its dependencies in a PEP 723 header."
  (or (System/getenv "UV_PATH") "uv"))

(def python-path
  "What runs a script on a computer without uv: the system Python, so only the standard library is available."
  (or (System/getenv "PYTHON_PATH") "python3"))

(def uv-available?
  "Whether uv can be found; decided once, the first time a script runs."
  (delay (let [ok? (try (zero? (:exit (clojure.java.shell/sh uv-path "--version")))
                        (catch Exception _ false))]
           (when-not ok?
             (log! :warn (str "uv not found at '" uv-path "'; running Python scripts with " python-path " instead.")))
           ok?)))

(def default-timeout-ms 60000)

(defn work-dir
  "The directory data/project-repositories/<pid>/<path-parts...>, created if necessary."
  [pid & path-parts]
  (doto (apply io/file repositories-dir (name pid) path-parts) .mkdirs))

(defn run-script
  "Write code to script-name in directory dir and run it with uv, giving it stdin-str on stdin.
   Its stdin, stdout and stderr are kept beside it as <base>.stdin.json, <base>.stdout.txt and
   <base>.stderr.txt. Returns {:status :success|:error|:timeout, :out str, :err str, :exit int?, :time-ms long}."
  [{:keys [code dir script-name stdin-str timeout-ms]
    :or {script-name "script.py" stdin-str "" timeout-ms default-timeout-ms}}]
  (let [dir      (io/file dir)
        base     (str/replace script-name #"\.py$" "")
        in-file  (io/file dir (str base ".stdin.json"))
        out-file (io/file dir (str base ".stdout.txt"))
        err-file (io/file dir (str base ".stderr.txt"))
        _        (spit (io/file dir script-name) code)
        _        (spit in-file stdin-str)
        start    (System/currentTimeMillis)
        command  (if @uv-available?
                   [uv-path "run" "--no-project" "--quiet" script-name]
                   [python-path script-name])
        proc     (-> (ProcessBuilder. ^java.util.List command)
                     (.directory dir)
                     (.redirectInput in-file)
                     (.redirectOutput out-file)
                     (.redirectError err-file)
                     .start)
        done?    (.waitFor proc timeout-ms TimeUnit/MILLISECONDS)
        elapsed  (- (System/currentTimeMillis) start)]
    (when-not done?
      ;; uv runs python as a child; kill it too.
      (doseq [ph (iterator-seq (.iterator (.descendants proc)))]
        (.destroyForcibly ^java.lang.ProcessHandle ph))
      (.destroyForcibly proc)
      (.waitFor proc 5 TimeUnit/SECONDS))
    (let [out (slurp out-file)
          err (slurp err-file)
          result (cond (not done?)               {:status :timeout
                                                  :err (str "Killed after " timeout-ms " ms.\n" err)}
                       (zero? (.exitValue proc)) {:status :success :exit 0 :err err}
                       :else                     {:status :error :exit (.exitValue proc) :err err})]
      (log! (if (= :success (:status result)) :info :warn)
            (str "Python " (.getPath (io/file dir script-name)) " " (name (:status result)) " " elapsed "ms"))
      (assoc result :out out :time-ms elapsed))))
