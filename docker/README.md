# Dockerized schedTBD

Two containers, adapted from `examples/sched6/docker`, and two things you can open in a browser.

```
                        ┌──────────────────────┐
  you ──► :18789 ──────►│  openclaw            │   the orchestrator (Your Design Partner): it calls
          Control UI    │  (agent runtime)     │   schedTBD's orch_/iviewr_/sur_ tools
                        └──────┬───────────────┘
                MCP over the   │    ▲ the panel's requests to Your Design Partner
              private network  │    │ (/v1/chat/completions, gateway token)
       http://sched-tbd:8090/mcp    │
                               ▼    │
                        ┌───────────┴──────────┐
  you ──► :8090 ───────►│  sched-tbd           │   the engine: Discovery Schemas, project DBs,
          /panel/       │  (this repository)   │   interviewer, surrogate expert, The Concierge
                        └──────────────────────┘
```

* **sched-tbd** — built from this repository and run as `clojure -M -m sched-tbd.main`. It serves MCP
  **Streamable HTTP** at `/mcp` on port 8090 (`:mcp-transport :streamable` in `config.edn`), and the
  **expert panel** at `/panel/` with its websocket at `/ws`.
* **openclaw** — the agent that drives schedTBD's tools. Its **Control UI** on 18789 is an operator
  console onto the same orchestrator.

