# schedTBD - Manufacturing Scheduling Interview System

schedTBD is an MCP (Model Context Protocol) server that conducts structured interviews of users to understand the manufacturing scheduling challenges they face and help build MiniZinc scheduling solutions based on those interviews.
It is both a research prototype to study human/AI teaming and (we hope) something that is directly useful to small and medium-sized manufacturers to help them build production scheduling systems for their operations.

## Overview

This project reimplements the core interview functionality from schedulingTBD as an MCP server, allowing AI assistants like Claude to conduct scheduling interviews through a structured tool interface.
Its MCP server implementation (`mcp_core.clj`, `mcp_http.clj`, `mcp_util.clj`) is adapted from the sched6 project, a snapshot of which can be found at `examples/sched6`.
schedulingTBD can be found in `examples/schedulingTBD`.

## Architecture

Discussion here is limited to discussion of the elements involved in interviewing.
When the system is complete, the additional capabilities of generating MiniZinc and mentoring of users will be discussed.

`Interviewing` is the term we use to describe the process by which the orchestrator, interviewer, and interviewees (humans or AI surrogates) collaborate to elicit a description of the interviewees' scheduling problem.
The products of interviewing are stored in the project database (see below).

### Databases
- `src/sched-tbd/schema.clj` - Datahike (graph DB) schema for the system and project DBs
- `src/sched-tbd/project-db.clj` - functions to create and manage project databases. A project database is created for each of what interviewees view as a human/AI teaming project to build a scheduling system.
- `src/sched-tbd/system-db.clj` - functions to maintain knowledge of projects (active, soft deleted, or archived), and other shared data objects such as discovery schema.

The system uses an orchestrator-driven approach that dynamically selects appropriate Discovery Schemas based on the current state of knowledge. The MCP tools that implement this are described in the next section.

### MCP Tools, Prompts, and Resources (Components)

See `PROJECT_SUMMARY.md` for descriptions of MCP components

## Prerequisites

1. **Clojure** (1.11+)
2. **Environment Variables**:
   ```bash
   export SCHEDTBD_DB=/path/to/dbs    # Optional: where the system and project DBs are stored (default ./dbs)
   export OPENAI_API_KEY=sk-...        # If using OpenAI for future features
   export NIST_RCHAT=sk-...            # If using NIST RChat
   # Or configure the model by role, for any OpenAI-compatible endpoint (overrides the vendor settings above):
   export SCHEDTBD_REASON_BASE_URL=https://api.openai.com/v1 SCHEDTBD_REASON_MODEL=gpt-4o SCHEDTBD_REASON_KEY=sk-...
   ```

## Installation

1. Clone the repository:
   ```bash
   git clone <repository-url>
   cd schedTBD
   ```

2. Optionally set `SCHEDTBD_DB` (see Prerequisites); otherwise the DBs go in `./dbs`.
   The `system` and `projects` subdirectories, and a new system DB, are created automatically on startup.

## Running the Server

The server supports two MCP transports, chosen by `:mcp-transport` in `config.edn` (or the JVM property `sched-tbd.transport`):
- `:streamable` (the default) - Streamable HTTP at `http://localhost:8090/mcp` (port and host set by `:mcp-port` and `:mcp-host` in `config.edn`).
- `:stdio` - for clients such as Claude Desktop that launch the server as a subprocess.

### Standalone Mode (Streamable HTTP)
```bash
clojure -M -m sched-tbd.main
```

### Development Mode (with REPL, Streamable HTTP)
```clojure
;; Start a REPL (nREPL on port 7888; or C-c M-j in emacs)
clojure -M:dev

;; In the REPL
(user/start)  ; Starts mount components and the MCP server, then registers tools and resources (including dev_eval).
```
Then connect an MCP client, for example Claude Code: `claude mcp add --transport http schedtbd http://localhost:8090/mcp`

### STDIO Mode
`bin/mcp-wrapper.sh` runs `clojure -M:stdio -m sched-tbd.stdio-main`. That starts the server with the STDIO transport, registers the dev-only `dev_eval` tool,
and starts nREPL on port 7888 so that you can cider-connect to the running system.

