(ns sched-tbd-app.components.markdown
  "Just enough markdown for what agents write.

   A subset renderer rather than a markdown library: the whole of markdown is not needed, and
   every library in reach renders by handing HTML to dangerouslySetInnerHTML, which is not a
   thing to do with model output. Here the text is parsed into blocks and spans and rendered as
   React elements, so nothing anyone writes can become markup.

   Handles: # headings, **bold**, *italic*, `code`, ``` blocks, - and 1. lists, > quotes.
   Tables are not handled here -- they are lifted out server-side into :message/table."
  (:require
   ["@mui/material/Box$default" :as Box]
   ["@mui/material/Typography$default" :as Typography]
   [clojure.string :as str]
   [helix.core :refer [defnc $ <>]]))

(def ^:private inline-pattern
  ;; **bold** | *italic* | `code`, in that order so ** wins over *.
  #"(\*\*[^*]+\*\*|\*[^*\n]+\*|`[^`\n]+`)")

(defn spans
  "Split a line into {:kind :text|:bold|:italic|:code :text s} pieces."
  [line]
  (->> (str/split line inline-pattern)
       (remove str/blank?)
       (mapv (fn [piece]
               (cond
                 (and (str/starts-with? piece "**") (str/ends-with? piece "**"))
                 {:kind :bold :text (subs piece 2 (- (count piece) 2))}
                 (and (str/starts-with? piece "`") (str/ends-with? piece "`"))
                 {:kind :code :text (subs piece 1 (dec (count piece)))}
                 (and (str/starts-with? piece "*") (str/ends-with? piece "*"))
                 {:kind :italic :text (subs piece 1 (dec (count piece)))}
                 :else {:kind :text :text piece})))))

(defnc Inline
  [{:keys [line]}]
  (<>
   (map-indexed
    (fn [i {:keys [kind text]}]
      (case kind
        :bold   ($ "strong" {:key i} text)
        :italic ($ "em" {:key i} text)
        :code   ($ Box {:key i :component "code"
                        :sx #js {:fontFamily "monospace" :fontSize "0.88em"
                                 :backgroundColor "rgba(0,0,0,0.06)" :px 0.5 :borderRadius 0.5}}
                   text)
        ($ "span" {:key i} text)))
    (spans line))))

(defn blocks
  "Group lines into blocks: {:kind :heading|:code|:list|:quote|:para ...}."
  [text]
  (loop [lines (str/split-lines (or text "")) out []]
    (if (empty? lines)
      out
      (let [line (first lines)]
        (cond
          (str/starts-with? line "```")
          (let [[body rest'] (split-with #(not (str/starts-with? % "```")) (rest lines))]
            (recur (drop 1 rest') (conj out {:kind :code :text (str/join "\n" body)})))

          (re-matches #"\s*#{1,6}\s+.*" line)
          (let [level (count (take-while #(= \# %) (str/triml line)))]
            (recur (rest lines)
                   (conj out {:kind :heading :level level
                              :text (str/replace (str/triml line) #"^#{1,6}\s+" "")})))

          (re-matches #"\s*([-*+]|\d+\.)\s+.*" line)
          (let [[items rest'] (split-with #(re-matches #"\s*([-*+]|\d+\.)\s+.*" %) lines)]
            (recur rest'
                   (conj out {:kind :list
                              :items (mapv #(str/replace (str/triml %) #"^([-*+]|\d+\.)\s+" "") items)})))

          (str/starts-with? (str/triml line) ">")
          (recur (rest lines)
                 (conj out {:kind :quote :text (str/replace (str/triml line) #"^>\s?" "")}))

          (str/blank? line)
          (recur (rest lines) out)

          :else
          (let [[para rest'] (split-with #(and (not (str/blank? %))
                                               (not (str/starts-with? % "```"))
                                               (not (re-matches #"\s*#{1,6}\s+.*" %))
                                               (not (re-matches #"\s*([-*+]|\d+\.)\s+.*" %)))
                                         lines)]
            (recur rest' (conj out {:kind :para :text (str/join "\n" para)}))))))))

(defn- md-table-line? [l] (str/starts-with? (str/trim l) "|"))

(defn- md-divider-line?
  [l]
  (let [t (str/trim l)]
    (and (md-table-line? t)
         (re-matches #"[|:\-\s]+" t)
         (str/includes? t "-"))))

(defn strip-lifted-tables
  "Remove table source from prose that is about to be rendered.

   A table is stored twice on purpose: as source in :message/content, and parsed into
   :message/table so its structure can be queried. Both are wanted; only one should be shown,
   and the parsed one renders as an actual table.

   Line-based rather than one regex: ClojureScript regexes are JavaScript regexes, and JS has no
   inline (?s) or (?m) flags -- a pattern using them silently matches nothing."
  [text]
  (loop [lines (str/split-lines (or text "")) out []]
    (if (empty? lines)
      (str/trim (str/join "\n" out))
      (let [l (first lines)]
        (cond
          ;; org block: skip to the end marker
          (str/starts-with? (str/trim l) "#+begin_src")
          (recur (rest (drop-while #(not (str/starts-with? (str/trim %) "#+end_src")) lines)) out)

          ;; markdown table: a row, its divider, and the rows beneath
          (and (md-table-line? l)
               (md-divider-line? (str (second lines))))
          (recur (drop-while md-table-line? lines) out)

          :else (recur (rest lines) (conj out l)))))))

(defnc Markdown
  [{:keys [text strip-tables?]}]
  (<>
   (map-indexed
    (fn [i {:keys [kind level text items]}]
      (case kind
        :heading ($ Typography {:key i
                                :variant (case level 1 "h6" 2 "subtitle1" "subtitle2")
                                :sx #js {:fontWeight 700 :mt (if (zero? i) 0 1.5) :mb 0.5}}
                    ($ Inline {:line text}))
        :code    ($ Box {:key i :component "pre"
                         :sx #js {:fontFamily "monospace" :fontSize "0.82rem" :my 1 :p 1
                                  :overflowX "auto" :backgroundColor "rgba(0,0,0,0.05)"
                                  :borderRadius 1}}
                    text)
        :list    ($ Box {:key i :component "ul" :sx #js {:my 0.5 :pl 3}}
                    (map-indexed (fn [j item]
                                   ($ Box {:key j :component "li" :sx #js {:mb 0.25}}
                                      ($ Inline {:line item})))
                                 items))
        :quote   ($ Box {:key i :sx #js {:borderLeft "3px solid rgba(0,0,0,0.2)" :pl 1.5 :my 1
                                         :color "text.secondary"}}
                    ($ Inline {:line text}))
        ($ Typography {:key i :variant "body1" :sx #js {:whiteSpace "pre-wrap" :mb 0.5}}
           ($ Inline {:line text}))))
    ;; Only strip the source when a parsed table will be rendered in its place. The server lifts a
    ;; markdown table only if its divider has three or more dashes per column, while this stripper
    ;; accepts any run of pipes and dashes -- so stripping unconditionally made a table with a
    ;; two-dash divider disappear from the message altogether. Now a failure to lift degrades to
    ;; visible raw markdown, which is at least legible.
    (blocks (if strip-tables? (strip-lifted-tables text) text)))))
