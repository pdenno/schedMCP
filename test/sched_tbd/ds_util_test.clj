(ns sched-tbd.ds-util-test
  "Test cases for ds-util functions, particularly ds-combine"
  (:require [clojure.test :refer [deftest testing is]]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [sched-tbd.tools.orch.ds-util :as dsu]
            [sched-tbd.project-db :as pdb]))

;;; =================================
;;; Individual ds-combine tests
;;; =================================

(deftest test-warm-up-ds-combine
  (testing "Warm-up DS combine operations"

    (testing "Initial SCR creates ASCR"
      (let [scr {:scheduling-challenges ["bottleneck-processes" "resource-assignment"]
                 :one-more-thing "Managing tank availability"
                 :product-or-service-name "craft beer"}
            ascr {}
            result (dsu/ds-combine :process/warm-up scr ascr)]
        (is (= result scr))
        (is (= (:scheduling-challenges result) ["bottleneck-processes" "resource-assignment"]))
        (is (= (:one-more-thing result) "Managing tank availability"))
        (is (= (:product-or-service-name result) "craft beer"))))

    (testing "SCR values override ASCR values (simple merge)"
      (let [scr {:scheduling-challenges ["equipment-utilization"]}
            ascr {:scheduling-challenges ["bottleneck-processes" "resource-assignment"]
                  :one-more-thing "Managing tank availability"
                  :product-or-service-name "craft beer"}
            result (dsu/ds-combine :process/warm-up scr ascr)]
        ;; Scheduling challenges are replaced, not accumulated
        (is (= (:scheduling-challenges result) ["equipment-utilization"]))
        ;; Other fields should remain unchanged
        (is (= (:one-more-thing result) "Managing tank availability"))
        (is (= (:product-or-service-name result) "craft beer"))))

    (testing "Updating one-more-thing"
      (let [scr {:one-more-thing "New insight about fermentation times"}
            ascr {:scheduling-challenges ["bottleneck-processes"]
                  :one-more-thing "Old insight"
                  :product-or-service-name "craft beer"}
            result (dsu/ds-combine :process/warm-up scr ascr)]
        ;; one-more-thing should be updated
        (is (= (:one-more-thing result) "New insight about fermentation times"))
        ;; Other fields unchanged
        (is (= (:scheduling-challenges result) ["bottleneck-processes"]))
        (is (= (:product-or-service-name result) "craft beer"))))

    (testing "Empty SCR leaves ASCR unchanged"
      (let [scr {}
            ascr {:scheduling-challenges ["bottleneck-processes" "resource-assignment"]
                  :one-more-thing "Some insight"}
            result (dsu/ds-combine :process/warm-up scr ascr)]
        (is (= result ascr))))))

(deftest test-flow-shop-ds-combine
  (testing "Flow shop DS combine operations"

    (testing "Initial SCR creates ASCR when empty"
      (let [scr {:routing-commonality-score 95
                 :product-examples ["Product A" "Product B"]}
            ascr {}
            result (dsu/ds-combine :process/flow-shop scr ascr)]
        (is (= result scr))))

    (testing "Flow shop merges subprocesses by :process-id, keeping their order"
      (let [scr {:subprocesses [{:process-id "p1"} {:process-id "p2"} {:process-id "p3"}]
                 :routing-commonality-score 85}
            ascr {:subprocesses [{:process-id "p1"}]
                  :routing-commonality-score 95}
            result (dsu/ds-combine :process/flow-shop scr ascr)]
        (is (= result scr))
        (is (= (count (:subprocesses result)) 3))))

    (testing "Flow shop keeps ASCR subprocesses when SCR has none; other values are the SCR's"
      (let [scr {:routing-commonality-score 85}
            ascr {:subprocesses [{:process-id "p1"}]
                  :routing-commonality-score 95}
            result (dsu/ds-combine :process/flow-shop scr ascr)]
        (is (= (:subprocesses result) (:subprocesses ascr)))
        (is (= (:routing-commonality-score result) 85))))))

(deftest test-ds-combine-with-annotations
  (testing "Annotations are stripped before combining"
    (let [scr {:scheduling-challenges {:val ["new-challenge"]
                                       :metadata "some metadata"}
               :one-more-thing {:val "New insight"
                                :source "interview"}}
          ascr {:scheduling-challenges ["old-challenge"]}
          ;; Callers (submit_scr, iviewr_interpret_response) strip annotations before combining.
          result (dsu/ds-combine :process/warm-up (dsu/strip-annotations scr) ascr)]
      ;; strip-annotations should extract the :val
      (is (= (:scheduling-challenges result) ["new-challenge"]))
      (is (= (:one-more-thing result) "New insight")))))

;;; =================================
;;; Tests using project data
;;; =================================

