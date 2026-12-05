#!/usr/bin/env bash
set -euo pipefail
repo_dir="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)"
if [[ $# == 0 ]]; then set -- verify; fi
docker run --rm --network host \
  -e TESTCONTAINERS_HOST_OVERRIDE=127.0.0.1 \
  -v "$repo_dir:$repo_dir" -w "$repo_dir" \
  -v billing-maven-cache:/root/.m2 \
  -v /var/run/docker.sock:/var/run/docker.sock \
  maven:3.9-eclipse-temurin-21 mvn --batch-mode --no-transfer-progress "$@"
