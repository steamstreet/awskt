#!/usr/bin/env bash
# Packages the four JVM functions.
set -euo pipefail
source "$(dirname "$0")/env.sh"
cd "$BENCH_DIR"
./gradlew packageDir "$@"
