(ns sched-tbd.tools.discuss.discussion-agent
  "Multi-turn discussion agent for evaluating DPO solutions with the expert.
   Modeled on interview-loop2: stateful LangChain4j agent with say_to_expert and conclude_discussion tools.
   Runs a fixed budget of 5 Q&A rounds with the enriched surrogate expert.

   The agent recommends SAST changes (in conclude_discussion) and never writes them: an earlier version
   had its own edit_SAST tool and no view of the existing SASTs, and re-created a project's five
   canonical sentences as duplicates when the expert agreed they were the right targets.
   Adapted from sched6.tools.discuss.discussion-agent. Messages go into the project's active conversation."
  (:require
   [clojure.string :as str]
   [sched-tbd.agent.core :as agent-core]
   [sched-tbd.json :as json]
   [sched-tbd.project-db :as pdb]
   [sched-tbd.tools.discuss.surrogate-agent :as sur-agent]
   [sched-tbd.sutil :as sutil :refer [elide]]
   [sched-tbd.util :refer [log!]]))

(def ^:const discussion-budget 5)

(def say-to-expert-schema
  {:type :object
   :description "Send a question or comment to the expert about the solution being discussed. Returns the expert's response."
   :properties {:text {:type :string :description "The question or comment to send to the expert."}}
   :required [:text]})

(def conclude-discussion-schema
  {:type :object
   :description "Signal that the discussion is complete. Provide a summary of the expert's assessment and any SAST changes you recommend."
   :properties {:summary {:type :string :description "Summary of the expert's assessment of the solution."}
                :expert_verdict {:type :string :description "One of: approved, needs-work, rejected"}
                :sast_suggestions pdb/sast-suggestion-json-schema}
   :required [:summary :expert_verdict]})

(defn build-enrichment-text
  "Build the enrichment text to inject into the surrogate's system prompt from reviewer output."
  [{:keys [to_my_colleague to_the_developers]}]
  (str "In the next interaction with the interviewers you will be asked your thoughts on the design of a MiniZinc solution just created.\n"
       "Your trusted tech-y colleague has been listening in to your meetings with the interviewers/developers but can't make today's meeting with you all.\n"
       "He has the following advice to you about the solution just created:\n\n"
       to_my_colleague
       "\n\nHe has also asked you to convey the following (more technical) comments to the developers:\n\n"
       to_the_developers
       "\n\nIf the developers or your colleague suggest changes to the scheduling action sentence types "
       "(the kinds of instructions the scheduling system would issue), consider whether those changes "
       "match your understanding of what the system should do. The developers can update these if you agree."))

(defn discussion-tools
  "Build tool registration maps for the discussion agent.
   context-fn: (fn [pid text]) => formatted conversation context string. Injected to break cyclic dependency."
  [pid enrichment-text exchange-count context-fn]
  (let [concluded? (atom false)
        conclusion (atom nil)]
    {:tools
     [{:name "say_to_expert"
       :description "Send a question or comment to the expert about the solution. Returns the expert's response."
       :schema say-to-expert-schema
       :tool-fn (fn [_ args callback]
                  (let [text (or (:text args) (get args "text") "")
                        count-val (swap! exchange-count inc)]
                    (if (> count-val discussion-budget)
                      (callback "Budget exhausted. You must call conclude_discussion now." false)
                      (try
                        ;; context-fn is no longer threaded to the surrogate (the agent
                        ;; retrieves its own context via relevant_q_and_a). Leaving it
                        ;; unused here keeps run-discussion's call signature stable.
                        (let [result (sur-agent/expert-answer pid text enrichment-text)
                              _ (when (:error result) (throw (ex-info (:error result) {})))
                              response (str (:response result))
                              ;; Parse response-type if surrogate returns structured response
                              {:keys [response-text response-type]}
                              (try
                                (let [parsed (json/read-str response :key-fn keyword)]
                                  (if (:response parsed)
                                    {:response-text (:response parsed)
                                     :response-type (keyword (or (:response-type parsed) :answer))}
                                    {:response-text response :response-type :answer}))
                                (catch Exception _ {:response-text response :response-type :answer}))
                              cid (pdb/get-active-cid pid)
                              qid (pdb/add-msg! {:pid pid :cid cid :from :system :content text})
                              _rid (pdb/add-msg! {:pid pid :cid cid :from (:from result) :answers-question qid
                                                  :content (str response-text) :response-type response-type})]
                          (log! :info (str "Discussion Q" count-val ": " (elide text 100)
                                           " -> " (elide response-text 100)))
                          (callback (str response-text
                                         (when (>= count-val discussion-budget)
                                           "\n\n[Budget reached. Call conclude_discussion now.]"))
                                    false))
                        (catch Exception e
                          (callback (str "Error: " (.getMessage e)) true))))))}

      {:name "conclude_discussion"
       :description "Signal that the discussion is complete. Provide a summary."
       :schema conclude-discussion-schema
       :tool-fn (fn [_ args callback]
                  (let [summary (or (:summary args) (get args "summary") "")
                        verdict (or (:expert_verdict args) (get args "expert_verdict") "needs-work")]
                    (reset! concluded? true)
                    (reset! conclusion {:summary summary :expert_verdict verdict
                                        :sast_suggestions (vec (or (:sast_suggestions args) (get args "sast_suggestions")))})
                    (log! :info (str "Discussion concluded: " verdict
                                     (when-let [n (seq (:sast_suggestions @conclusion))] (str ", " (count n) " SAST suggestion(s)"))))
                    (callback "Discussion concluded. Thank you." false)))}]
     :concluded? concluded?
     :conclusion conclusion}))

