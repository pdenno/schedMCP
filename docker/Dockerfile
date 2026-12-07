# syntax=docker/dockerfile:1
# schedTBD MCP server: Clojure + MiniZinc + OR-Tools CP-SAT + Python (post-processors, run with uv) + git (edit_deployment).
# Adapted from examples/sched6/docker/Dockerfile.
# Serves MCP Streamable HTTP at http://<host>:8090/mcp (see config.edn :mcp-port, :mcp-transport).
# Build context is the repository root:  docker build -f docker/Dockerfile .
FROM clojure:temurin-21-tools-deps-noble

ARG MZN_VERSION=2.9.4
ARG ORTOOLS_TAG=v9.12
ARG ORTOOLS_VERSION=9.12.4544

# curl is also for the compose healthcheck; git is for the repositories edit_deployment makes.
RUN apt-get update \
 && apt-get install -y --no-install-recommends curl ca-certificates python3 git \
 && rm -rf /var/lib/apt/lists/*

# uv runs solutions' Python post-processors (sched-tbd.tools.python.core); a script may declare
# its dependencies in a PEP 723 header.
COPY --from=ghcr.io/astral-sh/uv:0.6.17 /uv /usr/local/bin/uv

# MiniZinc bundle at /opt/minizinc/current -- the path sched-tbd.tools.minizinc.core defaults to,
# and the one it string-rewrites to derive MZN_SOLVER_PATH and the stdlib directory.
RUN mkdir -p /opt/minizinc \
 && curl -fsSL "https://github.com/MiniZinc/MiniZincIDE/releases/download/${MZN_VERSION}/MiniZincIDE-${MZN_VERSION}-bundle-linux-x86_64.tgz" \
    | tar xz -C /opt/minizinc \
 && ln -s "/opt/minizinc/MiniZincIDE-${MZN_VERSION}-bundle-linux-x86_64" /opt/minizinc/current

# Standalone OR-Tools, with cp-sat (the default solver) repointed at it rather than the bundle's.
RUN mkdir -p /opt/or-tools \
 && curl -fsSL "https://github.com/google/or-tools/releases/download/${ORTOOLS_TAG}/or-tools_amd64_ubuntu-24.04_cpp_v${ORTOOLS_VERSION}.tar.gz" \
    | tar xz -C /opt/or-tools \
 && ln -s "$(ls -d /opt/or-tools/or-tools_*)" /opt/or-tools/current
COPY docker/cp-sat.msc /opt/minizinc/current/share/minizinc/solvers/cp-sat.msc
RUN /opt/minizinc/current/bin/minizinc --solvers | grep -q "cp-sat"

# SCHEDTBD_MCP_HOST: a published port arrives from the Docker bridge, not the container's own
# loopback, so the server must listen on all interfaces *inside* the container. compose
# publishes it as 127.0.0.1:8090:8090, and that is what keeps it off the network.
ENV MINIZINC_PATH=/opt/minizinc/current/bin/minizinc \
    SCHEDTBD_DB=/data/sched-tbd \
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
