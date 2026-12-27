#!/usr/bin/env python3
"""Measures local startup, latency and memory of the functions in build/stage. Local, not Lambda.

Native functions run in Lambda's provided:al2023 image and JVM ones in its java:25 image, taking
turns in one random order against one mock.
"""
import argparse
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
IMAGES = {"native": "public.ecr.aws/lambda/provided:al2023", "jvm": "public.ecr.aws/lambda/java:25"}
NET = "awskt-bench"
MOCK_IMAGE = "awskt-bench-mock"
ENDPOINTS = {"http": "http://127.0.0.1:9000", "https": "https://aws.bench:9443"}  # A name with one IPv4 address.

a = argparse.ArgumentParser()
a.add_argument("--tag", required=True, help="writes results/runs-<tag>.csv and results/summary-<tag>.csv")
a.add_argument("--only", default="", help="comma-separated names; every staged function by default")
a.add_argument("--starts", type=int, default=60, help="fresh starts of one invocation")
a.add_argument("--warm", type=int, nargs="*", default=[201] * 5, help="invocations of each longer run")
a.add_argument("--schemes", default="https", help="http, https or both, comma-separated: how AWS is called")
a.add_argument("--cpus", help="a CPU quota over two cores, as docker's --cpus; one whole core by default")
a.add_argument("--delayed-ack", action="store_true", help="keep Linux's delayed ACKs")
a.add_argument("--small-ca", action="store_true", help="native only: a CA bundle of one certificate")
o = a.parse_args()

names = sorted({p.parent.name for g in ("*/bootstrap", "*/package") for p in STAGE.glob(g)})
if o.only:
    names = [n for n in names if n in o.only.split(",")]
kind = lambda n: "jvm" if n.startswith("jvm-") else "native"
kinds = sorted({kind(n) for n in names})


def docker(*args, **kw):
    return subprocess.run(["docker", *args], check=True, text=True, **kw)


def cleanup():
    subprocess.run(["docker", "rm", "-f", *[f"{NET}-{x}" for x in ("native", "jvm", "spin", "mock")]], capture_output=True)


docker("run", "--rm", "--platform", "linux/arm64", "-v", f"{ROOT}:/b", "rust:1-bookworm",
       "gcc", "-O2", "-static", "-Wall", "-o", "/b/build/stage/runner", "/b/harness/runner.c")

# A throwaway CA, trusted by adding it to copies of the images' own trust stores. Made once and
# reused. Delete build/tls to make a new one.
TLS = ROOT / "build/tls"
BUNDLE = "/etc/pki/ca-trust/extracted/pem/tls-ca-bundle.pem"
CACERTS = "/etc/pki/ca-trust/extracted/java/cacerts"  # Lambda's runtime client uses this, not the JDK's own.
if not (TLS / "cacerts").exists():
    TLS.mkdir(parents=True, exist_ok=True)
    docker("run", "--rm", "--platform", "linux/arm64", "-v", f"{TLS}:/t", "-w", "/t", "rust:1-bookworm", "sh", "-ec", """
      openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:P-256 -nodes -days 365 -subj /CN=bench-ca -keyout ca.key -out ca.pem
      openssl req -newkey ec -pkeyopt ec_paramgen_curve:P-256 -nodes -subj /CN=aws.bench -keyout server.key -out server.csr
      printf 'subjectAltName=DNS:aws.bench\nbasicConstraints=CA:FALSE\nextendedKeyUsage=serverAuth\n' > ext
      openssl x509 -req -in server.csr -CA ca.pem -CAkey ca.key -CAcreateserial -days 365 -extfile ext -out server.pem
      chmod 644 *""", capture_output=True)
    docker("run", "--rm", "--platform", "linux/arm64", "-v", f"{TLS}:/t", "--entrypoint", "sh", IMAGES["native"], "-ec",
           f"cat {BUNDLE} /t/ca.pem > /t/bundle.pem; cp /t/ca.pem /t/bundle-small.pem")
    docker("run", "--rm", "--platform", "linux/arm64", "-v", f"{TLS}:/t", "--entrypoint", "sh", IMAGES["jvm"], "-ec",
           f"cp {CACERTS} /t/new; chmod 644 /t/new; "
           "keytool -importcert -noprompt -alias bench -file /t/ca.pem -keystore /t/new -storepass changeit; mv /t/new /t/cacerts",
           capture_output=True)
