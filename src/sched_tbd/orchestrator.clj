(ns sched-tbd.orchestrator
  "Reaching the orchestrator from the panel.

   The orchestrator runs in OpenClaw, which exposes an OpenAI-compatible chat endpoint. The
   browser never talks to it: the gateway token is operator-grade, so the panel asks schedTBD and
   schedTBD asks OpenClaw. That also sidesteps cross-origin entirely. Adapted from sched6.orchestrator.

   Sessions are per project. Passing the pid as OpenAI's `user` makes OpenClaw derive a stable
   session key from it, so the conversation continues across messages the way the panel does.

   To the user this agent and the interviewer are both 'Your Design Partner'. The split is ours."
  (:require
   [clojure.string :as str]
   [clojure.data.json :as json]
   [sched-tbd.project-db :as pdb]
   [sched-tbd.util :refer [log!]])
  (:import
   [java.net URI]
   [java.net.http HttpClient HttpClient$Version HttpRequest HttpRequest$BodyPublishers
    HttpResponse$BodyHandlers]
   [java.time Duration]))

(defn gateway-url
  "Where OpenClaw is. Inside compose that is the service name; nothing outside the stack has one."
  []
  (or (not-empty (System/getenv "OPENCLAW_URL")) "http://openclaw:18789"))

(defn gateway-token
  []
  (not-empty (System/getenv "OPENCLAW_GATEWAY_TOKEN")))

(def model
  "OpenClaw's default agent. Which model that is belongs to OpenClaw's config, not to us."
  "openclaw/default")

(def request-timeout
  "An agent run can include an interview or a solver run, so this is long by HTTP standards."
  (Duration/ofMinutes 15))

(defn- client
  "HTTP/1.1 explicitly. Java's HttpClient defaults to HTTP/2 and, on a plaintext connection,
   offers an h2c upgrade that the gateway answers with 405 -- which looks for all the world like
   a wrong path or method until you notice curl works and this does not."
  []
  (-> (HttpClient/newBuilder)
      (.version HttpClient$Version/HTTP_1_1)
      (.connectTimeout (Duration/ofSeconds 10))
      (.build)))

(defn- post-json
  [path body]
  (let [req (-> (HttpRequest/newBuilder (URI. (str (gateway-url) path)))
                (.timeout request-timeout)
                (.header "Content-Type" "application/json")
                (.header "Authorization" (str "Bearer " (gateway-token)))
                (.POST (HttpRequest$BodyPublishers/ofString (json/write-str body)))
                (.build))]
    (.send (client) req (HttpResponse$BodyHandlers/ofString))))

(defn available?
  "Is there an orchestrator to talk to? False on a development machine with no OpenClaw running,
   which the panel needs to know so it can say so rather than appear broken."
  []
  (boolean
   (and (gateway-token)
        (try
          (let [req (-> (HttpRequest/newBuilder (URI. (str (gateway-url) "/v1/models")))
                        (.timeout (Duration/ofSeconds 5))
                        (.header "Authorization" (str "Bearer " (gateway-token)))
                        (.GET) (.build))]
            (= 200 (.statusCode (.send (client) req (HttpResponse$BodyHandlers/ofString)))))
          (catch Throwable _ false)))))