### The Expert Panel
With the Streamable HTTP transport, the server also serves a browser UI at `http://localhost:8090/panel/`, where a human expert
chooses or creates a project, answers interview questions (put to them by the `iviewr_ask_expert` tool), asks The Concierge about the
system and the project, and asks Your Design Partner (the orchestrator, when it runs in OpenClaw) to do things.
The panel is ClojureScript in `src/app/`. Build it once, and rebuild after changing it:
```bash
npm install                          # once (or copy node_modules from a sched6 checkout)
npx shadow-cljs release frontend     # or `npx shadow-cljs watch frontend` while developing it
```
Your Design Partner needs `OPENCLAW_URL` and `OPENCLAW_GATEWAY_TOKEN` in the server's environment; without them the panel says it isn't available.

### Docker (with OpenClaw)
`docker/` runs the server in a container alongside an OpenClaw agent gateway, which runs Your Design Partner.
See `docker/README.md`:
```bash
npx shadow-cljs release frontend
cd docker && cp .env.example .env && $EDITOR .env && docker compose up -d --build
```

## Configuring Claude Desktop

Add to your Claude Desktop configuration file:
- macOS: `~/Library/Application Support/Claude/claude_desktop_config.json`
- Windows: `%APPDATA%\Claude\claude_desktop_config.json`
- Linux: `~/.config/claude/claude_desktop_config.json`

```json
{
  "mcpServers": {
    "schedtbd": {
      "command": "<PATH TO schedTBD>/bin/mcp-wrapper.sh"
    }
  }
}
```

## Usage Example

Once configured, you can interact with the scheduling interview system in Claude Desktop:

### Starting an Interview with a Surrogate Expert

**You**: "Let's start an interview with an AI surrogate expert for scheduling production of craft beer"

**Claude** will use the orchestration tools to:
1. Check available Discovery Schemas
2. Select the most appropriate starting point based on current knowledge
3. Begin asking contextual questions
4. Complete

#### Surrogates from challenge briefs
A challenge brief is a manufacturer's own description of its company and scheduling challenges, a markdown file in `data/briefs`
(or in `$SCHEDTBD_BRIEF_DIR`). `sur_list_briefs` lists them, and `sur_start_expert` with `brief` (e.g. `"electrical-assemblies"`) starts a surrogate
whose answers are grounded in that brief, including any sample data it contains. The project ID is `sur-<brief name>`.

**You**: "Start an interview with the surrogate expert from the electrical-assemblies brief"

### Interview Flow

