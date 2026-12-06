# syntax=docker/dockerfile:1
# schedTBD MCP server (adapted from examples/sched6/docker/Dockerfile, without MiniZinc/OR-Tools/Python).
# Serves MCP Streamable HTTP at http://<host>:8090/mcp (see config.edn :mcp-port, :mcp-transport).
# Build context is the repository root:  docker build -f docker/Dockerfile .
FROM clojure:temurin-21-tools-deps-noble

# curl is for the compose healthcheck.
RUN apt-get update \
 && apt-get install -y --no-install-recommends curl ca-certificates \
 && rm -rf /var/lib/apt/lists/*

# SCHEDTBD_MCP_HOST: a published port arrives from the Docker bridge, not the container's own
# loopback, so the server must listen on all interfaces *inside* the container. compose
# publishes it as 127.0.0.1:8090:8090, and that is what keeps it off the network.
ENV SCHEDTBD_DB=/data/sched-tbd \
    SCHEDTBD_MCP_HOST=0.0.0.0

WORKDIR /app
# Dependencies resolve from deps.edn alone, so this layer survives source edits.
COPY deps.edn ./
RUN clojure -P
COPY . ./
RUN mkdir -p /app/logs /data/sched-tbd/system /data/sched-tbd/projects

# What build this is. .git is excluded from the build context; docker/build.sh passes these in.
ARG SCHEDTBD_VERSION=dev
ARG SCHEDTBD_GIT_SHA=unknown
ENV SCHEDTBD_VERSION=${SCHEDTBD_VERSION} \
    SCHEDTBD_GIT_SHA=${SCHEDTBD_GIT_SHA}
LABEL org.opencontainers.image.version=${SCHEDTBD_VERSION} \
      org.opencontainers.image.revision=${SCHEDTBD_GIT_SHA} \
      org.opencontainers.image.title="schedTBD"

EXPOSE 8090
CMD ["clojure", "-M", "-m", "sched-tbd.main"]
