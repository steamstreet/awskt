#!/usr/bin/env bash
# Collects every binary that has been built into build/stage/<name>/bootstrap, with a stripped copy,
# extracts the libcrypt layer, and writes results/sizes.csv and results/needed.csv.
set -euo pipefail
BENCH_DIR="$(cd "$(dirname "$0")/.." && pwd)"
cd "$BENCH_DIR"
stage=build/stage; rm -rf "$stage"; mkdir -p "$stage" results
for m in baseline sdk-baseline awskt-dynamodb sdk-dynamodb awskt-three sdk-three; do
  f="$m/build/bin/linuxArm64/releaseExecutable/$m.kexe"
  [ -f "$f" ] && mkdir -p "$stage/$m" && cp "$f" "$stage/$m/bootstrap"
done
for v in release:rust-dynamodb size:rust-dynamodb-size; do
  f="rust/target/${v%%:*}/rust-dynamodb"
  [ -f "$f" ] && mkdir -p "$stage/${v#*:}" && cp "$f" "$stage/${v#*:}/bootstrap"
done
mkdir -p "$stage/layer/lib"
docker run --rm --platform linux/arm64 amazonlinux:2 cat /usr/lib64/libcrypt.so.1 > "$stage/layer/lib/libcrypt.so.1"
chmod 755 "$stage"/*/bootstrap "$stage/layer/lib/libcrypt.so.1"

# One strip for every binary, and the ELF details, from one container.
docker run --rm --platform linux/arm64 -v "$PWD/$stage:/s" rust:1-bookworm sh -c '
  cd /s; for d in */bootstrap; do n=${d%/bootstrap}; mkdir -p "$n/stripped"
    strip -o "$n/stripped/bootstrap" "$d"
    echo "$n,$(readelf -d "$d" | sed -n "s/.*(NEEDED).*\[\(.*\)\]/\1/p" | tr "\n" " ")"
  done; strip --version | head -1 >&2' > results/needed.csv

zipped() { (cd "$1" && rm -f z.zip && zip -9 -X -q z.zip "$2" && stat -f %z z.zip 2>/dev/null || stat -c %s "$1/z.zip"); }
layer=$(zipped "$stage/layer" lib/libcrypt.so.1)
echo "name,raw_bytes,stripped_bytes,zip_raw_bytes,zip_stripped_bytes,layer_zip_bytes" > results/sizes.csv
for d in "$stage"/*/bootstrap; do
  dir=$(dirname "$d"); n=$(basename "$dir")
  need=0; grep "^$n," results/needed.csv | grep -q libcrypt.so.1 && need=$layer
  echo "$n,$(wc -c <"$d" | tr -d ' '),$(wc -c <"$dir/stripped/bootstrap" | tr -d ' '),$(zipped "$dir" bootstrap),$(zipped "$dir/stripped" bootstrap),$need" >> results/sizes.csv
done
cat results/sizes.csv results/needed.csv