**The expert panel** (<http://localhost:8090/panel/>) is where a manufacturer works. They choose or
create a project, then:

* **Tell Your Design Partner** what they want done, such as "start the interview". schedTBD forwards
  the request to the orchestrator in OpenClaw, so the gateway token never reaches the browser.
* **Answer interview questions.** The orchestrator puts each question to the person in the panel with
  the `iviewr_ask_expert` tool, which waits for their reply.
* **Ask The Concierge** about the system or what has been said. It reads the project but changes
  nothing.

Unlike sched6 there is no MiniZinc pane, no Ollama and no MiniZinc/OR-Tools yet.

## Quick start

```bash
npm install                          # once (or copy node_modules from a sched6 checkout)
npx shadow-cljs release frontend     # builds the panel into resources/public/js
cd docker
cp .env.example .env
$EDITOR .env                         # SCHEDTBD_REASON_*, OPENCLAW_GATEWAY_TOKEN
docker compose up -d --build
```

Then open <http://localhost:8090/panel/>.

The panel build is **not** optional: `resources/public/js` is git-ignored, so without it the image
ships an empty panel.

The compose file declares both `build:` and `image:`. `--build` builds locally and tags the result
with the pinned image name; without it, compose pulls the published image. Use `docker/build.sh`
(below) to make a release image, so the version and git SHA get stamped in.

The first build downloads the Clojure dependency tree. Later builds reuse that layer unless
`deps.edn` changes. The image is about 1.1 GB.

## Configuring the model

Models are configured **by role, not by vendor**. Any endpoint that speaks OpenAI's `/v1` API will
do: OpenAI, NIST rchat, or a vLLM or Ollama server.

```
SCHEDTBD_REASON_BASE_URL=   # the endpoint, including the API prefix, e.g. https://api.openai.com/v1
SCHEDTBD_REASON_MODEL=      # the model name it serves (required)
SCHEDTBD_REASON_KEY=        # omit if the endpoint needs no key
SCHEDTBD_MINI_*             # optional cheaper model for :mini work
```

The variables are forwarded to **both** services. The engine uses them for its interviewer and
surrogate expert, and OpenClaw uses them for the orchestrator. When `SCHEDTBD_REASON_MODEL` is set,
`src/sched_tbd/llm.clj` defaults to the `:roles` provider. Outside Docker, with these variables unset,
it still defaults to `:openai` with `OPENAI_API_KEY`.

## Building a release image

```bash
docker/build.sh 0.1.1              # build only
docker/build.sh 0.1.1 --push       # build, then push to Docker Hub
```

You can run it from any directory, because it changes to the repository root itself. It stamps
`SCHEDTBD_VERSION` and `SCHEDTBD_GIT_SHA` (with `-dirty` appended if the working tree has
uncommitted changes) and sets OCI labels. It also warns if a compose file names a different tag.
**Bump both** `docker/docker-compose.yml` and `docker/handout/docker-compose.yml`, since those are
what people actually run.

## What the image contains

| Path | Contents |
|---|---|
| `/app` | The repository minus `.dockerignore`d paths, run as `clojure -M -m sched-tbd.main` |
| `/data/sched-tbd` | `SCHEDTBD_DB`, the system and project Datahike stores (volume `sched-tbd-db`) |
| `/app/logs` | Agent logs (volume `sched-tbd-logs`). Console logging goes to `docker compose logs`. |
| `/opt/minizinc/current`, `/opt/or-tools/current` | MiniZinc 2.9.4 with OR-Tools CP-SAT (the default solver) for `mzn_run_model` |
| `/usr/local/bin/uv`, `python3`, `git` | Python post-processors of solutions; the repositories `edit_deployment` makes (not persisted) |

A third service, `ollama`, serves the embedding model (`nomic-embed-text:v1.5`, pulled on first start into volume
`ollama-models`) behind `relevant_q_and_a`. Until it is ready, search falls back to word overlap.

`.dockerignore` excludes `env/` (so the dev-only `dev_eval` tool never ships), `test/`, `dbs/`,
`examples/`, `data/projects/`, `docker/.env` and `data/briefs/arconic-massena.md` (a brief naming a real manufacturer; the other briefs ship). On first start the engine creates a fresh system DB
and loads the Discovery Schemas into it.

## Ports

| Port | Bound to | Service |
|---|---|---|
| 18789 | 127.0.0.1 | OpenClaw Control UI + gateway (token-authenticated) |
| 8090 | 127.0.0.1 | schedTBD MCP at `/mcp`, the expert panel at `/panel/` and its websocket at `/ws` — **unauthenticated**, loopback only |

You can move either host port with `SCHEDTBD_HOST_PORT` and `OPENCLAW_HOST_PORT` in `docker/.env`.
That is useful when a development REPL already holds 8090. Inside the container, the engine always
listens on 8090.

Compose sets `SCHEDTBD_MCP_HOST=0.0.0.0` **only because** a published port arrives from the Docker
bridge rather than from the container's own loopback. The publish `127.0.0.1:8090:8090` is what
keeps `/mcp` and `/panel/` off the network. **Do not change it to `8090:8090`**, because that would
put an unauthenticated tool runner on the network. Anyone who can reach the panel can also drive the
orchestrator, and can set an API key through `POST /panel/api/keys` (keys are never revealed).

## Handy commands

```bash
docker compose logs -f sched-tbd
docker compose exec openclaw openclaw mcp probe     # expect: schedtbd: 11 tools, resources, prompts
claude mcp add --transport http schedtbd-docker http://localhost:8090/mcp   # a local MCP client
```

To reset all schedTBD data (the compose project is named `sched-tbd`, so volume names carry that
prefix):

```bash
docker compose down && docker volume rm sched-tbd_sched-tbd-db
```

## The handout bundle

`handout/` is the self-contained copy to give other people. It has four files, no source and no
`.env`, and it pulls the published image rather than building one. `podenno/sched-tbd` must be
pushed (`docker/build.sh <version> --push`) before the handout works. See `handout/README.md`.

## Notes and known gaps

* **Tool approval.** `openclaw mcp probe` reports that the tools "have no safety annotations; calls
  require approval in prompting session postures". Adding MCP tool annotations (e.g. `readOnlyHint`
  on `orch_get_progress`) in `mcp_util/create-async-tool` would remove the approval prompts.
* **Orchestrator guidance.** `resources/mcp-orchestrator-guide.md` is not yet an MCP resource, so
  OpenClaw's agent learns the workflow only from tool descriptions.
* **Progress while Your Design Partner works.** OpenClaw's stream doesn't report the tools it calls,
  so the panel shows elapsed time but not the steps. The engine log has them:
  `docker compose logs sched-tbd | grep "MCP tool"`.
* **A slow answer.** OpenClaw gives an MCP tool call 15 minutes (`requestTimeoutMs` in
  `openclaw.json`). If the expert takes longer to answer, `iviewr_ask_expert` fails on OpenClaw's
  side, and the orchestrator has to ask again.