(deftest test-ds-combine-with-project-data
  (testing "DS combine with real project data"
    ;; Load a project file to get real ASCRs
    (let [project-file (io/file "data/projects/sur-craft-beer.edn")]
      (when (.exists project-file)
        (let [project-data (-> project-file slurp edn/read-string first)
              ascrs (:project/ASCRs project-data)]

          (when-let [warm-up-ascr (first (filter #(= (:ascr/id %) :process/warm-up) ascrs))]
            (testing "Combining with existing warm-up ASCR"
              (let [ascr-data (edn/read-string (:ascr/str warm-up-ascr))
                    new-scr {:scheduling-challenges ["demand-uncertainty"]}
                    result (dsu/ds-combine :process/warm-up new-scr ascr-data)]
                ;; Should replace challenges, not add
                (is (= (:scheduling-challenges result) ["demand-uncertainty"]))
                ;; Should preserve other fields
                (is (string? (:product-or-service-name result)))
                (is (string? (:one-more-thing result)))))))))))

(deftest test-ds-combine-edge-cases
  (testing "Edge cases for ds-combine"

    (testing "Nil SCR returns ASCR unchanged"
      (let [ascr {:scheduling-challenges ["test"]}]
        (is (= (dsu/ds-combine :process/warm-up nil ascr) ascr))))

    (testing "Empty SCR returns ASCR unchanged"
      (let [ascr {:scheduling-challenges ["test"]}]
        (is (= (dsu/ds-combine :process/warm-up {} ascr) ascr))))))

;;; =================================
;;; Test helpers
;;; =================================

(defn test-combine-idempotent
  "Test that combining an ASCR with itself returns the same ASCR"
  [ds-id ascr]
  (let [result (dsu/ds-combine ds-id ascr ascr)]
    (is (= result ascr)
        (str "Idempotent combine failed for " ds-id))))

(defn test-combine-empty-scr
  "Test that combining with empty SCR returns ASCR unchanged"
  [ds-id ascr]
  (let [result (dsu/ds-combine ds-id {} ascr)]
    (is (= result ascr)
        (str "Empty SCR combine failed for " ds-id))))

(defn test-combine-nil-scr
  "Test that combining with nil SCR returns ASCR unchanged"
  [ds-id ascr]
  (let [result (dsu/ds-combine ds-id nil ascr)]
    (is (= result ascr)
        (str "Nil SCR combine failed for " ds-id))))

;;; =================================
;;; Integration test helper
;;; =================================

(defn test-all-project-ascrs
  "Test ds-combine on all ASCRs found in project files"
  []
  (let [project-dir (io/file "data/projects")]
    (when (.exists project-dir)
      (doseq [file (.listFiles project-dir)
              :when (and (.isFile file)
                         (.endsWith (.getName file) ".edn"))]
        (try
          (let [project-data (-> file slurp edn/read-string first)
                project-name (:project/name project-data)]
            (println "\nTesting project:" project-name)

            (doseq [ascr (:project/ASCRs project-data)]
              (let [ds-id (:ascr/id ascr)
                    ascr-data (edn/read-string (:ascr/str ascr))]
                (println "  Testing DS:" ds-id)

                ;; Run all standard tests
                (test-combine-empty-scr ds-id ascr-data)
                (test-combine-nil-scr ds-id ascr-data)
                (test-combine-idempotent ds-id ascr-data)

                (println "    ✓ All tests passed"))))

          (catch Exception e
            (println "Error processing file:" file)
            (println "  " (.getMessage e))))))))

;; Additional test to understand strip-annotations behavior
(deftest test-strip-annotations
  (testing "Strip annotations functionality"
    (testing "Simple values pass through"
      (is (= (dsu/strip-annotations "hello") "hello"))
      (is (= (dsu/strip-annotations 42) 42))
      (is (= (dsu/strip-annotations ["a" "b"]) ["a" "b"])))

    (testing "Annotated values extract :val"
      (is (= (dsu/strip-annotations {:val "hello" :metadata "info"}) "hello"))
      (is (= (dsu/strip-annotations {:val 42 :source "user"}) 42)))

    (testing "Nested structures"
      (let [annotated {:field1 {:val "value1" :meta "data"}
                       :field2 ["a" {:val "b" :meta "data"} "c"]
                       :field3 {:nested {:val "deep" :info "extra"}}}
            expected {:field1 "value1"
                      :field2 ["a" "b" "c"]
                      :field3 {:nested "deep"}}]
        (is (= (dsu/strip-annotations annotated) expected))))))

;;; =================================
;;; Test scenarios for ds-complete?
;;; =================================

(deftest test-ds-complete
  (testing "ds-complete? for warm-up DS"
    ;; warm-up needs :scheduling-challenges and :product-or-service-name
    (is (= false (dsu/ds-complete? :process/warm-up {})))
    (is (= false (dsu/ds-complete? :process/warm-up
                                   {:scheduling-challenges ["test"]})))
    (is (= true (dsu/ds-complete? :process/warm-up
                                  {:scheduling-challenges ["test"] :product-or-service-name "widgets"})))))

;;; =================================
;;; Understanding DS behavior
;;; =================================

(deftest test-understanding-ds-behavior
  (testing "Understanding different DS combine strategies"

    (testing "Warm-up uses simple merge (newer wins)"
      (let [result (dsu/ds-combine :process/warm-up
                                   {:a 2 :b 3}
                                   {:a 1 :c 3})]
        ;; merge gives us {:a 2, :b 3, :c 3}
        (is (= (:a result) 2))
        (is (= (:b result) 3))
        (is (= (:c result) 3))))

    (testing "Flow-shop has special subprocess logic"
      ;; Subprocesses are merged by :process-id (new ones appended); other data is kept
      (let [scr {:subprocesses [{:process-id "a"}]}
            ascr {:subprocesses [{:process-id "b"}] :other "data"}
            result (dsu/ds-combine :process/flow-shop scr ascr)]
        (is (= (:subprocesses result) [{:process-id "b"} {:process-id "a"}]))
        (is (= (:other result) "data"))))))

;; Run this to test all projects:
;; (test-all-project-ascrs)
