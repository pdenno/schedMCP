(ns sched-tbd.secrets
  "API keys, and whether we have the ones we need. Adapted from sched6.secrets.

   A key comes either from the environment the server was started in, or from the expert panel
   for the life of this process. Session keys are held in memory and NEVER written to disk,
   logged, or returned over HTTP: the status this namespace reports says only whether a key is
   present and where it came from.

   Missing keys are a mode, not an error. schedTBD starts without them and says what it cannot do."
  (:require
   [clojure.string :as str]
   [sched-tbd.util :refer [log!]]))

(defn- env [n] (not-empty (System/getenv n)))

(defn- roles-configured?
  "Same test as sched-tbd.llm/roles-configured? (which requires this namespace, so can't be used here)."
  []
  (some? (env "SCHEDTBD_REASON_MODEL")))

(defn known-keys
  "The keys this deployment might need, keyed by variable name.
   With role-based configuration (SCHEDTBD_REASON_MODEL set) these are SCHEDTBD_REASON_KEY and, if a
   mini model is configured, SCHEDTBD_MINI_KEY. Otherwise llm.clj uses OpenAI, so OPENAI_API_KEY."
  []
  (if (roles-configured?)
    (into {}
          (for [class [:reason :mini]
                :let [var-name (str "SCHEDTBD_" (str/upper-case (name class)) "_KEY")
                      model-var (str "SCHEDTBD_" (str/upper-case (name class)) "_MODEL")]
                :when (or (= class :reason) (env model-var))]
            [var-name
             {:label (str (str/capitalize (name class)) " model")
              :needed-for (if (= class :reason)
                            "The interviewer, the surrogate expert and The Concierge. Not needed if the endpoint serves without one."
                            "The lighter-weight model, where one is configured separately.")
              :required? false}]))
    {"OPENAI_API_KEY" {:label "OpenAI"
                       :needed-for "The interviewer, the surrogate expert and The Concierge."
                       :required? true}}))

;;; Keys entered in the panel this run. In memory only, by design.
(defonce ^:private session-keys (atom {}))

(defn api-key
  "The value for key-name: the session key if one was entered, else the environment.
   Returns nil when we have neither."
  [key-name]
  (or (get @session-keys key-name)
      (env key-name)))

(defn have-key?
  [key-name]
  (some? (api-key key-name)))

(defn set-key!
  "Hold key-name for the life of this process. The value is never logged."
  [key-name value]
  (if (and (string? value) (not (str/blank? value)))
    (do (swap! session-keys assoc key-name value)
        (log! :info (str "API key " key-name " set for this session (not persisted)."))
        true)
    false))

(defn clear-key!
  [key-name]
  (swap! session-keys dissoc key-name)
  (log! :info (str "API key " key-name " cleared for this session."))
  true)

(defn key-source
  "Where key-name is coming from: :session, :environment, or :missing."
  [key-name]
  (cond
    (contains? @session-keys key-name)      :session
    (env key-name)                          :environment
    :else                                   :missing))

(defn status
  "What the panel needs to tell the user, and nothing more. No key values here, ever.
   :ready? asks whether there is a model to talk to: with role-based configuration an endpoint may
   need no key at all; with OpenAI, the key is what's needed."
  []
  {:keys (mapv (fn [[k {:keys [label needed-for required?]}]]
                 {:name k
                  :label label
                  :needed-for needed-for
                  :required? required?
                  :source (key-source k)
                  :present? (have-key? k)})
               (sort (known-keys)))
   :roles? (roles-configured?)
   :ready? (if (roles-configured?) true (have-key? "OPENAI_API_KEY"))
   :model (env "SCHEDTBD_REASON_MODEL")
   :endpoint (env "SCHEDTBD_REASON_BASE_URL")})
