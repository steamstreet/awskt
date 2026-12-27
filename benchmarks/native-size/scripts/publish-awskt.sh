#!/usr/bin/env bash
# Builds the linuxArm64 klibs and the JVM jars of the awskt modules under test, with awskt's own
# compiler version, into a file repository inside build/. Nothing is published anywhere else.
set -euo pipefail
source "$(dirname "$0")/env.sh"
export BENCH_REPO="$BENCH_DIR/build/awskt-repo"
rm -rf "$BENCH_REPO"
tasks=()
for m in :lambda:lambda-native :lambda:lambda-coroutines :env :standards :logging :dynamo :linux-http \
         :aws:aws-signing :aws:aws-core :aws:aws-dynamodb :aws:aws-s3 :aws:aws-eventbridge :aws:aws-secretsmanager; do
  tasks+=("$m:publishLinuxArm64PublicationToBenchRepository" "$m:publishKotlinMultiplatformPublicationToBenchRepository")
done
for m in :dynamo :aws:aws-signing :aws:aws-core :aws:aws-dynamodb :aws:aws-s3 :aws:aws-eventbridge; do
  tasks+=("$m:publishJvmPublicationToBenchRepository")
done
cd "$REPO_DIR"
./gradlew --init-script "$BENCH_DIR/scripts/bench-repo.init.gradle.kts" --parallel "${tasks[@]}" -x dokkaHtml "$@"
