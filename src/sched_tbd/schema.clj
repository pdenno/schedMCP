(ns sched-tbd.schema
  "Database schemas for system and project databases
   Adapted from schedulingTBD with EADS -> DS renaming"
  (:require
   [malli.core :as m]
   [sched-tbd.sutil :as sutil :refer [datahike-schema]]))

(def db-schema-sys+
  "Defines content that manages project DBs and their analysis including:
     - The project's name and db directory
     - system-level agents
     - See also db-schema-agent+ which gets merged into this."
  {;; ------------------------------- Discovery Schema
   :DS/budget-decrement
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/double
        :doc "The cost of each question, decrementing againt a budget for the entire conversation."}
   :DS/id
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/keyword :unique :db.unique/identity
        :doc "A unique ID for each Discovery Schema. The namespace of the keyword is the cid, e.g. :process/flow-shop."}
   :DS/msg-str
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/string
        :doc "The stringified message object, it can be edn/read-string. It is the EDN version of the JSON in resources used by ork."}
   :DS/can-produce-visuals
   #:db{:cardinality :db.cardinality/many, :valueType :db.type/keyword
        :doc "Indicates the purpose and instructions given."}
   ;; ---------------------- project
   :project/dir ; ToDo: Fix this so that the string doesn't have the root (env var part) of the pathname.
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/string, :unique :db.unique/identity
        :doc "a string naming a subdirectory containing a project."}
   :project/id
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/keyword, :unique :db.unique/identity
        :doc "a keyword matching the one in the same named property of a project database"}
   :project/in-memory?
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/boolean
        :doc "a boolean indicating whether the project DB is in-memory, such as when mocking."}
   :project/name
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/string
        :doc "a string, same as the :project/name in the project's DB."}
   :project/status
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/keyword
        :doc "a keyword, current #{:active :archived :deleted}."}
;;; ---------------------- system
   :system/agents
   #:db{:cardinality :db.cardinality/many, :valueType :db.type/ref,
        :doc "an agent (OpenAI Assistant) that outputs a vector of clojure maps in response to queries."}
   :system/default-project-id
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/keyword,
        :doc "a keyword providing a project-id clients get when starting up."}
   :system/DS
   #:db{:cardinality :db.cardinality/many, :valueType :db.type/ref,
        :doc "Discovery Schema Objects"}
   :system/name
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/string, :unique :db.unique/identity
        :doc "the value 'SYSTEM' to represent a single object holding data such as the current project name."}
   :system/projects
   #:db{:cardinality :db.cardinality/many, :valueType :db.type/ref,
        :doc "the projects known by the system."}
   :system/specs
   #:db{:cardinality :db.cardinality/many, :valueType :db.type/ref,
        :doc "spec objects used for checking completion of Discovery Schema, etc."}})

