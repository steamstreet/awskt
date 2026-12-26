#!/usr/bin/env python3
"""Measures local startup, latency and memory of every binary in build/stage. Local, not Lambda.

Usage: measure.py [starts] [warm-runs]
"""
import csv
import json
import os
import random
import statistics
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
STAGE = ROOT / "build/stage"
IMAGE = "public.ecr.aws/lambda/provided:al2023"
NET = "awskt-bench"
MOCK_IMAGE = "awskt-bench-mock"
starts = int(sys.argv[1]) if len(sys.argv) > 1 else 60
warm_runs = int(sys.argv[2]) if len(sys.argv) > 2 else 5
WARM = 200
# Variants, each written to its own result files:
DELAYED_ACK = bool(os.environ.get("BENCH_DELAYED_ACK"))  # keep Linux's delayed ACKs
SMALL_CA = bool(os.environ.get("BENCH_SMALL_CA"))        # a CA bundle of one certificate
REPEAT = os.environ.get("BENCH_REPEAT", "")              # a label, which also changes the order
TAG = "-delayed-ack" * DELAYED_ACK + "-small-ca" * SMALL_CA + (f"-{REPEAT}" if REPEAT else "")

names = sorted(p.parent.name for p in STAGE.glob("*/bootstrap"))


def docker(*args, **kw):
    return subprocess.run(["docker", *args], check=True, text=True, **kw)


def cleanup():
    subprocess.run(["docker", "rm", "-f", f"{NET}-mock"], capture_output=True)


docker("run", "--rm", "--platform", "linux/arm64", "-v", f"{ROOT}:/b", "rust:1-bookworm",
       "gcc", "-O2", "-static", "-Wall", "-o", "/b/build/stage/runner", "/b/harness/runner.c")
# A throwaway CA, trusted by adding it to a copy of the image's own CA bundle.
TLS = ROOT / "build/tls"
TLS.mkdir(parents=True, exist_ok=True)
docker("run", "--rm", "--platform", "linux/arm64", "-v", f"{TLS}:/t", "-w", "/t", "rust:1-bookworm", "sh", "-ec", """
  openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:P-256 -nodes -days 30 -subj /CN=bench-ca -keyout ca.key -out ca.pem
  openssl req -newkey ec -pkeyopt ec_paramgen_curve:P-256 -nodes -subj /CN=localhost -keyout server.key -out server.csr
  printf 'subjectAltName=DNS:localhost\nbasicConstraints=CA:FALSE\nextendedKeyUsage=serverAuth\n' > ext
  openssl x509 -req -in server.csr -CA ca.pem -CAkey ca.key -CAcreateserial -days 30 -extfile ext -out server.pem
  chmod 644 *""", capture_output=True)
BUNDLE = "/etc/pki/ca-trust/extracted/pem/tls-ca-bundle.pem"
bundle = docker("run", "--rm", "--platform", "linux/arm64", "--entrypoint", "cat", IMAGE, BUNDLE, stdout=subprocess.PIPE).stdout
(TLS / "bundle.pem").write_text(("" if SMALL_CA else bundle) + (TLS / "ca.pem").read_text())
ENDPOINTS = {"http": "http://127.0.0.1:9000", "https": "https://localhost:9443"}

