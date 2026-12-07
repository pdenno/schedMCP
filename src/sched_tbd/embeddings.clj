(ns sched-tbd.embeddings
  "Vector embeddings for semantic similarity search (relevant_q_and_a, discuss_with_expert, the surrogate agent).
   Adapted from sched6.embeddings. Like sched6, new embeddings are made with nomic-embed-text through Ollama
   (OLLAMA_URL, default http://localhost:11434).

   This namespace does no DB work; storing and searching embeddings is in project_db.clj."
  (:require
   [clojure.edn :as edn]
   [clojure.string :as str]
   [malli.core :as m]
   [malli.error :as me]
   [sched-tbd.schema :as schema]
   [sched-tbd.util :refer [log!]])
  (:import
   [dev.langchain4j.model.ollama OllamaEmbeddingModel]))

(def known-embedding-models
  "The embedding models we can use, keyed by the provider-qualified keyword stored on every vector.
   :dims is a sanity check, not a constraint."
  {:nomic/nomic-embed-text:v1.5 {:provider :ollama :model-name "nomic-embed-text:v1.5" :dims 768}})

(def embedding-model
  "Which model new embeddings are made with."
  (atom :nomic/nomic-embed-text:v1.5))

(defn ollama-url
  "Where Ollama is. Inside compose that is the service name; on a development machine, localhost."
  []
  (or (not-empty (System/getenv "OLLAMA_URL")) "http://localhost:11434"))

(defn- build-embedding-model
  [model-kw]
  (let [{:keys [model-name]} (or (get known-embedding-models model-kw)
                                 (throw (ex-info "Unknown embedding model" {:model model-kw})))]
    (-> (OllamaEmbeddingModel/builder) (.baseUrl (ollama-url)) (.modelName model-name) (.build))))

(def unavailable-until
  "When embedding last failed, don't try again until this time (ms). Every message is embedded, so without
   this a development machine with no Ollama would log a failure for each one."
  (atom 0))

(def retry-ms (* 5 60 1000))

(defn embedding-object
  "What gets stored: the vector as an EDN string beside the model that produced it."
  [embedding]
  (let [v (when embedding (vec embedding))]
    (when-not (and (seq v) (every? number? v))
      (throw (ex-info "Not a storable embedding: expected a non-empty sequence of numbers"
                      {:model @embedding-model :count (count v)})))
    (let [obj {:embedding/model @embedding-model :embedding/v (pr-str v)}]
      (when-not (m/validate schema/Embedding obj)
        (throw (ex-info (str "Not a storable embedding: " (me/humanize (m/explain schema/Embedding obj))) {})))
      obj)))

(defn embed-text
  "Generate a vector embedding for text, with the configured model or the one given.
   Returns a vector of numbers, or nil if embedding fails (or failed recently)."
  ([text] (embed-text text @embedding-model))
  ([text model-kw]
   (when (and text (not (str/blank? text)) (> (System/currentTimeMillis) @unavailable-until))
     (try
       (let [clean-text (-> text str/trim (str/replace #"\s+" " "))
             v (-> (build-embedding-model model-kw) (.embed clean-text) .content .vector vec)
             expected (get-in known-embedding-models [model-kw :dims])]
         (when (and expected (not= (count v) expected))
           (log! :warn (str "Unexpected embedding dimensions from " model-kw ": " (count v) " (expected " expected ")")))
         v)
       (catch Exception e
         (reset! unavailable-until (+ (System/currentTimeMillis) retry-ms))
         (log! :warn (str "Embedding with " model-kw " at " (ollama-url) " failed (" (.getMessage e)
                          "); semantic search is unavailable for the next " (quot retry-ms 60000) " minutes."))
         nil)))))

(defn parse-embedding
  "Read a stored embedding (the embedding entity, or a live vector) into {:v <vector> :model <keyword>}, or nil."
  [x]
  (cond
    (and (map? x) (contains? x :embedding/v))
    (when-let [v (try (edn/read-string (:embedding/v x)) (catch Exception _ nil))]
      {:v v :model (:embedding/model x)})

    (sequential? x) {:v (vec x) :model @embedding-model}

    :else nil))

(defn cosine-similarity
  "Cosine similarity of two vectors, in [-1, 1]; 0.0 when they can't be compared (different lengths)."
  [vec-a vec-b]
  (if (or (nil? vec-a) (nil? vec-b) (not= (count vec-a) (count vec-b)))
    0.0
    (let [dot-product (reduce + (map * vec-a vec-b))
          magnitude-a (Math/sqrt (reduce + (map #(* % %) vec-a)))
          magnitude-b (Math/sqrt (reduce + (map #(* % %) vec-b)))]
      (if (or (zero? magnitude-a) (zero? magnitude-b))
        0.0
        (/ dot-product (* magnitude-a magnitude-b))))))