;;; AI Programming Assistants: The schema below has the information we aspire to collect and manage.
;;; We might not be using all of it now, but nothing here should be changed without consulting the programmer.
(def db-schema-proj+
  "Defines schema for a project plus metadata :mm/info.
   To eliminate confusion and need for back pointers, each project has its own db.
   See also db-schema-agent+ which gets merged into this."
  {;; ---------------------- Aggregate Schema-Conforming Response (ASCR)
   :ascr/budget-left
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/double
        :doc "the amount of budget left for questioning."}
   :ascr/completed?
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/boolean
        :doc "true if no more interviewing required on this ASCR."}
   :ascr/ds-id
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/keyword
        :doc "the discovery schema for which this ASCR was created. Absent on ASCRs from before parametric DS; their :ascr/id is the DS-id."}
   :ascr/id
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/keyword :unique :db.unique/identity
        :doc (str "the DS-id uniquely identifying the summary data structure. For a parametric DS, which has one ASCR per question topic,\n"
                  "it is :<ds-namespace>/<ds-name>--<question-topic>, e.g. :resources/basic-inventory--forklifts.")}
   :ascr/question-topic
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/string
        :doc "the question-topic associated with this parametric ASCR."}
   :ascr/str
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/string
        :doc "a string that can be edn/read-string to the data structure."}

   ;; ---------------------- box
   :box/string-val
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/string
        :doc "boxed value"}
   :box/number-val
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/number
        :doc "boxed value"}
   :box/keyword-val
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/keyword
        :doc "boxed value"}
   :box/boolean-val
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/boolean
        :doc "boxed value"}

   ;; ---------------------- claim (something believed owing to what users said in interviews)
   :claim/string
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/string :unique :db.unique/identity
        :doc (str "a stringified fact (in predicate calculus) about the project, similar in concept to planning state fact in the earlier design.\n"
                  "For example, (:process/production-motivation make-to-stock).")}
   :claim/conversation-id
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/keyword
        :doc "The conversation from which this claim is founded. Currently a cid #{:process :data :resources :optimality}."}
   :claim/confidence
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/long
        :doc "a number [0,1] expressing how strongly we believe the proposition ."}

   ;; ---------------------- conversation
   :conversation/active-DS-id
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/keyword
        :doc (str "The id of the DS instructions which is currently being pursued in this conversation.\n"
                  "If the conversation doesn't have one, functions such as ork/get-DS-id can determine it using the project's orchestrator agent."
                  "Though only one DS can truely be active at a time, we index the active-DS-id by [pid, cid] because other conversations "
                  "could still need work. See also :project/active-DS-id")}
   :conversation/status
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/keyword
        :doc (str "A keyword that specifies the status of the conversation. Thus far, the only values are :ds-exhausted :in-progress, and "
                  ":not-started. :in-progress only means that this conversation can be pursued further. For this conversation to be the one "
                  "currently being pursued, it must also be the case that :project/active-conversation is this conversation.")}
   :conversation/id
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/keyword :unique :db.unique/identity
        :doc "a keyword uniquely identifying the kind of conversation; so far just #{:process :data :resources :optimality}."}
   :conversation/messages
   #:db{:cardinality :db.cardinality/many, :valueType :db.type/ref
        :doc "the messages between the interviewer and interviewees of the conversation."}

   ;; ---------------------- message
   :message/answers-question
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/long
        :doc "an optional property that refers to a :message/id of a question for which this response is deemed to be a answer."}
   :message/code
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/string
        :doc "Code produced at this point in the conversation."}
   :message/code-execution
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/string
        :doc "Result of running code produced at this point in the conversation."}
   :message/content
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/string
        :doc "a string with optional html links."}
   :message/from
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/keyword
        :doc "The agent issuing the message, #{:human :surrogate :system}."}
   :message/graph--ffbd
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/string
        :doc "An optional graph that is the response, or part of the response of a user."}
   :message/graph--orm
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/string
        :doc "An optional graph that is the response, or part of the response of a user."}
   :message/id
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/long
        :doc (str "The unique ID of a message. These are natural numbers starting at 0, but owing to 'LLM:' prompts,\n"
                  "which aren't stored, some values can be skipped. Because these are not unique to the DB, they are not :db.unique/identity.")}
   :message/embedding
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/ref, :isComponent true
        :doc (str "Vector embedding of message content, used for semantic similarity search (relevant_q_and_a etc.).\n"
                  "A ref to an embedding entity: :embedding/v holds the vector as an EDN string and :embedding/model names the model.")}
   :message/pursuing-DS
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/keyword
        :doc "The ASCR-id (usually the DS-id; for a parametric DS, :<ds>--<question-topic>) for which this question or answer is based."}
   :message/response-type
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/keyword
        :doc "A keyword indicating whether this message (a response) is an :answer, :clarifying-question, or :unmatched-response."}
   :message/SCR
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/string
        :doc "a string that can be edn/read-string into a Schema-Conforming Response (SCR)."}
   :message/tags
   #:db{:cardinality :db.cardinality/many, :valueType :db.type/keyword
        :doc "Optional keywords used to classify the message."}
   :message/table
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/string
        :doc "An optional table that is the response, or part of the response of a user, or is produced by an interviewer.."}
   :message/time
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/instant
        :doc "The time at which the message was sent."}

   ;; ---------------------- project -- the top-level object in the db/file.
   :project/active-conversation
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/keyword
        :doc (str "The conversation most recently busy, #{:process...}. Note that several conversations can still need work, and there can "
                  "be an :conversation/active-DS-id on several, however, this is the conversation to start if coming back to the project.")}
   :project/active-DS-id
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/keyword
        :doc "The most recently purused discovery schema in the project. See also :conversation/active-DS-id."}
   :project/agents
   #:db{:cardinality :db.cardinality/many, :valueType :db.type/ref,
        :doc "an agent (OpenAI Assistant, etc.) that outputs a vector of clojure maps in response to queries."}
   :project/claims
   #:db{:cardinality :db.cardinality/many, :valueType :db.type/ref
        :doc "the collection of things we believe about the project as logical statements."}
   :project/conversations
   #:db{:cardinality :db.cardinality/many, :valueType :db.type/ref
        :doc "The conversations of this project."}
   :project/deployments
   #:db{:cardinality :db.cardinality/many, :valueType :db.type/ref
        :doc "the project repositories (:deployment objects) generated for the users' computer by edit_deployment."}
   :project/DPOs
   #:db{:cardinality :db.cardinality/many, :valueType :db.type/ref,
        :doc "Development Plan Objects, the solutions created in the project (edit_DPO)."}
   :project/files
   #:db{:cardinality :db.cardinality/many, :valueType :db.type/ref
        :doc "a file (:project-file object) to keep with the project."}
   :project/log-entries
   #:db{:cardinality :db.cardinality/many, :valueType :db.type/ref
        :doc "a collection of log entries for analysis of performance."}
   :project/SASTs
   #:db{:cardinality :db.cardinality/many, :valueType :db.type/ref
        :doc "Scheduling Action Sentence Types (for use in CONOPS) and downstream solution design."}
   :project/steps
   #:db{:cardinality :db.cardinality/many, :valueType :db.type/ref
        :doc "step objects recording certain MCP actions, notably background tasks (:step/status :pending -> :completed or :failed)."}
   :project/summary
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/string
        :doc (str "Two short paragraphs written and updated periodically by the orchestrator (set_project_summary) stating what the project is about and "
                  "what its current development plans are. The first paragraph is about the overarching goal of the project; the second "
                  "describes (1) what has been settled, (2) what the current DPO is targetting, and (3) what the next milestone looks like.")}
   :project/web-pages
   #:db{:cardinality :db.cardinality/many, :valueType :db.type/ref
        :doc "web-page source entities providing durable enterprise knowledge crawled from partner websites etc."}
   :project/desc ; ToDo: If we keep this at all, it would be an annotation on an ordinary :message/content.
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/string
        :doc "the original paragraph written by the user describing what she/he wants done."}
   :project/execution-status ; ToDo: If we keep this at all, it would be an annotation on an ordinary :message/content.
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/keyword
        :doc ":running means resume-conversation can work (not that it necessarily is)
              :paused means resume-conversation will not work."}
   :project/id
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/keyword :unique :db.unique/identity
        :doc "a lowercase kebab-case keyword naming a project; unique to the project."}
   :project/name
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/string
        :doc "4 words or so describing the project; e.g. 'craft brewing production scheduling'"}
   :project/ork-aid
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/string
        :doc "The orchestrator agent id (OpenAI notion)."}
   :project/ork-tid
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/string
        :doc (str "The thread-id of orchestrator agent.\n"
                  "When this does not match the current ork-agent, "
                  "the agent needs a more expansive CONVERSATION-HISTORY message for the conversation.")}
   :project/ASCRs
   #:db{:cardinality :db.cardinality/many, :valueType :db.type/ref
        :doc "Aggregated Schema-Conforming Responses indexed by their DS-id, :ascr/id."}
   :project/surrogate
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/ref
        :doc "the project's surrogate object, if any."}
   :project/surrogate? ; ToDo: Not used?
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/boolean
        :doc "true if domain expertise is provided by an artificial agent."}
   :project/tables
   #:db{:cardinality :db.cardinality/many, :valueType :db.type/ref
        :doc "true if domain expertise is provided by an artificial agent."}

   ;; ---------------------- The following support the tools ported from sched6 (edit_DPO, edit_SAST, edit_deployment, etc.)
   ;; ---------------------- deployment (a project repository generated for the users' computer)
   :deployment/id
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/long :unique :db.unique/identity
        :doc "a sequential natural number starting with 1 that identifies the deployment in the scope of the project."}
   :deployment/app-name
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/string
        :doc "the kebab-case name of the repository and the launcher, e.g. 'electrical-assemblies-scheduler'."}
   :deployment/title
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/string
        :doc "what the desktop icon says, e.g. 'Electrical Assemblies Scheduler'."}
   :deployment/repo-path
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/string
        :doc "absolute path of the git repository on the machine schedTBD wrote it to."}
   :deployment/source-DPO
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/long
        :doc "the :DPO/id whose solution (model, pre- and post-processing) the repository was generated from."}
   :deployment/os
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/keyword
        :doc "the operating system the repository was built for: :linux (launcher is a .desktop file), :windows, :macos."}
   :deployment/solver
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/string
        :doc "the MiniZinc solver the pipeline runs, e.g. 'cp-sat'."}
   :deployment/minizinc-version
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/string
        :doc "the MiniZinc version the repository was generated and tested with."}
   :deployment/python-version
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/string
        :doc "the Python version the repository was generated and tested with."}
   :deployment/config
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/string
        :doc "EDN-readable map of the operating parameters written to the repository's config.toml (planning start, shift, horizon ...)."}
   :deployment/commit
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/string
        :doc "the hash of the repository's most recent commit made by schedTBD."}
   :deployment/status
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/keyword
        :doc ":generated (files written and committed), :installed (install script ran), :verified (the regression tests passed)."}
   :deployment/created
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/instant
        :doc "when the repository was generated."}
   :deployment/remarks
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/string
        :doc "anything worth knowing about this deployment that the other attributes do not say."}

   ;; ---------------------- DPO (Development Plan Object). Unlike sched6, DPOs here do not cite DPAOs.
   :DPO/id
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/long :unique :db.unique/identity
        :doc "a sequential natural number starting with 1 that uniquely identifies the development plan."}
   :DPO/description
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/string
        :doc "what this DPO achieves relative to earlier DPOs."}
   :DPO/founding-info
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/ref
        :doc "a founding-info object describing what recent information principally enabled this DPO (e.g. completion of a DS)."}
   :DPO/maturity-class
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/keyword
        :doc "one of :pedagogical, :development, :production; how the development relates to the users' end goal."}
   :DPO/reviewer-output
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/string
        :doc "EDN string of {:to_my_colleague str :to_the_developers str} from the tech-savvy reviewer agent (discuss_with_expert)."}
   :DPO/sast-suggestion
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/string
        :doc (str "SAST changes proposed while reviewing or discussing this DPO, as an EDN-readable string: a vector of maps with plain keys "
                  ":action (:add/:modify), :type, :processing-stage, :sentence, :sast-id, :rationale and :source (:reviewer or :discussion). "
                  "Agents only recommend; the orchestrator enacts with edit_SAST.")}
   :DPO/solution
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/ref
        :doc "a solution object, describing and containing code."}
   :DPO/time-base
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/ref
        :doc "a time-base object: how the solution counts time (see :time-base/unit)."}

   ;; ---------------------- embedding (of a message, project file, or web page)
   :embedding/model
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/keyword
        :doc "The model that produced :embedding/v, provider-qualified, e.g. :nomic/nomic-embed-text:v1.5. A vector is only comparable with others from the same model."}
   :embedding/v
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/string
        :doc "The vector, as an EDN string."}

   ;; ---------------------- founding-info (of a DPO)
   :founding-info/ascr-refs
   #:db{:cardinality :db.cardinality/many, :valueType :db.type/keyword
        :doc "ASCR that motivated the owning DPO."}
   :founding-info/observed
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/string
        :doc "text describing what motivated the owning DPO."}

   ;; ---------------------- log-entry
   :log-entry/text
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/string
        :doc "Text of a 'log entry' (something we want to log, but in the project directly, not the system log)."}
   :log-entry/timestamp
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/instant
        :doc "The time at which the entry was created."}
   :log-entry/type
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/keyword
        :doc "Kind of log entry, e.g. :milestone."}

   ;; ---------------------- project-file (a file to keep with the project)
   :project-file/embedding
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/ref, :isComponent true
        :doc "Embedding of file content for semantic search; a ref to an embedding entity."}
   :project-file/id
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/string :unique :db.unique/identity
        :doc "the filename--currentTimeMillis"}
   :project-file/name
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/string
        :doc "the filename, with extension indicting the media type."}
   :project-file/purpose
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/keyword
        :doc "the purpose of the file, #{:project-brief :industry-report :input-workbook}."}
   :project-file/text
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/string
        :doc "content of the file, if text (or a text rendering of a workbook)."}
   :project-file/timestamp
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/instant
        :doc "when the file was added."}

   ;; ---------------------- SAST (Scheduling Action Sentence Types)
   :SAST/id
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/long
        :doc "a pos-int that uniquely identifies the SAST in the scope of the project"}
   :SAST/sentence
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/string
        :doc "the string providing the form of sentences expressing actions the scheduling system would issue to schedule work."}
   :SAST/status
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/keyword
        :doc "one of :active, :retracted, :superseded (see :SAST/superseded-by), :pedagogical."}
   :SAST/superseded-by
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/long
        :doc "specifieds the :SAST/id which replaces this SAST."}
   :SAST/remarks
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/string
        :doc "Any comment the creator or editor of the SAST wishes to make to help make sense of what is being done."}
   :SAST/processing-stage
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/keyword
        :doc (str "one of :pre-processing, :processing, or :post-processing -- the stage at which this scheduling action is realized:\n"
                  "  :pre-processing  - done to data before MiniZinc (e.g. splitting a work order into lots);\n"
                  "  :processing      - made available by / directly inferable from the MiniZinc solution itself;\n"
                  "  :post-processing - inferred from the MiniZinc solution (e.g. generating reports).")}
   :SAST/type
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/keyword
        :doc (str "one of :primary or :recourse.\n"
                  "  :primary  - a core scheduling action realized as MiniZinc decision variables (:processing);\n"
                  "  :recourse - a lever the scheduler recommends when objectives can't be met (contact customer, split lot, overtime).")}

   ;; ---------------------- solution (MiniZinc and associated processing)
   :solution/id
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/long :unique :db.unique/identity
        :doc "a unique int that distinguishes the solution in the context of the project; starts at 1."}
   :solution/code
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/string
        :doc "the code (MiniZinc, python etc.)"}
   :solution/code-execution
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/string
        :doc "what running the code produced."}
   :solution/post-processing-code
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/string
        :doc (str "Python code for the :post-processing stage of a composite solution: it reads JSON on stdin "
                  "({instance, status, message, solution}) and writes the user-facing report on stdout.")}
   :solution/post-processing-execution
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/string
        :doc "the rendered output produced by running :solution/post-processing-code against the :processing result."}
   :solution/post-processing-language
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/keyword
        :doc "the language of :solution/post-processing-code, :python."}
   :solution/pre-processing-code
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/string
        :doc "Python for the :pre-processing stage: the deployment's adapter module (CONTRACT, build, seed, needs_decision, timeline, hour_to_datetime)."}
   :solution/data
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/string
        :doc "the instance the code runs on, in case it isn't embedded: a JSON instance (preferred) or .dzn."}
   :solution/referring-dpo
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/long
        :doc "the :DPO/id for which this is a solution."}
   :solution/technology-type
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/keyword
        :doc ":minizinc, :python , etc."}
   :solution/version
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/string
        :doc "An optional version string"}

   ;; ---------------------- step: a record of certain MCP actions, notably background tasks
   :step/action-data
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/string
        :doc "a optional edn/readable string of data (beyond action-type) about the MCP call."}
   :step/action-type
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/keyword
        :doc "a keyword describing what was performed."}
   :step/id
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/long :unique :db.unique/identity
        :doc "an int that uniquely identifies the step in the context of the project; starts at 1."}
   :step/status
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/keyword
        :doc "one of :pending, :completed or :failed"}
   :step/timestamp
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/instant
        :doc "when the step was recorded."}

   ;; ---------------------- surrogate (the start_surrogate_expert agent)
   :surrogate/agent-instructions
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/string
        :doc "Optional per-project surrogate notes appended to surrogate_expert.md when the surrogate agent is invoked."}

   ;; ---------------------- time base of a solution
   :time-base/unit
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/keyword
        :doc "what one unit of the model's time is: :working-hours, :calendar-hours, :working-days, :shifts or :slots."}
   :time-base/shift-start-hour
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/long
        :doc "the hour (0-23) the first shift starts."}
   :time-base/shift-hours
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/double
        :doc "working hours per working day the model counts."}
   :time-base/working-days
   #:db{:cardinality :db.cardinality/many, :valueType :db.type/string
        :doc "days of the week with work, as Mon ... Sun."}
   :time-base/calendar-aware?
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/boolean
        :doc "true when the model itself carries the calendar; false when it counts working time and the post-processor maps it to dates."}
   :time-base/overtime
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/string
        :doc "what the model assumes about overtime: 'never' or how overtime is bounded and priced."}

   ;; ---------------------- web-page: durable web-sourced enterprise knowledge (start_surrogate_expert website_url)
   :web-page/child-pages
   #:db{:cardinality :db.cardinality/many, :valueType :db.type/ref
        :doc "child page entities crawled from this web source."}
   :web-page/content
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/string
        :doc "extracted clean text content of the crawled page."}
   :web-page/embedding
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/ref, :isComponent true
        :doc "Embedding of page content for semantic search; a ref to an embedding entity."}
   :web-page/fetch-ts
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/instant
        :doc "when this page was fetched."}
   :web-page/id
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/string :unique :db.unique/identity
        :doc "a top-level URL provided to the project, e.g. 'https://cementech.com'. Identifies the web source."}
   :web-page/info-type
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/keyword
        :doc "the kind of information source, e.g. :company-website, :industry-report."}
   :web-page/title
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/string
        :doc "the HTML <title> of the crawled page."}
   :web-page/summary
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/string
        :doc "LLM-generated summary of the page content."}
   :web-page/url
   #:db{:cardinality :db.cardinality/one, :valueType :db.type/string :unique :db.unique/identity
        :doc "the full URL of a crawled page."}})

