(ns sched-tbd.web.fetcher
  "Adapted from sched6.web.fetcher. Crawl a website, extract clean text, store as durable enterprise knowledge
   in the project DB. Generates embeddings and LLM summaries for each page."
  (:require
   [clojure.string :as str]
   [hickory.core :as hick]
   [sched-tbd.embeddings :as emb]
   [sched-tbd.llm :as llm]
   [sched-tbd.project-db :as pdb]
   [sched-tbd.util :as util :refer [log!]])
  (:import
   [java.net URI URL]
   [java.time Instant]
   [java.util Date]))

;;; ======================== URL utilities ========================

(defn- normalize-url
  "Normalize a URL: remove fragment, strip trailing slash for dedup, drop query params.
   Root paths '/' and '' both normalize to empty (so https://foo.com/ = https://foo.com)."
  [url-str]
  (try
    (let [uri (URI. url-str)
          path (or (.getPath uri) "")
          path (if (str/ends-with? path "/")
                 (subs path 0 (dec (count path)))
                 path)]
      (str (URI. (.getScheme uri) (.getAuthority uri) path nil nil)))
    (catch Exception _ url-str)))

(defn- same-site?
  "True if candidate-url is on the same site (scheme+host) as base-url."
  [base-url candidate-url]
  (try
    (let [base (URI. base-url)
          cand (URI. candidate-url)]
      (and (= (.getHost base) (.getHost cand))
           (= (.getScheme base) (.getScheme cand))))
    (catch Exception _ false)))

(defn- resolve-url
  "Resolve a possibly-relative href against a base URL."
  [base-url href]
  (try
    (str (.resolve (URI. base-url) href))
    (catch Exception _ nil)))

(defn- skip-url?
  "True if this URL should be skipped (images, PDFs, anchors, mailto, query-string variants, etc.)."
  [url]
  (or (str/blank? url)
      (str/starts-with? url "mailto:")
      (str/starts-with? url "tel:")
      (str/starts-with? url "javascript:")
      (str/starts-with? url "#")
      (str/includes? url "?")
      (re-find #"(?i)\.(pdf|png|jpg|jpeg|gif|svg|css|js|zip|mp4|mp3|ico|woff|woff2|ttf|eot)(\?|$)" url)))

;;; ======================== HTTP fetching ========================

(defn- fetch-page
  "Fetch a web page, returning {:html body-string :status code} or nil on failure.
   Uses java.net.URL for simplicity (no extra HTTP client dependency)."
  [url]
  (try
    (log! :info (str "Fetching: " url))
    (let [conn (doto (.openConnection (URL. url))
                 (.setRequestProperty "User-Agent" "SchedTBD-Bot/1.0 (scheduling research)")
                 (.setConnectTimeout 10000)
                 (.setReadTimeout 15000)
                 (.setInstanceFollowRedirects true))
          status (.getResponseCode conn)]
      (if (= 200 status)
        {:html (slurp (.getInputStream conn))
         :status 200}
        (do (log! :warn (str "HTTP " status " for " url))
            nil)))
    (catch Exception e
      (log! :warn (str "Failed to fetch " url ": " (.getMessage e)))
      nil)))

;;; ======================== HTML extraction with Hickory ========================

(defn- hickory-tree
  "Parse HTML string into a hickory tree."
  [html]
  (-> html hick/parse hick/as-hickory))

(def ^:private skip-tags
  "Tags whose content we discard entirely."
  #{:script :style :nav :footer :header :noscript :svg :iframe :form :button :input :select :textarea})

(def ^:private block-tags
  "Tags that produce a line break in extracted text."
  #{:p :div :h1 :h2 :h3 :h4 :h5 :h6 :li :tr :br :hr :blockquote :pre :article :section :main :aside :figcaption :dt :dd})

(defn- skip-node?
  "True if this hickory node should be skipped entirely based on tag or class/id."
  [node]
  (when (map? node)
    (let [{:keys [tag attrs]} node
          cls (str (:class attrs) " " (:id attrs))]
      (or (skip-tags tag)
          (re-find #"(?i)cookie|gdpr|popup|modal|sidebar" cls)))))

(defn- extract-text
  "Recursively extract clean text from a hickory node.
   Skips nav/footer/script/style and nodes with cookie/modal classes."
  [node]
  (cond
    (string? node)
    (str/replace node #"\s+" " ")

    (and (map? node) (= :comment (:type node)))
    ""

    (map? node)
    (if (skip-node? node)
      ""
      (let [{:keys [tag content]} node]
        (if (block-tags tag)
          (str "\n" (str/join (map extract-text content)) "\n")
          (str/join (map extract-text content)))))

    (sequential? node)
    (str/join (map extract-text node))

    :else ""))

(defn- extract-title
  "Extract the <title> text from a hickory tree."
  [tree]
  (letfn [(find-title [node]
            (cond
              (and (map? node) (= :title (:tag node)))
              (str/trim (extract-text (:content node)))

              (map? node)
              (some find-title (:content node))

              (sequential? node)
              (some find-title node)))]
    (or (find-title tree) "")))

(defn- extract-links
  "Extract all <a href=...> links from a hickory tree. Returns a set of href strings."
  [tree]
  (let [links (atom #{})]
    (letfn [(walk [node]
              (when (map? node)
                (when (and (= :a (:tag node))
                           (get-in node [:attrs :href]))
                  (swap! links conj (get-in node [:attrs :href])))
                (doseq [child (:content node)]
                  (walk child))))]
      (walk tree)
      @links)))

(def ^:private boilerplate-patterns
  "Regex patterns matching common CMS/analytics boilerplate text."
  [#"(?i)google tag manager[^\n]*"
   #"(?i)yoast seo[^\n]*"
   #"(?i)hubspot wordpress plugin[^\n]*"
   #"(?i)DO NOT COPY THIS SNIPPET[^\n]*"
   #"(?i)End Google Tag Manager[^\n]*"
   #"(?i)GTM Container[^\n]*"
   #"(?i)Page Analytics Tracking[^\n]*"
   #"(?i)n2cssn2js"
   #"(?i)Start of Page Analytics[^\n]*"
   #"(?i)End of Page Analytics[^\n]*"
   #"(?i)This site is optimized with[^\n]*"
   #"(?i)Google Tag Manager \(noscript\)"
   #"Close modal"
   #"Next Previous"
   #"Toggle Mobile Nav"])

(defn- clean-text
  "Clean up extracted text: strip CMS boilerplate, collapse whitespace, remove excessive blank lines."
  [text]
  (-> (reduce (fn [t pat] (str/replace t pat "")) text boilerplate-patterns)
      (str/replace #"[ \t]+" " ")
      (str/replace #"\n[ \t]*\n" "\n\n")
      (str/replace #"\n{3,}" "\n\n")
      str/trim))

(defn parse-page
  "Parse an HTML page, returning {:title str :content str :links #{url-strings}}."
  [html base-url]
  (let [tree (hickory-tree html)
        raw-links (extract-links tree)]
    {:title   (extract-title tree)
     :content (clean-text (extract-text tree))
     :links   (->> raw-links
                   (map #(resolve-url base-url %))
                   (remove nil?)
                   (map normalize-url)
                   (filter #(same-site? base-url %))
                   (remove skip-url?)
                   set)}))

;;; ======================== Crawling ========================

(defn crawl-site
  "Crawl a website starting from base-url up to max-depth link hops.
   Returns a vector of {:url :title :content} maps.
   Stays on the same site (scheme+host)."
  [base-url & {:keys [max-depth max-pages delay-ms]
               :or   {max-depth 3 max-pages 30 delay-ms 500}}]
  (log! :info (str "Crawling " base-url " (depth=" max-depth ", max=" max-pages ")"))
  (let [visited (atom #{})
        results (atom [])]
    (letfn [(crawl! [url depth]
              (when (and (< (count @results) max-pages)
                         (pos? depth)
                         (not (@visited (normalize-url url))))
                (swap! visited conj (normalize-url url))
                (when-let [{:keys [html]} (fetch-page url)]
                  (let [{:keys [title content links]} (parse-page html url)]
                    (when (and (not (str/blank? content))
                               (> (count content) 50))
                      (swap! results conj {:url (normalize-url url)
                                           :title title
                                           :content content})
                      (log! :info (str "  Crawled: " title " (" (count content) " chars)")))
                    (when (> depth 1)
                      (doseq [link (take 20 (sort links))]
                        (Thread/sleep delay-ms)
                        (crawl! link (dec depth))))))))]
      (crawl! base-url max-depth)
      (log! :info (str "Crawl complete: " (count @results) " pages from " base-url))
      @results)))

;;; ======================== Summarization ========================

(defn- summarize-page
  "Generate a short LLM summary of page content for the surrogate's context."
  [title content]
  (let [truncated (subs content 0 (min (count content) 6000))]
    (try
      (llm/query-llm
       [{:role "system" :content "Summarize this web page in 2-3 sentences focusing on what the company makes, how they make it, and any manufacturing/production details. Be specific and factual."}
        {:role "user" :content (str "Page title: " title "\n\nContent:\n" truncated)}]
       :model-class :mini)
      (catch Exception e
        (log! :warn (str "Failed to summarize page '" title "': " (.getMessage e)))
        nil))))

;;; ======================== Storage ========================

(defn store-crawled-pages!
  "Store crawled pages in the project DB as :web-page/* entities.
   Creates the root :web-page/id entity with :web-page/info-type,
   then child page entities linked via :web-page/pages.
   Generates embeddings and summaries for each page.
   Returns the count of pages stored."
  [pid base-url info-type pages]
  (log! :info (str "Storing " (count pages) " pages for " base-url " in project " pid))
  (let [now (Date/from (Instant/now))
        page-entities (mapv (fn [{:keys [url title content]}]
                              (let [summary (summarize-page title content)
                                    embedding (emb/embed-text content)]
                                (cond-> {:web-page/url url
                                         :web-page/title (or title "")
                                         :web-page/content content
                                         :web-page/fetch-ts now}
                                  summary   (assoc :web-page/summary summary)
                                  embedding (assoc :web-page/embedding (emb/embedding-object embedding)))))
                            pages)
        root-entity {:web-page/id base-url
                     :web-page/info-type info-type
                     :web-page/child-pages page-entities}]
    (pdb/put-web-page! pid root-entity)
    (log! :info (str "Stored " (count pages) " pages for " base-url))
    (count pages)))

;;; ======================== Top-level API ========================

(defn fetch-and-store!
  "Crawl a website and store pages in the project DB.
   This is the main entry point called during project creation.

   Parameters:
   - pid: project ID
   - base-url: starting URL to crawl (becomes :web-page/id)
   - info-type: keyword like :company-website

   Returns: count of pages stored."
  [pid base-url info-type & {:keys [max-depth max-pages]
                             :or   {max-depth 3 max-pages 30}}]
  (let [pages (crawl-site base-url :max-depth max-depth :max-pages max-pages)]
    (if (seq pages)
      (store-crawled-pages! pid base-url info-type pages)
      (do (log! :warn (str "No pages crawled from " base-url))
          0))))
