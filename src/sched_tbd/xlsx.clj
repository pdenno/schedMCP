(ns sched-tbd.xlsx
  "Adapted from sched6.xlsx. Writing and reading the workbooks experts share and deployments read, with docjure (Apache POI).
   A workbook here is {:sheet name :columns [header ...] :rows [[cell ...] ...]}; cells are strings,
   numbers, booleans or nil. Dates travel as YYYY-MM-DD strings, which the deployment's reader accepts."
  (:require
   [clojure.string :as str]
   [dk.ative.docjure.spreadsheet :as ss]))

(defn write-workbook!
  "Write one sheet with a bold header row to path. Returns path."
  [path {:keys [sheet columns rows]}]
  (let [wb (ss/create-workbook sheet (into [(vec columns)] (map vec rows)))
        header (-> (ss/select-sheet sheet wb) ss/row-seq first)]
    (ss/set-row-style! header (ss/create-cell-style! wb {:font {:bold true}}))
    (ss/save-workbook! path wb)
    path))

(defn read-workbook
  "The sheets of the workbook at path, each as {:sheet :columns :rows}; the first row is the header."
  [path]
  (let [wb (ss/load-workbook path)]
    (vec (for [sh (ss/sheet-seq wb)
               :let [rows (mapv (fn [row] (mapv ss/read-cell (ss/cell-seq row))) (ss/row-seq sh))]
               :when (seq rows)]
           {:sheet (ss/sheet-name sh) :columns (mapv str (first rows)) :rows (vec (rest rows))}))))

(defn markdown-table
  "A Markdown table of the sheet, as the expert would paste it in an answer."
  [{:keys [columns rows]}]
  (let [cell (fn [v] (-> (cond (nil? v) "" (number? v) (if (== v (Math/floor (double v))) (str (long v)) (str v)) :else (str v))
                         (str/replace "|" "/")))]
    (str "| " (str/join " | " columns) " |\n"
         "|" (str/join "|" (repeat (count columns) "---")) "|\n"
         (str/join "\n" (map #(str "| " (str/join " | " (map cell %)) " |") rows)))))