docker("build", "-q", "--platform", "linux/arm64", "-t", MOCK_IMAGE, str(ROOT / "harness"), stdout=subprocess.DEVNULL)
cleanup()
try:
    docker("run", "-d", "--name", f"{NET}-mock", "--cap-add", "NET_ADMIN", "--cpuset-cpus", "4-7", "-v", f"{ROOT / 'harness'}:/h:ro", "-v", f"{TLS}:/tls:ro", MOCK_IMAGE,
           "python", "/h/mock.py", "9000", "9443", "/tls/server.pem", "/tls/server.key", stdout=subprocess.DEVNULL)

    # Linux delays a lone ACK by 40 ms. A client that leaves Nagle's algorithm on and writes a request
    # in two parts then waits for it, and how long depends on the server, not on the client's own
    # work. BENCH_DELAYED_ACK=1 keeps the default, to show the effect.
    if not DELAYED_ACK:
        docker("exec", f"{NET}-mock", "ip", "route", "replace", "local", "127.0.0.0/8", "dev", "lo",
               "table", "local", "proto", "kernel", "scope", "host", "src", "127.0.0.1", "quickack", "1")
        docker("exec", f"{NET}-mock", "ip", "route", "replace", "local", "127.0.0.1", "dev", "lo",
               "table", "local", "proto", "kernel", "scope", "host", "src", "127.0.0.1", "quickack", "1")
    # The two containers share a network namespace, because awskt's S3 client refuses plain HTTP to
    # anything but loopback. Every binary gets the same endpoint.
    #
    # One discarded start each, so every binary is in the page cache. Then the counted runs, in a
    # random order so that drift on the host spreads over all of them.
    random.seed(f"20261226{REPEAT}")
    schedule = [(n, c, e) for n in names for e in ENDPOINTS.values()
                for c in [1] * starts + [WARM + 1] * warm_runs]
    random.shuffle(schedule)
    schedule = [(n, 1, ENDPOINTS["https"]) for n in names] + schedule
    env = {
        "AWS_LAMBDA_RUNTIME_API": "127.0.0.1:9000", "AWS_LAMBDA_FUNCTION_NAME": "bench",
        "AWS_LAMBDA_FUNCTION_MEMORY_SIZE": "1769", "AWS_LAMBDA_FUNCTION_VERSION": "$LATEST",
        "AWS_LAMBDA_LOG_GROUP_NAME": "bench", "AWS_LAMBDA_LOG_STREAM_NAME": "bench",
        "AWS_REGION": "us-west-2", "AWS_DEFAULT_REGION": "us-west-2",
        "AWS_ACCESS_KEY_ID": "AKIDEXAMPLE", "AWS_SECRET_ACCESS_KEY": "dummy", "AWS_SESSION_TOKEN": "dummy",
        # Lambda's own order for provided.al2023 puts /opt/lib, where the layer lands, on this path.
        "LD_LIBRARY_PATH": "/bench/layer/lib:/lib64:/usr/lib64",
    }
    flags = [x for k, v in env.items() for x in ("-e", f"{k}={v}")]
    subprocess.run("until docker exec %s-mock python -c 'import socket;socket.create_connection((\"localhost\",9000))' 2>/dev/null; do sleep 0.2; done" % NET, shell=True, check=True)
    out = docker("run", "--rm", "-i", "--platform", "linux/arm64", "--network", f"container:{NET}-mock", "--cpuset-cpus", "2",
                 *flags, "-v", f"{TLS / 'bundle.pem'}:{BUNDLE}:ro", "-v", f"{STAGE}:/bench:ro", "--entrypoint", "/bench/runner", IMAGE,
                 input="".join(f"{n} {c} {e}\n" for n, c, e in schedule), stdout=subprocess.PIPE).stdout
finally:
    cleanup()

print("host load average:", " ".join(f"{x:.1f}" for x in os.getloadavg()))
rows, bad = [], []
for i, line in enumerate(out.splitlines()):
    run = json.loads(line)
    r = run["result"]
    if not r or r["problems"] or run["exited_early"] or len(r["response_at"]) != r["count"]:
        bad.append((run["name"], r and r["problems"][:2], run["exited_early"], r and len(r["response_at"])))
        continue
    if i < len(names):
        continue
    warm = [(b - a) / 1e6 for a, b in zip(r["sent_at"][1:], r["response_at"][1:])]
    rows.append({
        "order": i, "name": run["name"], "aws_scheme": run["endpoint"].split(":")[0], "invocations": r["count"],
        "first_next_ms": round((r["next_at"][0] - run["start"]) / 1e6, 3),
        "first_response_ms": round((r["response_at"][0] - run["start"]) / 1e6, 3),
        "warm_median_ms": round(statistics.median(warm), 3) if warm else "",
        "vm_hwm_kb": run["vm_hwm_kb"],
    })
(ROOT / "results").mkdir(exist_ok=True)
with open(ROOT / f"results/runs{TAG}.csv", "w", newline="") as f:
    w = csv.DictWriter(f, rows[0].keys() if rows else ["order"]); w.writeheader(); w.writerows(rows)

pct = lambda xs, p: statistics.quantiles(xs, n=100, method="inclusive")[p - 1]
print(f"{len(rows)} good runs, {len(bad)} bad")
for b in bad[:10]:
    print("BAD", str(b)[:300])
summary = []
for scheme, n in [(e, n) for e in ENDPOINTS for n in names]:
    mine = [r for r in rows if r["name"] == n and r["aws_scheme"] == scheme]
    cold = [r for r in mine if r["invocations"] == 1]
    warm = [r for r in mine if r["invocations"] > 1]
    if len(cold) < 2 or not warm:
        continue
    s = {"aws_scheme": scheme, "name": n, "starts": len(cold)}
    for k in ("first_next_ms", "first_response_ms"):
        xs = [r[k] for r in cold]
        s[k.replace("_ms", "_p50_ms")] = round(pct(xs, 50), 2); s[k.replace("_ms", "_p90_ms")] = round(pct(xs, 90), 2)
    s["warm_median_ms"] = round(statistics.median(r["warm_median_ms"] for r in warm), 3)
    s["rss_after_1_mb"] = round(statistics.median(r["vm_hwm_kb"] for r in cold) / 1024, 1)
    s["rss_after_201_mb"] = round(statistics.median(r["vm_hwm_kb"] for r in warm) / 1024, 1)
    summary.append(s)
if summary:
    with open(ROOT / f"results/summary{TAG}.csv", "w", newline="") as f:
        w = csv.DictWriter(f, summary[0].keys()); w.writeheader(); w.writerows(summary)
    print((ROOT / f"results/summary{TAG}.csv").read_text())
sys.exit(1 if bad else 0)
