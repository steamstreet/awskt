# Native client size and local startup

Compares ways to write the same arm64 Lambda: awskt's native clients, the AWS SDK for Kotlin's native
build, the AWS SDK for Rust, and awskt and the AWS SDK for Kotlin on the JVM. Measured on
26 December 2026, at awskt 22d1858 (3.1.15 plus one commit).

**These results predate later changes to awskt.**
[#36](https://github.com/steamstreet/awskt/pull/36) replaced Curl on Linux with a much smaller engine,
[#37](https://github.com/steamstreet/awskt/pull/37) added build settings that use less memory and drop
the libcrypt layer, and [#38](https://github.com/steamstreet/awskt/pull/38) removed the wait from the JVM
connection check. The awskt sizes, memory, native startup and JVM warm calls below don't describe
current releases. The benchmark has not been rerun since. #37 has timings from real Lambdas.

**All timings are local. They are not Lambda cold starts.** They come from processes started in the
Lambda base images on an Apple M2 Max, with a warm page cache. A real cold start also downloads and
unpacks the package, on a slower CPU. SnapStart was not measured.

Each function takes `{"id": "..."}`, reads one DynamoDB item and returns one attribute as JSON. The
"three" functions also read an S3 object and put an EventBridge event. The "runtime only" functions
have the Runtime API loop and the JSON handling, with no AWS client.

## Size

Bytes, from [results/sizes.csv](results/sizes.csv). The zips hold one file named `bootstrap`.

| Binary | Raw | Stripped | zip -9, raw | zip -9, stripped | Layer needed |
|---|--:|--:|--:|--:|--:|
| awskt, runtime only | 12,865,960 | 10,096,336 | 4,922,431 | 4,377,672 | 19,927 |
| awskt, DynamoDB | 12,974,968 | 10,163,360 | 4,952,964 | 4,400,874 | 19,927 |
| awskt, three services | 13,100,704 | 10,245,696 | 4,987,164 | 4,428,944 | 19,927 |
| SDK, runtime only | 8,948,840 | 6,807,400 | 3,165,870 | 2,763,201 | 19,927 |
| SDK, DynamoDB | 14,202,648 | 10,012,080 | 4,521,806 | 3,846,551 | 19,927 |
| SDK, three services | 15,998,776 | 11,186,208 | 4,990,525 | 4,233,546 | 19,927 |
| Rust, DynamoDB, cargo defaults | 20,862,016 | 12,252,624 | 6,353,781 | 4,899,293 | none |
| Rust, DynamoDB, size-tuned | 4,618,832 | 4,618,832 | 2,182,114 | 2,182,114 | none |

The JVM packages are the usual zip of classes and jars, from
[results/sizes-jvm.csv](results/sizes-jvm.csv). They leave out the JDK, which Lambda supplies.

| JVM package | Unpacked | zip -9 | Jars |
|---|--:|--:|--:|
| awskt JVM, DynamoDB | 9,317,847 | 8,631,633 | 37 |
| awskt JVM, three services | 9,463,443 | 8,763,381 | 39 |
| SDK JVM, DynamoDB | 13,880,251 | 12,440,155 | 41 |
| SDK JVM, three services | 20,967,986 | 18,532,425 | 44 |

- **The native deployment packages are about the same size.** With three services the raw zips differ by
  0.1%. Stripped, the SDK's zips are smaller than awskt's in every pairing.
- **awskt's clients add very little.** DynamoDB adds 109 KB raw to the runtime, and all three
  services add 235 KB. The SDK's add 5.3 MB and 7.0 MB.
- **awskt's fixed base is larger.** Its runtime alone is 3.9 MB bigger than the SDK's loop. It links
  Ktor's Curl engine, which carries libcurl and OpenSSL.

## Local startup

Medians, with the 90th percentile in brackets. The AWS calls went over verified HTTPS, and every
client is created on the first call. All builds took turns in one random order.

### One core

50 fresh starts per build, from [results/summary-one-core.csv](results/summary-one-core.csv). The
"after 2,000" column is the median of the last 50 calls of three runs of 2,001 calls.

| Build | Start to first poll, ms | Start to first response, ms | Warm call, ms | Warm call after 2,000, ms | Peak memory, 1 call, MiB | Peak memory, 201 calls, MiB |
|---|--:|--:|--:|--:|--:|--:|
| awskt native, runtime only | 2.9 (4.4) | 4.1 (5.8) | 0.20 | 0.20 | 22.6 | 33.0 |
| awskt native, DynamoDB | 2.9 (3.8) | 13.1 (15.8) | 0.56 | 0.55 | 30.7 | 42.4 |
| awskt native, three services | 2.8 (4.8) | 27.3 (32.4) | 1.20 | 1.23 | 39.6 | 55.0 |
| SDK native, runtime only | 41.7 (44.6) | 42.3 (45.4) | 0.17 | 0.18 | 25.0 | 41.1 |
| SDK native, DynamoDB | 41.4 (44.1) | 52.7 (56.5) | 0.96 | 1.17 | 36.0 | 63.9 |
| SDK native, three services | 41.4 (45.3) | 72.5 (77.2) | 2.31 | 3.43 | 43.7 | 82.6 |
| Rust, DynamoDB, cargo defaults | 1.6 (3.0) | 33.4 (36.2) | 0.23 | 0.21 | 11.8 | 11.8 |
| Rust, DynamoDB, size-tuned | 1.5 (2.4) | 34.7 (36.1) | 0.25 | 0.20 | 6.4 | 6.5 |
| awskt JVM, DynamoDB | 78.2 (85.7) | 794 (839) | 3.92 | 2.90 | 120 | 146 |
| awskt JVM, three services | 80.9 (86.0) | 850 (917) | 9.71 | 8.82 | 124 | 159 |
| SDK JVM, DynamoDB | 82.5 (88.5) | 880 (930) | 3.53 | 0.48 | 131 | 159 |
| SDK JVM, three services | 84.3 (91.0) | 1033 (1103) | 7.95 | 0.87 | 150 | 181 |

Over plain HTTP, the native medians to the first response were 5.3 ms (awskt), 53.2 ms (SDK),
5.4 ms (Rust) and 5.6 ms (Rust, size-tuned) with DynamoDB, and 6.9 ms (awskt) and 71.4 ms (SDK) with
three services ([results/summary-http.csv](results/summary-http.csv)).

### 1.0 CPU, as a quota over two cores

25 fresh starts per build, from [results/summary-cpus-1.0.csv](results/summary-cpus-1.0.csv). The Mac
was busier during this run than during the others, which shows in the 90th percentiles.

| Build | Start to first poll, ms | Start to first response, ms | Warm call, ms | Peak memory, 1 call, MiB | Peak memory, 201 calls, MiB |
|---|--:|--:|--:|--:|--:|
| awskt native, DynamoDB | 3.4 (6.4) | 15.9 (25.1) | 0.71 | 29.9 | 44.1 |
| SDK native, DynamoDB | 47.2 (67.0) | 61.7 (87.8) | 0.97 | 33.4 | 63.5 |
| Rust, DynamoDB, size-tuned | 1.8 (4.4) | 39.5 (57.0) | 0.27 | 6.4 | 6.3 |
| awskt JVM, DynamoDB | 90.1 (133) | 1035 (1495) | 3.95 | 119 | 147 |
| SDK JVM, DynamoDB | 90.2 (161) | 1019 (1754) | 2.36 | 131 | 158 |

### 0.3 CPU, as a quota over two cores

25 fresh starts per build, from [results/summary-cpus-0.3.csv](results/summary-cpus-0.3.csv).

| Build | Start to first poll, ms | Start to first response, ms | Warm call, ms | Peak memory, 1 call, MiB | Peak memory, 201 calls, MiB |
|---|--:|--:|--:|--:|--:|
| awskt native, DynamoDB | 3.1 (4.7) | 14.9 (18.8) | 0.56 | 29.9 | 40.6 |
| SDK native, DynamoDB | 68.1 (109) | 93.1 (129) | 0.72 | 34.1 | 63.6 |
| Rust, DynamoDB, size-tuned | 1.4 (2.8) | 37.4 (75.0) | 0.25 | 6.3 | 6.5 |
| awskt JVM, DynamoDB | 194 (255) | 2862 (3016) | 3.63 | 120 | 151 |
| SDK JVM, DynamoDB | 223 (289) | 3183 (3393) | 2.49 | 131 | 158 |

The quota is refilled every 100 ms, and each start begins with a full 30 ms of CPU time. awskt native
and Rust mostly finish their first response within that, so their figures here are close to
unthrottled. Do not read this table as Lambda at 512 MB.

### What it shows

- **Native starts far sooner than the JVM:** awskt's first DynamoDB response took 13 ms native and
  794 ms on the JVM, on one core. It also uses less than a third of the JVM's memory.
- **A warm JVM catches up.** After 2,000 calls the SDK on the JVM answers in 0.48 ms with DynamoDB and
  0.87 ms with three services, against 0.55 ms and 1.23 ms for awskt native.
- **On the JVM, awskt's warm calls are slower than the SDK's:** 2.90 ms against 0.48 ms with DynamoDB
  after 2,000 calls. awskt's `StaleConnectionGuard` probes each reused connection with a 1 ms read
  timeout. That timeout took about 3 ms when timed alone in this image, which would explain the gap,
  but the calls themselves were not profiled. It may be shorter on Lambda.
- **awskt native starts faster than the SDK's native build:** 40 ms sooner with DynamoDB, 45 ms sooner
  with three services.
- **Rust uses the least memory and has the fastest warm calls.** Its first HTTPS response is slower
  than awskt's here. Its first plain HTTP response is level, so the difference is in TLS setup, which
  was not profiled.
- Part of the SDK's 42 ms to the first poll is loading the image's CA bundle, which its native engine
  does when it is created. With a bundle of one certificate it took 31 ms. The rest was not profiled.

## The SDK does not link alongside awskt's runtime

The plan was one runtime loop for every Kotlin binary. The SDK binaries fail to link with it:

```
ld.lld: error: duplicate symbol: X509_STORE_load_locations
```

Ktor's Curl engine has a static OpenSSL, and the SDK's CRT library has its own static libcrypto that
defines the same names. The full output is in
[results/sdk-with-awskt-loop-link-error.txt](results/sdk-with-awskt-loop-link-error.txt). So
`linuxArm64` code cannot use both in one binary with these versions.

The SDK binaries use `sdk-loop` instead, a small loop on the SDK's own default HTTP engine.

## Fairness

- `sdk-loop` does less than awskt's runtime: no structured logging, invocation context or delivery
  retry. That favours the SDK, in size at least.
- The SDK clients use the documented `fromEnvironment()`, which includes its full credential chain.
  awskt's default reads credentials from environment variables only.
- Every Kotlin binary is compiled to machine code by Kotlin 2.5.0, which the SDK's klibs require.
  awskt's klibs are first built by awskt's own Kotlin 2.3.21, as its releases are.
- The Kotlin builds use release defaults, with no size options. The size-tuned Rust build is the only
  tuned one, so compare the Kotlin builds with Rust's cargo defaults first.
- Library versions are what each side resolves. All the Kotlin builds get kotlinx-coroutines 1.11.0.
  On the JVM, awskt gets OkHttp 5.3.2 and the SDK gets 5.5.1.
- The JVM builds run in Lambda's own Java image with its runtime client and JVM flags, compiled by the
  same Kotlin 2.5.0 for Java 17. Nothing was shrunk with ProGuard or R8, and there was no SnapStart,
  class data archive or priming.
- Every client is created on the first invocation. A real function might create them
  during init instead.
- The mock's loopback route has delayed ACKs off. With Linux's default, the SDK waits about 40 ms at
  several points over HTTPS: its native three-service warm call took 44 ms instead of 2.3 ms. That
  depends on the server's network stack, so the tables leave it out.
  [results/summary-delayed-ack.csv](results/summary-delayed-ack.csv) has those numbers.
- The Mac was in normal use, so its other work adds some noise.
- Two other virtual CPUs are kept busy during every run. Without that, macOS slowed the processor when
  a quota left it mostly idle, and fixed work at 0.3 CPU took about three times the CPU time.
- The SDK's documentation says its `linuxArm64` target is compiled but not run in its CI.

## Link times

One clean release link each, one at a time, in seconds, after the sources were compiled.

| | Runtime only | DynamoDB | Three services |
|---|--:|--:|--:|
| awskt | 23.2 | 26.3 | 25.3 |
| SDK | 23.5 | 45.3 | 55.3 |

## Versions

awskt at 22d1858 (3.1.15 plus one commit), Ktor 3.5.2, AWS SDK for Kotlin 1.10.1 with smithy-kotlin
1.8.0 and aws-crt-kotlin 0.15.0, Kotlin 2.5.0, Gradle 8.14.3 on Corretto 17.0.10. Rust 1.98.0 with
aws-sdk-dynamodb 1.145.0, aws-config 1.15.0 and lambda_runtime 1.5.1. GNU strip 2.40 and Info-ZIP 3.0.

Host: Apple M2 Max, 12 cores, 32 GB, macOS 26.7, Docker 29.8.2 under OrbStack. Native image:
`public.ecr.aws/lambda/provided@sha256:a1413faebf7e769ee4f70e8dbb1ba45a2902add1362b230086bb3b1a6d2821fb`.
Java image: `public.ecr.aws/lambda/java:25@sha256:024102c5f0913df8eb790d93e29af8287f3ad3676c31667df6a513e9fc3c73ef`,
with Corretto 25.0.5 and runtime interface client 2.12.2.

## Running it

It needs macOS or Linux with a JDK 17, Python 3 and Docker, and about 8 GB of disk. Nothing uses an
AWS account, and Gradle's and Kotlin/Native's caches stay in `build/`.

These scripts build awskt from this checkout, so a run now measures current awskt, not the tables above.
To repeat those, check out commit 12b6ff8. Since #36, the Kotlin build scripts have been run but the
measurements have not. These builds don't apply the settings from #37, so they still need the libcrypt
layer.

```bash
scripts/publish-awskt.sh   # awskt's klibs and jars, into build/awskt-repo
scripts/build-kotlin.sh    # the six native Kotlin binaries
scripts/build-jvm.sh       # the four JVM functions
scripts/build-rust.sh      # the two Rust binaries, in a container
scripts/stage.sh           # sizes
scripts/measure-all.sh     # startup, latency and memory, about 20 minutes
```

`scripts/measure.py --help` lists the options for a single run.
