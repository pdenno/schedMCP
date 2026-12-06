# Sched MCP Project Summary
## Project Overview

SchedTBD is a Model Context Protocol (MCP) server for creating manufacturing scheduling systems using MiniZinc and combinatorial optimization solvers.
It is research software about human/AI teaming on long-running and complex endeavors (where production scheduling is that endeavor).
When completed (it is in development right now) it will mentor users in the use of the MiniZinc DSL, and help users validate their solution

The project allows AI assistants to:
- Interview users about their scheduling challenge. ('users' are often AI agents acting as human surrogates)
- Create and refine a MiniZinc solution (future)
- Integrate with their production system to run the scheduling solution they have created. (future)

The MCP server (`src/sched_tbd/mcp_core.clj`, `mcp_http.clj`, `mcp_util.clj`) is adapted from the sched6 project (`examples/sched6`) and uses the Java MCP SDK 2.0.0.
It supports Streamable HTTP (default) and STDIO transports. During development, a dev-only `dev_eval` tool (`env/tools/develop/eval_tool.clj`) evaluates Clojure in the running system.

## Key File Paths and Descriptions

- `src/` - source
- `test/` - test
- `examples/schedulingTBD`: The base directory of the project schedulingTBD, which inspired this MCP-based version.
- `examples/sched6`: A sibling project from which the MCP server code was adapted.
- `resources/agents/base-iviewr-instructions.md` - Base LLM prompt used by `iviewr_formulate_question` and `iviewr_interpret_response`.

## MCP Components
### SchedTBD MCP Tools

There are three major roles involved with an interview: the orchestrator, the interviewer, and the interviewees (typically AI surrogates of human experts).
Note that the prefix of tool used in these roles are, respectively `orch_`, `iviewr_` and `sur_`
The Orchestrator manages of interview; it dynamically choose the next topic to be discussed by the interviewer and interviewees. Selecting a Discovery Schema is how the topic is indicated to the interviewer.


#### Interview Tools
- `iviewr_formulate_question` - Use a discovery schema to formulate a question to pose to a human or AI scheduling expert.
- `iviewr_interpret_response` - Interpret the response from the expert into a Schema-Conforming Response (SCR).
- `iviewr_ask_expert` - Put a question to the human expert in the expert panel and wait for the answer (the human counterpart of `sur_answer`).

#### Orchestration Tools
- `orch_get_next_ds` - Choose a Discovery Schema (discussion topic) for delegation of interviewing to the interviewer.
- `orch_start_ds_pursuit` - Begin working on a specific Discovery Schema.
- `orch_complete_ds` - Mark a Discovery Schema as complete; this is indicated by the completeness of the Aggregated Schema-Conforming Response (ASCR).
- `orch_get_progress` - Get overall interview progress.

#### Surrogate Expert Tools (for testing)
- `sur_start_expert` - Initialize a domain expert simulation, generic for a domain or from a challenge brief
- `sur_list_briefs` - List the challenge briefs (`data/briefs/*.md`, or `$SCHEDTBD_BRIEF_DIR`) from which surrogate experts can be created
- `sur_answer`- Get expert responses to questions

#### General Use Query Tools
- `sys_get_current_ds` - Check current Discovery Schema and aggregated knowledge (ASCR)

### The Expert Panel

A browser UI served by the MCP server at `http://localhost:8090/panel/`, adapted from sched6's. ClojureScript (helix + MUI) in `src/app/`, built by shadow-cljs into `resources/public/js`.
Server side: `ws.clj` (websocket `/ws`), `panel.clj` (files and HTTP API), `concierge.clj` (The Concierge, a read-only LLM assistant),
`orchestrator.clj` (Your Design Partner: forwards panel requests to the orchestrator in OpenClaw), `secrets.clj` (API keys entered in the panel, held in memory only).
Panel messages to The Concierge or Your Design Partner are stored as asides (`pdb/aside?`), which the interviewer skips.

### Development Tools

- `dev_eval` - DEV-ONLY: read and evaluate Clojure in the running schedTBD JVM. Registered by `user/start` and `sched-tbd.stdio-main`, never in production.

### Resource Directories

- `/resources/prompts/`: System prompts for AI assistants
- `/resources/prompts/system/`: Core system prompts
- `/resources/agent/`: Agent-specific resources

### Documentation (that are also MCP resources)
- `./PROJECT_SUMMARY.md`: This document
- `./README.md`: Overview
- `/docs/development-plan.md`: The development plan for migrating from an older code called schedulingTBD to schedTBD.

## Dependencies and Versions

### Core Dependencies

- `org.clojure/clojure` (1.12.1): The Clojure language
- `io.modelcontextprotocol.sdk/mcp` (2.0.0): Model Context Protocol SDK
- `org.eclipse.jetty/jetty-server` (12.0.16): Hosts the Streamable HTTP transport
- `nrepl/nrepl` (1.3.0): Network REPL server for Clojure (development)

1. **Component Registration**: Each tool namespace has a mount `defstate` that registers its tools with the server:
   - `(mutil/add-tools @mcore/mcp-server-atm [:tool-type-1 ...])`, where each tool-type keyword dispatches the multimethods below.
   - The component namespaces are listed in `mutil/mcp-components`; `(mutil/load-components!)` loads and starts them.
   - `(mutil/run-tool "orch_get_progress" {:project_id ...})` runs a tool from the REPL.

2. **Multimethod Dispatch**: The tool system uses multimethods for extensibility:
   - `tool-name`: Determines the name of a tool
   - `tool-description`: Provides human-readable description
   - `tool-schema`: Defines the input/output schema
   - `validate-inputs`: Validates tool inputs
   - `execute-tool`: Performs the actual operation
   - `format-results`: Formats the results for the AI

3. **Core/Tool Separation**: Each tool follows a pattern:
   - `core.clj`: Pure functionality without MCP dependencies
   - `tool.clj`: MCP integration layer using the tool system

4. **Persistent State Management**: Through projects DB.

## Development Workflow Recommendations

1. **Setup and Configuration**:
   - Configure Claude Desktop with the Sched MCP server
   - Set up file system and Git integration if needed

## Recent Organizational Changes

**Use of Mount for starting everything**: Previously, we started the MCP loop separately.
Now Mount starts all components, including the MCP loop, through `(mount/start)` (called by `(user/start)` in development).
