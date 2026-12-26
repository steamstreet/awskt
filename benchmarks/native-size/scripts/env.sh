# Sourced by the other scripts. Keeps Gradle's and Kotlin/Native's caches out of the home directory,
# so nothing here reads or changes ~/.gradle or ~/.konan.
BENCH_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
REPO_DIR="$(cd "$BENCH_DIR/../.." && pwd)"
CACHE_DIR="${BENCH_CACHE_DIR:-$BENCH_DIR/build/cache}"
export GRADLE_USER_HOME="$CACHE_DIR/gradle"
export KONAN_DATA_DIR="$CACHE_DIR/konan"
