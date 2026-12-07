(ns sched-tbd.json
  "JSON for the tools ported from sched6 (jsonista), and the Malli transformer that decodes MCP tool inputs.
   Adapted from sched6.json."
  (:require
   [clojure.string :as str]
   [jsonista.core :as j]
   [malli.transform :as mt]))

(def pretty-mapper
  (j/object-mapper {:pretty true}))

(defn write-str
  "Write x as JSON. Keywords (keys and values) keep their namespace, e.g. :process/flow-shop -> \"process/flow-shop\"."
  ([x] (write-str x j/default-object-mapper))
  ([x mapper] (j/write-value-as-string x mapper))
  ([x mapper _] (j/write-value-as-string x mapper)))

(def keyword-mapper
  (j/object-mapper {:decode-key-fn keyword}))

(defn read-str
  "Read JSON. With any option (e.g. :key-fn keyword), keys are keywordized."
  ([s] (j/read-value s))
  ([s & _opts] (j/read-value s keyword-mapper)))

(defn- string->keyword
  "Convert string to keyword, stripping leading ':' if present."
  [x]
  (if (string? x)
    (keyword (cond-> x (str/starts-with? x ":") (subs 1)))
    x))

(def mcp-json2clj
  "Malli transformer for MCP tool inputs (JSON -> Clojure): string keys to keywords, and keyword and enum values
   to keywords, stripping the leading ':' that LLMs often include."
  (mt/transformer
   (mt/key-transformer {:decode keyword})
   {:name :mcp-json2clj
    :decoders
    {:keyword {:enter string->keyword}
     :enum {:enter string->keyword}}}))