The system is predominantly focused on developing the Discovery Schema methodology of interviewing using AI surrogate experts.
(There are provisions for interviewing actual humans, of course, but these currently aren't used as much.)
Interviewing is performed by Claude running MCP.
To make the interviewing process easily comprehensible, the MCP tool names used in interview have prefixes indicating the 'persona' to which they associate.
For example, `iviewr_formulate_question` is a tool used by the interviewer persona, whereas `sur_answer` is the response to the formulated question provided by the domain surrogate (e.g. the craft beer expert).
There are three persona: orchestrator (prefix `orch_`), interviewer (prefix `iviewr_`) and surrogate (prefix `sur_`).
Tools that are generally useful, not just to those personas, are prefixed with `sys_`.

Alternatively, `delegate_DS_interview` hands a whole DS interview to an interviewer agent running in the background.
It and the other tools adapted from sched6 (`edit_DPO`, `edit_SAST`, `mzn_run_model`, `discuss_with_expert`, `des_run_simulation`,
`start_surrogate_expert`, `dispatch_agent`, etc.) are described in [docs/sched6-port.md](docs/sched6-port.md).

#### Orchestrator
The orchestrator dynamically manages the interview by:
- **Selecting Discovery Schemas** - Choosing the next area to explore based on what's already known,
- **Building Knowledge** - Aggregating responses, known as Schema-Conforming Responses (SCRs) into a comprehensive understanding called an Aggregated Schema-Conforming Response (ASCR),
- **Determining Completion** - Knowing when enough information has been gathered.

#### Interviewer
The interview participates by:
- **Generating Questions** - Using LLMs to create natural, contextual questions
- **Interpreting Responses** - Extracting structured data, each a Schema-Conforming Response (SCRs), from conversational answers from the surrogate or human.

#### Interviewees
The surrogate or humans participate by:
- **Answering Questions** - questions posed by the interviewer. Questions and responses can sometimes be posed using tables, rather than just unformated text.
The surrogate experts should aim to provide a coherent description of the company's operations and production challenges it faces, just as you would expect from humans.

### Discovery Schema Types

The system includes various Discovery Schemas for different aspects:
- **Process Schemas** - Understanding workflow types (flow-shop, job-shop, timetabling)
- **Data Schemas** - Capturing domain relationships (Object-Role Modeling)
- **Resource Schemas** - Mapping available resources and constraints; some are parametric, with an ASCR per question topic (e.g. each resource type)
- **Operations Schemas** - Understanding day-to-day operations
- **Optimality Schemas** - Defining the properties (such as KPI) sought in good schedules, implemented through the solution's MiniZinc objective function.

## Project Structure

```
schedMCP/
├── src/sched_tbd/
│   ├── main.clj          # Standalone entry point
│   ├── mcp_core.clj      # MCP server lifecycle (mount) and transport selection
│   ├── mcp_http.clj      # Streamable HTTP transport on embedded Jetty
│   ├── mcp_util.clj      # Adapters to the Java MCP SDK; registry of tools, resources, prompts
│   ├── resources.clj     # MCP resources (project documents)
│   ├── tool_system.clj   # Multimethods defining the tool interface
│   ├── schema.clj        # Schema for the project and system DBs
│   ├── project_db.clj    # Functions to manage the project DBs.
│   ├── system_db.clj     # Functions to manage the system DB.
│   ├── sutil.clj         # Shared utilities
│   ├── llm.clj           # LLM access
│   ├── interview.clj     # Interview management
│   ├── surrogate.clj     # Domain expert simulation
│   └── tools/
│       ├── iviewr/            # Interviewer tools (core.clj) and Discovery Schema support
│       ├── iviewr/domain/     # Discovery Schemas for process and data
│       ├── iviewr_tools.clj   # Older interview tools (not currently registered)
│       ├── orch/              # Orchestration tools
│       ├── surrogate.clj      # Surrogate expert tools
│       └── delegate_ds/, edit_dpo/, edit_sast/, minizinc/, db/, ...  # Tools adapted from sched6 (docs/sched6-port.md)
├── env/dev/              # Development: user.clj, develop.repl (namespace aliases)
├── env/tools/            # dev_eval MCP tool and sched-tbd.stdio-main
├── test/                 # Unit tests, each named by the `src` it supports.
├── deps.edn              # Dependencies (libraries used)
└── README.md             # This file
```

## Development

### Adding New Discovery Schemas

1. Add the DS JSON file to `resources/discovery-schemas/`
2. Implement combination logic in `ds_combine.clj`
3. Add completion criteria in the appropriate namespace
4. The orchestrator will automatically include it in the flow

### Testing Tools

You can test individual tools in the REPL:

```clojure
;; Test with surrogate expert
(def project (:project_id (sur-start-expert {:domain "craft-beer"})))

;; Check available Discovery Schemas
(orch-get-next-ds {:project_id project :conversation_id "conv-1"})

;; Start a specific DS
(orch-start-ds-pursuit {:project_id project
                        :conversation_id "conv-1"
                        :ds_id "process/warm-up"})

;; Generate and answer questions
(def q (iviewr-formulate-question {:project_id project
                                   :conversation_id "conv-1"
                                   :ds_id "process/warm-up"}))
(def a (sur-answer {:project_id project :question (:question q)}))
(iviewr-interpret-response {:project_id project
                            :conversation_id "conv-1"
                            :ds_id "process/warm-up"
                            :answer (:answer a)
                            :question_asked (:question q)})
```

## Troubleshooting

### Database Connection Issues
- The DBs are in `$SCHEDTBD_DB` if it is set, otherwise in `./dbs`
- Check write permissions on the database directory

### MCP Connection Issues
- Check Claude Desktop logs for connection errors
- Ensure the server is running and accessible
- Verify the configuration path is absolute, not relative

### Interview State Issues
- Each project maintains its own database
- Use `sys_get_current_ds` and `orch_get_progress` to check current state
- Projects persist between server restarts

## Future Enhancements

- [ ] Additional Discovery Schema templates
- [ ] MiniZinc model generation from collected knowledge
- [ ] Advanced table-based communication for complex data entry
- [ ] Integration with schedulingTBD's visualization tools
- [ ] Support for resuming interviews across sessions
- [ ] Multi-user/multi-project management
- [ ] Export interview results to various formats
- [ ] LangGraph integration for more sophisticated orchestration

## Contributing

This project is part of NIST's Human/AI Teaming for Manufacturing Digital Twins research. Contributions and feedback are welcome!

## License

[License information to be added]
