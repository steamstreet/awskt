#!/usr/bin/env bash
# Links the release linuxArm64 binaries, one at a time. Pass module names to link only those.
set -euo pipefail
source "$(dirname "$0")/env.sh"
cd "$BENCH_DIR"
modules=("$@")
[ ${#modules[@]} -gt 0 ] || modules=(baseline sdk-baseline awskt-dynamodb sdk-dynamodb awskt-three sdk-three)
compile=(); link=()
for m in "${modules[@]}"; do
  compile+=(":$m:compileKotlinLinuxArm64"); link+=(":$m:linkReleaseExecutableLinuxArm64")
done
# Compile first, so the link tasks' durations hold no downloads and no source compilation.
./gradlew --continue "${compile[@]}"
for l in "${link[@]}"; do ./gradlew "$l" --rerun; done