(def db-schema-sys
  "Complete system database schema as Datahike schema list"
  (datahike-schema db-schema-sys+))

(def db-schema-proj
  "Complete project database schema as Datahike schema list"
  (datahike-schema db-schema-proj+))

(defn project-schema-key?
  "Check if a keyword is part of the project schema"
  [k]
  (contains? db-schema-proj+ k))

(defn system-schema-key?
  "Check if a keyword is part of the system schema"
  [k]
  (contains? db-schema-sys+ k))

;;; ------------------------------- Malli schemas for objects of the tools ported from sched6 --------------------
;;; Adapted from sched6.schema, without DPAOs, stress cases and needed-info.
(def Embedding
  "The stored form of an embedding: the vector with the model that produced it."
  (m/schema
   [:map {:closed true}
    [:embedding/model :keyword]
    [:embedding/v :string]]))

(def sast-sentence-template-re
  "A SAST sentence is a template: it names at least one $VARIABLE (e.g. $JOB, $TIME_WINDOW)."
  #"\$[A-Z][A-Z0-9_]*")

(def SASTsentence
  (m/schema
   [:and :string
    [:fn {:error/message "a SAST sentence is an imperative template naming at least one $VARIABLE, e.g. 'Release job $JOB on $DATE'"}
     (fn [s] (boolean (re-find sast-sentence-template-re s)))]]))

(def sast-base-entries
  "The map entries every SAST has, whatever its status. :SAST/type and :SAST/processing-stage are required."
  [[:SAST/id {:description "a pos-int that uniquely identifies the SAST in the scope of the project"} :int]
   [:SAST/sentence {:description "the form of sentences expressing actions the scheduling system would issue to schedule work."} SASTsentence]
   [:SAST/status {:description "one of :active, :retracted, :superseded, :pedagogical"} [:enum :active :retracted :superseded :pedagogical]]
   [:SAST/type {:description "one of :primary or :recourse."} [:enum :primary :recourse]]
   [:SAST/processing-stage {:description "the stage at which the action is realized."} [:enum :pre-processing :processing :post-processing]]
   [:SAST/remarks {:optional true :description "Any comment the creator or editor of the SAST wishes to make."} :string]
   [:SAST/superseded-by {:optional true :description "specifies the :SAST/id which replaces this SAST."} :int]])

(defn- sast-map
  "A closed SAST map schema with the base entries, some of them overridden (e.g. made required)."
  [& overrides]
  (let [override (into {} (map (fn [[k & more]] [k (into [k] more)]) overrides))]
    (into [:map {:closed true :description "A Concept of Operations Scheduling Action Sentence Type (CONOPS/SAST)."}]
          (map (fn [[k :as entry]] (get override k entry)) sast-base-entries))))

(def SAST
  "Dispatches on :SAST/status: a superseded SAST names its successor; a retracted one says why."
  (m/schema
   [:multi {:dispatch :SAST/status}
    [:superseded (sast-map [:SAST/superseded-by {:description "the :SAST/id which replaces this SAST; required when superseded."} :int])]
    [:retracted  (sast-map [:SAST/sentence {:description "the sentence as it was."} :string]
                           [:SAST/remarks {:description "why the SAST was retracted; required when retracted."} :string])]
    [::m/default (sast-map)]]))

(def Solution
  (m/schema
   [:map {:closed true :description "Describes a solution to user-expressed reqs or is pedagogical"}
    [:solution/id :int]
    [:solution/technology-type [:enum :minizinc :python]]
    [:solution/code {:optional true :description "a string of MiniZinc, Python, etc"} :string]
    [:solution/code-execution {:optional true :description "what you got once from running it."} :string]
    [:solution/post-processing-code {:optional true :description "Python post-processing stage."} :string]
    [:solution/post-processing-execution {:optional true :description "output of running the post-processing code."} :string]
    [:solution/post-processing-language {:optional true} [:enum :python]]
    [:solution/pre-processing-code {:optional true :description "Python pre-processing stage: the deployment adapter."} :string]
    [:solution/data {:optional true :description "the instance: a JSON instance (preferred) or .dzn"} :string]
    [:solution/referring-dpo {:optional true :description "The :DPO/id for which this solution was created"} :int]
    [:solution/version {:optional true :description "e.g. '1.0.0'"} :string]]))

(def FoundingInfo
  (m/schema
   [:map {:closed true :description "Describes information that motivated creating this DPO."}
    [:founding-info/ascr-refs {:optional true :description "a vector of :ascr/id (keywords) naming recently pursued DS that enabled this DPO"} [:vector :keyword]]
    [:founding-info/observed {:optional true :description "a few sentences, at most, about what motivated the owning DPO."} :string]]))

(def TimeBase
  (m/schema
   [:map {:closed true :description "How a solution counts time, so its adapter, post-processor, charts and config.toml agree."}
    [:time-base/unit [:enum :working-hours :calendar-hours :working-days :shifts :slots]]
    [:time-base/shift-start-hour {:optional true} :int]
    [:time-base/shift-hours {:optional true} :double]
    [:time-base/working-days {:optional true} [:vector :string]]
    [:time-base/calendar-aware? {:optional true} :boolean]
    [:time-base/overtime {:optional true} :string]]))

(def DPO
  (m/schema
   [:map {:closed true :description "Development Plan Object (DPO): the objects that move the project towards a solution."}
    [:DPO/id {:description "An integer starting at 1, uniquely identifying the DPO in the scope of the project."} :int]
    [:DPO/description {:description "What the solution of this DPO achieves relative to earlier DPO."} :string]
    [:DPO/founding-info {:description "What new information motivated this DPO."} FoundingInfo]
    [:DPO/reviewer-output {:optional true} :string]
    [:DPO/sast-suggestion {:optional true} :string]
    [:DPO/maturity-class {:optional true} [:enum :development :production :pedagogical]]
    [:DPO/solution {:optional true} Solution]
    [:DPO/time-base {:optional true} TimeBase]]))

(def Step
  (m/schema
   [:map {:closed true :description "a record of certain MCP actions, notably background tasks."}
    [:step/id :int]
    [:step/action-type [:enum :ds-interview :discuss-solution :des-run-simulation :edit-DPO :mzn-background
                        :edit-SAST :surrogate-setup :edit-deployment]]
    [:step/timestamp inst?]
    [:step/action-data {:optional true :description "edn/read-able data about the action."} :string]
    [:step/status {:optional true} [:enum :completed :pending :failed]]]))

(def ProjectFile
  (m/schema
   [:map {:closed true :description "a file that is kept in the project's files/ directory."}
    [:project-file/purpose [:enum :project-brief :industry-report :input-workbook]]
    [:project-file/embedding {:optional true} Embedding]
    [:project-file/id :string]
    [:project-file/name :string]
    [:project-file/text {:optional true} :string]
    [:project-file/timestamp {:optional true} inst?]]))

(def Deployment
  (m/schema
   [:map {:closed true :description "a project repository generated for the users' computer."}
    [:deployment/id :int]
    [:deployment/app-name :string]
    [:deployment/title :string]
    [:deployment/repo-path :string]
    [:deployment/source-DPO :int]
    [:deployment/os [:enum :linux :windows :macos]]
    [:deployment/solver :string]
    [:deployment/created inst?]
    [:deployment/status [:enum :generated :installed :verified]]
    [:deployment/minizinc-version {:optional true} :string]
    [:deployment/python-version {:optional true} :string]
    [:deployment/config {:optional true} :string]
    [:deployment/commit {:optional true} :string]
    [:deployment/remarks {:optional true} :string]]))

;;; ---------------------- Discovery Schema instructions (sched6 form, without constraints and post-actions) ------
(def DSquestionTopics
  (m/schema
   [:map {:closed true :description "This is an attribute of a DS used to channel topics from one DS to parameteric DS"}
    [:DS-topics/source-ds {:description "The DS (:DS/id) that induced the user to name some topics"} :keyword]
    [:DS-topics/source-property {:description "The DS property of the DS that contains the question-topic strings"} :keyword]
    [:DS-topics/target-ds {:description "The parametric DS (:DS/id) that will uses the source-property values as question topics"} :keyword]
    [:DS-topics/ranking-property {:optional true :description "the DS property which the user used to rank (somehow) the question topics"} :keyword]]))

(def DSinstructions
  (m/schema
   [:map {:closed true :description "The whole objects specified in the 'domain' directory files (those adapted from sched6)."}
    [:id :qualified-keyword]
    [:DS :map]
    [:budget-decrement [number? {:min 0.01 :max 1.0}]]
    [:interview-objective :string]
    [:keywords {:optional true :description "A vector of keywords to use to look for relevant messages in constructing conversation history"} [:vector :string]]
    [:question-topics {:optional true} DSquestionTopics]
    [:parametric? {:optional true} :boolean]]))