mounts = {"native": f"{TLS / ('bundle-small.pem' if o.small_ca else 'bundle.pem')}:{BUNDLE}:ro",
          "jvm": f"{TLS / 'cacerts'}:{CACERTS}:ro"}

env = {
    "AWS_LAMBDA_RUNTIME_API": "127.0.0.1:9000", "AWS_LAMBDA_FUNCTION_NAME": "bench",
    "AWS_LAMBDA_FUNCTION_MEMORY_SIZE": "1769", "AWS_LAMBDA_FUNCTION_VERSION": "$LATEST",
    "AWS_LAMBDA_LOG_GROUP_NAME": "bench", "AWS_LAMBDA_LOG_STREAM_NAME": "bench",
    "AWS_REGION": "us-west-2", "AWS_DEFAULT_REGION": "us-west-2",
    "AWS_ACCESS_KEY_ID": "AKIDEXAMPLE", "AWS_SECRET_ACCESS_KEY": "dummy", "AWS_SESSION_TOKEN": "dummy",
}
extra = {
    # Lambda's own order for provided.al2023 puts /opt/lib, where the layer lands, on this path.
    "native": {"LD_LIBRARY_PATH": "/bench/layer/lib:/lib64:/usr/lib64"},
    "jvm": {"_HANDLER": "bench.Handler"},
}

docker("build", "-q", "--platform", "linux/arm64", "-t", MOCK_IMAGE, str(ROOT / "harness"), stdout=subprocess.DEVNULL)
cleanup()
runs = []
try:
    docker("run", "-d", "--name", f"{NET}-mock", "--cap-add", "NET_ADMIN", "--add-host", "aws.bench:127.0.0.1", "--cpuset-cpus", "4-7",
           "-v", f"{ROOT / 'harness'}:/h:ro", "-v", f"{TLS}:/tls:ro", MOCK_IMAGE,
           "python", "/h/mock.py", "9000", "9443", "/tls/server.pem", "/tls/server.key", stdout=subprocess.DEVNULL)

    # One discarded start each, so every function is in the page cache. Then the counted runs, in a
    # random order so that drift on the host spreads over all of them.
    schedule = [(n, c, ENDPOINTS[e]) for n in names for e in o.schemes.split(",") for c in [1] * o.starts + o.warm]
    random.seed(f"20261226{o.tag}")
    random.shuffle(schedule)
    schedule = [(n, 1, ENDPOINTS["https"]) for n in names] + schedule

    subprocess.run("until docker exec %s-mock python -c 'import socket;socket.create_connection((\"localhost\",9000))' 2>/dev/null; do sleep 0.2; done" % NET, shell=True, check=True)
    # Linux delays a lone ACK by 40 ms. A client that leaves Nagle's algorithm on and writes a request
    # in two parts then waits for it, and how long depends on the server, not on the client's own work.
    if not o.delayed_ack:
        for net in ("127.0.0.0/8", "127.0.0.1"):
            docker("exec", f"{NET}-mock", "ip", "route", "replace", "local", net, "dev", "lo",
                   "table", "local", "proto", "kernel", "scope", "host", "src", "127.0.0.1", "quickack", "1")

    # Keeps two other virtual CPUs busy. Without it, macOS slows the processor when a quota leaves it
    # mostly idle: at 0.3 CPU, fixed work took about three times the CPU time it should. The spinner
    # must not share the functions' CPUs, even at idle priority, or each wake-up waits for a 1 ms tick.
    docker("run", "-d", "--name", f"{NET}-spin", "rust:1-bookworm", "sh", "-c",
           'for c in 0 1; do taskset -c $c sh -c "while :; do :; done" & done; wait', stdout=subprocess.DEVNULL)

    # The containers share the mock's network namespace, because awskt's S3 client refuses plain HTTP
    # to anything but loopback. Only one function runs at a time.
    cpu = ["--cpuset-cpus", "2,3", "--cpus", o.cpus] if o.cpus else ["--cpuset-cpus", "2"]
    runners = {}
    for k in kinds:
        flags = [x for key, v in {**env, **extra[k]}.items() for x in ("-e", f"{key}={v}")]
        runners[k] = subprocess.Popen(
            ["docker", "run", "--rm", "-i", "--name", f"{NET}-{k}", "--platform", "linux/arm64", *cpu,
             "--network", f"container:{NET}-mock", *flags, "-v", mounts[k], "-v", f"{STAGE}:/bench:ro",
             "--entrypoint", "/bench/runner", IMAGES[k]],
            stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True, bufsize=1)
    for n, c, e in schedule:
        r = runners[kind(n)]
        r.stdin.write(f"{n} {c} {e}\n")
        r.stdin.flush()
        line = r.stdout.readline()
        if not line:
            sys.exit(f"the {kind(n)} runner stopped at {n}")
        runs.append(json.loads(line))
    for r in runners.values():
        r.stdin.close()
        r.wait()