(defn- tool-calls
  "Names of the tools the agent called, in order. What the user sees as 'it is working'."
  [message]
  (->> (get message "tool_calls")
       (keep #(get-in % ["function" "name"]))
       vec))

(defn brief
  "Who the orchestrator is, sent with every request.

   Without it OpenClaw answers as its own general-purpose assistant -- asking to be given a
   name, offering to invent a surrogate expert -- which is not this system's job and reads to a
   manufacturer as though nothing works. A client system message does override that."
  [pid]
  (let [surrogate? (pdb/surrogate-project? pid)]
    (str "You are \"Your Design Partner\" in schedTBD, a system that builds production scheduling "
         "solutions with a manufacturer. You are speaking to that manufacturer, in a panel beside "
         "their project. The project is `" (name pid) "`; pass it as project_id to schedTBD's tools.\n\n"
         "You conduct the interview with schedTBD's tools: orch_get_progress to see where the project "
         "stands, orch_get_next_ds to choose a Discovery Schema (a topic), orch_start_ds_pursuit to "
         "begin it, and then, question by question, iviewr_formulate_question, "
         (if surrogate?
           "sur_answer (this project's expert is a simulated surrogate), "
           "iviewr_ask_expert (which puts the question to the person in the panel and returns their answer), ")
         "and iviewr_interpret_response with the answer. Use orch_complete_ds when a topic is done.\n\n"
         "You already have a name and a job, so never ask the user to name you and never describe "
         "your workspace, your memory or your file access. "
         (when-not surrogate?
           (str "Do not offer to create a surrogate expert unless the user asks for one: the person "
                "you are talking to IS the expert. "))
         "Be brief and concrete, in the manufacturer's own terms.")))

(defn- sse-events
  "The data: payloads of an SSE body, parsed, ignoring the [DONE] sentinel."
  [body]
  (->> (str/split-lines (str body))
       (keep (fn [line]
               (when (str/starts-with? line "data: ")
                 (let [payload (str/trim (subs line 6))]
                   (when-not (= payload "[DONE]")
                     (try (json/read-str payload) (catch Throwable _ nil)))))))))

(defn- delta-tool-names
  "Tool names appearing in streamed deltas. This is how OpenClaw reveals what it is doing:
   the non-streaming reply is only the final prose, so without streaming the panel has nothing
   to show during a turn that may run for minutes."
  [events]
  (->> events
       (mapcat #(get-in % ["choices" 0 "delta" "tool_calls"]))
       (keep #(get-in % ["function" "name"]))
       (remove str/blank?)
       distinct
       vec))

(defn- delta-text
  [events]
  (->> events
       (keep #(get-in % ["choices" 0 "delta" "content"]))
       (apply str)))

(defn ask-streaming
  "Ask the orchestrator with stream: true, reporting tool activity as it happens.
   on-tool is called with each newly-seen tool name. Returns {:text .. :tools [..] :model ..} or {:error ..};
   :model is the model name the gateway reports, for the project's technology record.

   The stream is read to completion before the text is returned -- the panel gets progress from
   on-tool, not partial prose -- because a half-written answer in the transcript is worse than a
   short wait with an honest status line."
  [pid text on-tool]
  (if-not (gateway-token)
    {:error "No design partner is configured (OPENCLAW_GATEWAY_TOKEN is not set). In a Docker installation it runs in OpenClaw."}
  (try
    (let [resp (post-json "/v1/chat/completions"
                          {:model model
                           :user (name pid)
                           :stream true
                           :messages [{:role "system" :content (brief pid)}
                                      {:role "user" :content text}]})
          status (.statusCode resp)]
      (if-not (= 200 status)
        {:error (str "The design partner could not be reached (HTTP " status ").")}
        (let [events (sse-events (.body resp))
              ;; An SSE response is 200 even when the run fails: the failure arrives as a
              ;; data: {"error": ...} event partway through. Without this a spent API key reads
              ;; as "finished without saying anything", which sends you looking in the wrong place.
              stream-error (some #(get-in % ["error" "message"]) events)
              tools (delta-tool-names events)
              streamed (str/trim (delta-text events))
              ;; Some replies arrive whole rather than as deltas; accept either.
              whole (some-> (last events) (get-in ["choices" 0 "message" "content"]) str str/trim)
              content (if (str/blank? streamed) (or whole "") streamed)]
          (doseq [t tools] (on-tool t))
          (cond
            stream-error
            (do (log! :warn (str "Orchestrator run failed: " stream-error))
                {:error (str "The design partner could not do that: " stream-error)})

            (str/blank? content)
            {:error "The design partner finished without saying anything."}

            :else {:text content :tools tools :model (some #(not-empty (get % "model")) events)}))))
    (catch java.net.http.HttpTimeoutException _
      {:error "The design partner is still working; it did not finish in time to reply here."})
    (catch Throwable e
      (log! :warn (str "Orchestrator stream failed: " (.getMessage e)))
      {:error "The design partner could not be reached."}))))

(defn ask
  "Put text to the orchestrator for project pid. Returns {:text .. :tools [..]} or {:error ..}."
  [pid text]
  (cond
    (not (gateway-token))
    {:error "No orchestrator is configured (OPENCLAW_GATEWAY_TOKEN is not set)."}

    :else
    (try
      (let [resp (post-json "/v1/chat/completions"
                            {:model model
                             :user (name pid)          ; per-project session on OpenClaw's side
                             :messages [{:role "system" :content (brief pid)}
                                        {:role "user" :content text}]})
            status (.statusCode resp)]
        (if-not (= 200 status)
          (do (log! :warn (str "Orchestrator returned " status ": " (subs (str (.body resp)) 0 (min 300 (count (str (.body resp)))))))
              {:error (str "The design partner could not be reached (HTTP " status ").")})
          (let [body (json/read-str (.body resp))
                message (get-in body ["choices" 0 "message"])
                content (str/trim (str (get message "content")))]
            {:text (if (str/blank? content)
                     "(The design partner finished without saying anything.)"
                     content)
             :tools (tool-calls message)})))
      (catch java.net.http.HttpTimeoutException _
        {:error "The design partner is still working; it did not finish in time to reply here."})
      (catch Throwable e
        (log! :warn (str "Orchestrator call failed: " (.getMessage e)))
        {:error "The design partner could not be reached."}))))
