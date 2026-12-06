# schedMCP: quick start

schedMCP interviews you, or a simulated expert, about a manufacturing scheduling problem. You talk to
an AI orchestrator in a browser. The orchestrator uses schedMCP's tools to pick topics, ask
questions and record what it learns.

You need Docker with Compose v2, and access to an LLM endpoint that speaks OpenAI's `/v1` API
(OpenAI itself, or a vLLM or Ollama server).

## Setup

```bash
cp .env.example .env
$EDITOR .env
docker compose up -d
```

In `.env`, set:

* `SCHED_MCP_REASON_BASE_URL`, `SCHED_MCP_REASON_MODEL` and, if your endpoint needs one,
  `SCHED_MCP_REASON_KEY`.
* `OPENCLAW_GATEWAY_TOKEN`. Generate it with `openssl rand -hex 32`.

The first start pulls two images and takes a minute or two.

## Use

Open <http://localhost:18789> and paste your gateway token when asked. Ask the orchestrator to start
an interview about your production scheduling. Or, to watch it work without answering questions
yourself, ask it to interview a surrogate expert (for example, one for a craft brewery).

## Files

| File | Purpose |
|---|---|
| `docker-compose.yml` | The two services: `sched-mcp` (the engine) and `openclaw` (the orchestrator) |
| `.env.example` | Template for `.env`, which holds your model settings and token |
| `openclaw-config/openclaw.json` | Points OpenClaw at schedMCP and your model |

## Housekeeping

```bash
docker compose logs -f sched-mcp       # engine log
docker compose down                    # stop (data is kept in Docker volumes)
docker compose down -v                 # stop and delete all data
```

Both ports are bound to `127.0.0.1`, so only this machine can reach them. If 8090 or 18789 is
already in use, set `SCHED_MCP_HOST_PORT` or `OPENCLAW_HOST_PORT` in `.env`.
