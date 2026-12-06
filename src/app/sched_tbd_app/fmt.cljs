(ns sched-tbd-app.fmt
  "Dates and text, shown the way a person reads them.
   EDN carries #inst across the wire as a js/Date, so nothing has to be parsed here.")

(defn date-time
  "'20 Sep 2026, 14:10' — enough to place a statement in the conversation."
  [d]
  (when d
    (.toLocaleString d js/undefined
                     #js {:day "numeric" :month "short" :year "numeric"
                          :hour "2-digit" :minute "2-digit"})))

(defn day
  "'20 Sep 2026' — for grouping a day's statements under one heading."
  [d]
  (when d
    (.toLocaleDateString d js/undefined
                         #js {:day "numeric" :month "short" :year "numeric"})))

(defn ago
  "'3 days ago', 'just now'. Vaguer than a timestamp and easier to judge a project by."
  [d]
  (when d
    (let [mins (/ (- (js/Date.now) (.getTime d)) 60000)]
      (cond
        (< mins 2)           "just now"
        (< mins 60)          (str (js/Math.round mins) " minutes ago")
        (< mins (* 24 60))   (let [h (js/Math.round (/ mins 60))]
                               (str h (if (= 1 h) " hour ago" " hours ago")))
        (< mins (* 24 60 60)) (let [dy (js/Math.round (/ mins (* 24 60)))]
                                (str dy (if (= 1 dy) " day ago" " days ago")))
        :else                (day d)))))

(defn elide
  [s n]
  (let [s (str s)]
    (if (> (count s) n) (str (subs s 0 n) "…") s)))
