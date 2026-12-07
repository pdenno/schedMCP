(ns sched-tbd.tools.iviewr.domain.resources.warm-up
  "Malli-based Discovery Schema for initial exploration of resource landscape and challenges.
   This is a warm-up DS: conversational and open-ended, capturing what matters
   to the interviewee in their own words about resources and their challenges."
  (:require
   [clojure.string :as str]
   [mount.core :as mount :refer [defstate]]
   [sched-tbd.tools.orch.ds-util :as dsu :refer [annotated-schema]]
   [sched-tbd.system-db :as sdb]
   [sched-tbd.util :as util :refer [log!]]))

;;; ============================== Malli Schemas ==============================
(def warm-up-DS-schema
  "Malli schema for resources warm-up Discovery Schema."
  [:map {:closed true}
   [:resource-types (annotated-schema [:vector :string])]
   [:one-more-thing (annotated-schema :string)]])

;;; ============================== DS Definition ==============================
(dsu/write-ds-lookup! :resources/warm-up)

(def warm-up
  {:id :resources/warm-up
   :budget-decrement 0.20
   :keywords ["equipment" "production resources" "workforce" "skills"]
   :interview-objective
   (str "This is the DS the Orchestrator should choose to begin the :resources conversation.\n"
        "Use it to enumerate the resource types the company uses to do its work.\n"
        "\n"
        "Formulate the Question (FTQ): Use a version of the following that customize the 3rd sentence below ('For example,...') to examples that would seem relevant to them:\n"
        " 'Let's talk a bit about the resources you use in your work. Let's start by just listing the kinds of resources you use to perform work.'\n"
        "  For example, people with certain skills (e.g. milling center operators), milling centers, heat-treat ovens etc.'\n"
        "  Feel free to either describe in a few sentences or just create a list of the resources types you use."
        "\n"
        "Interpret the response (ITR): As you'll see from the DS, there are just two things to do with their response:\n"
        "  1) for the 'resource-types' property create a list of the resource types they enumerate, for example 'mixers', 'conveyor ovens', cooling trays, etc., and\n"
        "  2) for the 'one-more-thing' property, which is optional, tell us in a sentence or two something you observed or inferred from their answer, for example, whether you think it is sufficiently complete.\n"
        "\n"
        "Completing this DS means gaining a general understanding of what we can discuss downstream, for example, the challenges of using each of the resource types named here.\n")
   :DS {:resource-types
        {:comment
         (str "ITR: List the types of resources they mentioned.\n"
              "Just capture the names they use - don't impose structure yet.\n"
              "Examples: 'fermentation tanks', 'welders', 'packaging line', 'lab techs'\n")
         :val ["Fermentation Tanks" "Brite Tanks" "Packaging Line"]}

        :one-more-thing
        {:comment
         (str "FTQ: There is no additional question to formulate. This property is for ITR to make additional inferences about your first question."
              "ITR: Make an observation about their response. Provide a sentence or two about anything about what they said that k might be helpful to our subsequent interviewing -- or just leave this property blank.")
         :val "Their list of resource types appears comprehensive, except that I suspect tht they have more human skills classification than what they mentioned."}}})

;;; Validate at load time
(dsu/validate-DS-instructions warm-up warm-up-DS-schema)

;;; ============================== DS Util Methods ==============================
(defn completeness-test
  "Resource warm-up is complete when we have resource-types and one-more-thing.
   :challenges are collected by the separate resources/challenges DS."
  [ascr]
  (let [stripped (dsu/strip-annotations ascr)]
    (and (seq (:resource-types stripped))
         (not (str/blank? (:one-more-thing stripped))))))

(defmethod dsu/ds-combine :resources/warm-up
  [_tag scr ascr]
  (merge ascr scr))

(defmethod dsu/ds-complete? :resources/warm-up
  [_tag ascr]
  (let [stripped-ascr (dsu/strip-annotations ascr)]
    (completeness-test stripped-ascr)))

;;; ============================== Initialization ==============================
(defn init-warm-up
  []
  (dsu/validate-DS-instructions warm-up warm-up-DS-schema)
  (let [ds-with-schema (assoc warm-up :malli-schema-str (str warm-up-DS-schema))]
    (when-not (sdb/same-DS-instructions? ds-with-schema)
      (log! :info "Updating resources/warm-up DS in system DB.")
      (sdb/put-DS-instructions! ds-with-schema))))

(defstate ds-mount
  :start (init-warm-up))