finally:
    cleanup()

print("host load average:", " ".join(f"{x:.1f}" for x in os.getloadavg()))
for n in names:
    if kind(n) == "jvm":
        print("JVM command:", next(r["command"] for r in runs if r["name"] == n)[:600])
        break
rows, bad = [], []
for i, run in enumerate(runs):
    r = run["result"]
    if not r or r["problems"] or run["exited_early"] or len(r["response_at"]) != r["count"]:
        bad.append((i, run["name"], r and r["problems"][:2], run["exited_early"], r and len(r["response_at"])))
        continue
    if i < len(names):
        continue
    warm = [(y - x) / 1e6 for x, y in zip(r["sent_at"][1:], r["response_at"][1:])]
    rows.append({
        "order": i, "name": run["name"], "aws_scheme": run["endpoint"].split(":")[0], "invocations": r["count"],
        "first_next_ms": round((r["next_at"][0] - run["start"]) / 1e6, 3),
        "first_response_ms": round((r["response_at"][0] - run["start"]) / 1e6, 3),
        "warm_median_ms": round(statistics.median(warm[:200]), 3) if warm else "",
        "last_50_median_ms": round(statistics.median(warm[-50:]), 3) if len(warm) >= 2000 else "",
        "vm_hwm_kb": run["vm_hwm_kb"],
    })


def write(kind_, table):
    with open(ROOT / f"results/{kind_}-{o.tag}.csv", "w", newline="") as f:
        w = csv.DictWriter(f, table[0].keys(), lineterminator="\n")
        w.writeheader()
        w.writerows(table)


print(f"{len(rows)} good runs, {len(bad)} bad")
for b in bad[:10]:
    print("BAD", str(b)[:700])
if rows:
    write("runs", rows)
pct = lambda xs, p: statistics.quantiles(xs, n=100, method="inclusive")[p - 1]
summary = []
for scheme in o.schemes.split(","):
    for n in names:
        mine = [r for r in rows if r["name"] == n and r["aws_scheme"] == scheme]
        cold = [r for r in mine if r["invocations"] == 1]
        w201 = [r for r in mine if r["invocations"] == 201]
        long = [r for r in mine if r["last_50_median_ms"] != ""]
        if len(cold) < 2:
            continue
        s = {"aws_scheme": scheme, "name": n, "starts": len(cold)}
        for k in ("first_next", "first_response"):
            xs = [r[f"{k}_ms"] for r in cold]
            s[f"{k}_p50_ms"], s[f"{k}_p90_ms"] = round(pct(xs, 50), 2), round(pct(xs, 90), 2)
        med = lambda rs, k, d=1, nd=3: round(statistics.median(r[k] for r in rs) / d, nd) if rs else ""
        s["warm_median_ms"] = med(w201, "warm_median_ms")
        s["last_50_of_2000_median_ms"] = med(long, "last_50_median_ms")
        s["rss_after_1_mb"] = med(cold, "vm_hwm_kb", 1024, 1)
        s["rss_after_201_mb"] = med(w201, "vm_hwm_kb", 1024, 1)
        summary.append(s)
if summary:
    write("summary", summary)
    print((ROOT / f"results/summary-{o.tag}.csv").read_text())
sys.exit(1 if bad else 0)
