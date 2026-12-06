#!/usr/bin/env bash
# Build (and optionally push) the schedMCP image, stamping it with what it was built from.
#
#   docker/build.sh 0.1.0           build only
#   docker/build.sh 0.1.0 --push    build, then push to Docker Hub
#
# The version also appears in docker/docker-compose.yml and docker/handout/docker-compose.yml.
# Those are what people run, so bump them to match -- this script warns if they disagree.
set -euo pipefail

VERSION="${1:?usage: docker/build.sh <version> [--push]}"
IMAGE="podenno/sched-mcp"
cd "$(dirname "$0")/.."

SHA="$(git rev-parse --short HEAD 2>/dev/null || echo unknown)"
# A dirty tree means the image contains work that is in no commit, so say so in the stamp.
git diff --quiet 2>/dev/null && git diff --cached --quiet 2>/dev/null || SHA="${SHA}-dirty"

for f in docker/docker-compose.yml docker/handout/docker-compose.yml; do
  grep -q "${IMAGE}:${VERSION}" "$f" || echo "warning: $f does not reference ${IMAGE}:${VERSION}"
done

docker build -f docker/Dockerfile \
  --build-arg "SCHED_MCP_VERSION=${VERSION}" \
  --build-arg "SCHED_MCP_GIT_SHA=${SHA}" \
  -t "${IMAGE}:${VERSION}" .

echo "built ${IMAGE}:${VERSION} from ${SHA}"

if [ "${2:-}" = "--push" ]; then
  docker push "${IMAGE}:${VERSION}"
  echo "pushed ${IMAGE}:${VERSION}"
fi
