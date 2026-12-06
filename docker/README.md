# Dockerized schedMCP

Two containers, adapted from `examples/sched6/docker`.

```
                        ┌──────────────────────┐
  you ──► :18789 ──────►│  openclaw            │   the orchestrator: you talk to it, it calls
          Control UI    │  (agent runtime)     │   schedMCP's orch_/iviewr_/sur_ tools
                        └──────────┬───────────┘
                                   │ MCP over the private network
                                   ▼  http://sched-mcp:8090/mcp
                        ┌──────────────────────┐
                        │  sched-mcp           │   the engine: Discovery Schemas, project DBs,
                        │  (this repository)   │   interviewer and surrogate-expert LLM calls
                        └──────────────────────┘
```

* **sched-mcp** — built from this repository and run as `clojure -M -m sched-mcp.main`. It serves MCP
  **Streamable HTTP** at `/mcp` on port 8090 (`:mcp-transport :streamable` in `config.edn`).
* **openclaw** — the agent that drives schedMCP's tools. Its **Control UI** on 18789 is where you talk
  to the orchestrator.

Unlike sched6, there is no expert panel, no Ollama and no MiniZinc/OR-Tools, because schedMCP doesn't
use them yet. A human expert answers interview questions in the OpenClaw chat. Alternatively, the
`sur_` tools can simulate an expert.

## Quick start

```bash
cd docker
cp .env.example .env
$EDITOR .env                         # SCHED_MCP_REASON_*, OPENCLAW_GATEWAY_TOKEN
docker compose up -d --build
```

Then open <http://localhost:18789>, the OpenClaw Control UI, and talk to the orchestrator there.

The compose file declares both `build:` and `image:`. `--build` builds locally and tags the result
with the pinned image name; without it, compose pulls the published image. Use `docker/build.sh`
(below) to make a release image, so the version and git SHA get stamped in.

The first build downloads the Clojure dependency tree. Later builds reuse that layer unless
`deps.edn` changes. The image is about 1.1 GB.

## Configuring the model

Models are configured **by role, not by vendor**. Any endpoint that speaks OpenAI's `/v1` API will
do: OpenAI, NIST rchat, or a vLLM or Ollama server.

```
SCHED_MCP_REASON_BASE_URL=   # the endpoint, including the API prefix, e.g. https://api.openai.com/v1
SCHED_MCP_REASON_MODEL=      # the model name it serves (required)
SCHED_MCP_REASON_KEY=        # omit if the endpoint needs no key
SCHED_MCP_MINI_*             # optional cheaper model for :mini work
```

The variables are forwarded to **both** services. The engine uses them for its interviewer and
surrogate expert, and OpenClaw uses them for the orchestrator. When `SCHED_MCP_REASON_MODEL` is set,
`src/sched_mcp/llm.clj` defaults to the `:roles` provider. Outside Docker, with these variables unset,
it still defaults to `:openai` with `OPENAI_API_KEY`.

## Building a release image

```bash
docker/build.sh 0.1.1              # build only
docker/build.sh 0.1.1 --push       # build, then push to Docker Hub
```

You can run it from any directory, because it changes to the repository root itself. It stamps
`SCHED_MCP_VERSION` and `SCHED_MCP_GIT_SHA` (with `-dirty` appended if the working tree has
uncommitted changes) and sets OCI labels. It also warns if a compose file names a different tag.
**Bump both** `docker/docker-compose.yml` and `docker/handout/docker-compose.yml`, since those are
what people actually run.

## What the image contains

| Path | Contents |
|---|---|
| `/app` | The repository minus `.dockerignore`d paths, run as `clojure -M -m sched-mcp.main` |
| `/data/sched-mcp` | `SCHED_MCP_DB`, the system and project Datahike stores (volume `sched-mcp-db`) |
| `/app/logs` | Agent logs (volume `sched-mcp-logs`). Console logging goes to `docker compose logs`. |

`.dockerignore` excludes `env/` (so the dev-only `dev_eval` tool never ships), `test/`, `dbs/`,
`examples/`, `data/projects/`, `docker/.env` and `data/briefs/arconic-massena.md` (a brief naming a real manufacturer; the other briefs ship). On first start the engine creates a fresh system DB
and loads the Discovery Schemas into it.

## Ports

| Port | Bound to | Service |
|---|---|---|
| 18789 | 127.0.0.1 | OpenClaw Control UI + gateway (token-authenticated) |
| 8090 | 127.0.0.1 | schedMCP MCP at `/mcp`, **unauthenticated**, loopback only |

You can move either host port with `SCHED_MCP_HOST_PORT` and `OPENCLAW_HOST_PORT` in `docker/.env`.
That is useful when a development REPL already holds 8090. Inside the container, the engine always
listens on 8090.

Compose sets `SCHED_MCP_HOST=0.0.0.0` **only because** a published port arrives from the Docker
bridge rather than from the container's own loopback. The publish `127.0.0.1:8090:8090` is what
keeps `/mcp` off the network. **Do not change it to `8090:8090`**, because that would put an
unauthenticated tool runner on the network.

## Handy commands

```bash
docker compose logs -f sched-mcp
docker compose exec openclaw openclaw mcp probe     # expect: schedmcp: 10 tools, resources, prompts
claude mcp add --transport http schedmcp-docker http://localhost:8090/mcp   # a local MCP client
```

To reset all schedMCP data (the compose project is named `schedmcp`, so volume names carry that
prefix):

```bash
docker compose down && docker volume rm schedmcp_sched-mcp-db
```

## The handout bundle

`handout/` is the self-contained copy to give other people. It has four files, no source and no
`.env`, and it pulls the published image rather than building one. `podenno/sched-mcp` must be
pushed (`docker/build.sh <version> --push`) before the handout works. See `handout/README.md`.

## Notes and known gaps

* **Tool approval.** `openclaw mcp probe` reports that the tools "have no safety annotations; calls
  require approval in prompting session postures". Adding MCP tool annotations (e.g. `readOnlyHint`
  on `orch_get_progress`) in `mcp_util/create-async-tool` would remove the approval prompts.
* **Orchestrator guidance.** `resources/mcp-orchestrator-guide.md` is not yet an MCP resource, so
  OpenClaw's agent learns the workflow only from tool descriptions.
* **No Open WebUI and no `/v1/chat/completions`.** Unlike sched6's config, `openclaw.json` does not
  enable the gateway's chat-completions endpoint, because nothing here uses it.
