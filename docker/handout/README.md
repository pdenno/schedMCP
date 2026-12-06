# schedTBD: quick start

schedTBD interviews you, or a simulated expert, about a manufacturing scheduling problem. You work
in a browser panel, with two assistants: Your Design Partner, which interviews you and records what it
learns, and The Concierge, which answers questions about the system and the project.

You need Docker with Compose v2, and access to an LLM endpoint that speaks OpenAI's `/v1` API
(OpenAI itself, or a vLLM or Ollama server).

## Setup

```bash
cp .env.example .env
$EDITOR .env
docker compose up -d
```

In `.env`, set:

* `SCHEDTBD_REASON_BASE_URL`, `SCHEDTBD_REASON_MODEL` and, if your endpoint needs one,
  `SCHEDTBD_REASON_KEY`.
* `OPENCLAW_GATEWAY_TOKEN`. Generate it with `openssl rand -hex 32`.

The first start pulls two images and takes a minute or two.

## Use

Open <http://localhost:8090/panel/>, choose **New project**, and name it after your plant or product
line. Then tell Your Design Partner to start the interview, and answer its questions in your own words.

To watch it work without answering questions yourself, open OpenClaw's Control UI at
<http://localhost:18789> (paste your gateway token when asked) and ask it to interview a surrogate
expert, for example one for a craft brewery.

## Files

| File | Purpose |
|---|---|
| `docker-compose.yml` | The two services: `sched-tbd` (the engine) and `openclaw` (the orchestrator) |
| `.env.example` | Template for `.env`, which holds your model settings and token |
| `openclaw-config/openclaw.json` | Points OpenClaw at schedTBD and your model |

## Housekeeping

```bash
docker compose logs -f sched-tbd       # engine log
docker compose down                    # stop (data is kept in Docker volumes)
docker compose down -v                 # stop and delete all data
```

Both ports are bound to `127.0.0.1`, so only this machine can reach them. If 8090 or 18789 is
already in use, set `SCHEDTBD_HOST_PORT` or `OPENCLAW_HOST_PORT` in `.env`.