(defn- format-sasts
  "The project's current SASTs, for the agent: it recommends against this list, so it must see it."
  [sasts]
  (if (seq sasts)
    (str/join "\n" (for [s (sort-by :SAST/id sasts)]
                     (str "  - SAST " (:SAST/id s) " [" (name (or (:SAST/type s) :untyped)) "/" (name (or (:SAST/processing-stage s) :unstaged))
                          "/" (name (:SAST/status s)) "]: " (:SAST/sentence s))))
    "  (none yet)"))

(defn build-discussion-prompt
  "Build the initial prompt for the discussion agent."
  [question dpo-id reviewer-output sasts]
  (str "You are facilitating a discussion between the development team and the production expert about DPO " dpo-id ".\n"
       "Your tech-savvy colleague has analyzed this solution and provided the following insights:\n\n"
       "--- Colleague's Analysis ---\n"
       "For the expert: " (:to_my_colleague reviewer-output) "\n\n"
       "For the developers: " (:to_the_developers reviewer-output) "\n"
       "--- End Analysis ---\n\n"
       "The scheduling action sentence types (SASTs) the project already has -- the sentences the scheduling system is meant to issue:\n"
       (format-sasts sasts) "\n\n"
       "The orchestrator's question is: " question "\n\n"
       "You have " discussion-budget " exchanges with the expert. Use say_to_expert to:\n"
       "1. Present the solution and ask for the expert's initial reaction\n"
       "2. Probe on specific concerns raised by your colleague\n"
       "3. Ask about fit-to-purpose for their actual operations\n"
       "4. Clarify any concerns the expert raises\n"
       "5. Ask for their final verdict\n"
       "6. If your colleague's analysis mentions SAST/CONOPS mismatches, discuss them with the expert in plain language.\n"
       "   You do NOT change SASTs yourself. If the expert agrees a change is needed, put it in conclude_discussion's\n"
       "   sast_suggestions: 'modify' an existing SAST (by SAST_id) to retag or retract it, 'add' only a sentence no\n"
       "   SAST in the list above already says. Confirming that existing sentences are the right targets is NOT a\n"
       "   suggestion -- the list above already has them. The orchestrator decides and enacts.\n\n"
       "If the expert responds with a clarifying question (asks YOU something), answer it from your knowledge of the solution before proceeding.\n"
       "When done, call conclude_discussion with a summary and verdict (approved/needs-work/rejected).\n"
       "Frame all questions naturally — no system jargon (ASCRs, DS, etc.)."))

(defn run-discussion
  "Run a multi-turn discussion with the expert about a DPO solution.
   context-fn: (fn [pid text]) => formatted context string. Injected from discuss-core.
   Returns {:summary str :expert_verdict str :sast_suggestions [..] :exchanges int}; the suggestions are
   recommendations for the orchestrator (stored on the DPO by discuss-core), not changes made here."
  [pid question dpo-id reviewer-output context-fn]
  (log! :info (str "Starting discussion agent for DPO " dpo-id))
  (let [enrichment-text (build-enrichment-text reviewer-output)
        exchange-count (atom 0)
        {:keys [tools concluded? conclusion]} (discussion-tools pid enrichment-text exchange-count context-fn)
        agent (agent-core/create-agent
               {:id :discussion-agent
                :system-message (str "You are a discussion facilitator helping evaluate a production scheduling solution.\n"
                                     "You talk to the expert using say_to_expert and conclude with conclude_discussion.\n"
                                     "SASTs describe the sentence types the scheduling system should produce. You may RECOMMEND\n"
                                     "SAST changes in conclude_discussion's sast_suggestions, only ones the expert explicitly agreed to;\n"
                                     "you cannot make them, and must not propose a sentence the project already has.\n"
                                     "Be direct and focused. The expert is a manufacturing professional.\n"
                                     "Never use system jargon (ASCRs, DS, DPO, etc.) when talking to the expert.")
                :tools tools
                :memory-size 100
                :model-class :reason})
        prompt (build-discussion-prompt question dpo-id reviewer-output (pdb/get-SASTs pid))
        result (agent-core/chat-with-agent agent prompt)]
    (if (:error result)
      (do (log! :error (str "Discussion agent error: " (:result result)))
          {:summary (str "Discussion agent error: " (:result result))
           :expert_verdict "needs-work"
           :exchanges @exchange-count})
      (if @concluded?
        (assoc @conclusion :exchanges @exchange-count)
        {:summary (str "Discussion completed without explicit conclusion after " @exchange-count " exchanges. "
                       "Agent response: " (elide (:result result) 300))
         :expert_verdict "needs-work"
         :exchanges @exchange-count}))))
