#!/usr/bin/env bash
# Builds the Rust baseline in an official Rust container, with cargo's defaults and size-tuned.
# Bookworm has glibc 2.36, newer than the 2.34 in Amazon Linux 2023, so this uses bullseye (2.31).
set -euo pipefail
BENCH_DIR="$(cd "$(dirname "$0")/.." && pwd)"
docker run --rm --platform linux/arm64 --cpus "${RUST_CPUS:-6}" -v "$BENCH_DIR/rust:/src" -w /src \
  -e CARGO_HOME=/src/target/cargo-home rust:1-bullseye \
  sh -c 'rustc --version; cargo build --release && cargo build --profile size; chown -R '"$(id -u):$(id -g)"' target Cargo.lock'
