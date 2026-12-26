# Native client size and local startup

Compares three ways to write the same `linuxArm64` Lambda: awskt's native clients, the AWS SDK for
Kotlin's native build, and the AWS SDK for Rust. Measured on 26 December 2026.

**All timings are local. They are not Lambda cold starts.** They come from processes started in the
Lambda base image on an Apple M2 Max, with a warm page cache. A real cold start also downloads and
unpacks the package, on a slower CPU.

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

- **The deployment packages are about the same size.** With three services the raw zips differ by
  0.1%. Stripped, the SDK's zips are smaller than awskt's in every pairing.
- **awskt's clients add very little.** DynamoDB adds 109 KB raw to the runtime, and all three
  services add 235 KB. The SDK's add 5.3 MB and 7.0 MB.
- **awskt's fixed base is larger.** Its runtime alone is 3.9 MB bigger than the SDK's loop. It links
  Ktor's Curl engine, which carries libcurl and OpenSSL.

## Local startup

Medians, with the 90th percentile in brackets, from [results/summary.csv](results/summary.csv). There
were 60 fresh starts per binary and mode, in random order. The AWS calls went over verified HTTPS.

| Binary | Start to first poll, ms | Start to first response, ms | Warm call, ms | Peak memory, 1 call, MiB | Peak memory, 201 calls, MiB |
|---|--:|--:|--:|--:|--:|
| awskt, runtime only | 4.3 (4.7) | 5.7 (6.4) | 0.21 | 22.8 | 33.0 |
| awskt, DynamoDB | 4.2 (4.8) | 12.3 (13.7) | 0.58 | 32.0 | 43.7 |
| awskt, three services | 4.2 (4.8) | 22.3 (24.5) | 1.27 | 41.3 | 54.9 |
| SDK, runtime only | 42.4 (44.8) | 43.0 (45.4) | 0.19 | 25.1 | 42.1 |
| SDK, DynamoDB | 42.5 (44.6) | 53.3 (56.5) | 0.90 | 36.0 | 63.5 |
| SDK, three services | 42.6 (44.9) | 72.5 (77.0) | 2.47 | 44.1 | 84.1 |
| Rust, DynamoDB, cargo defaults | 1.0 (1.2) | 34.5 (35.8) | 0.23 | 11.8 | 11.8 |
| Rust, DynamoDB, size-tuned | 1.0 (1.2) | 35.5 (36.7) | 0.26 | 6.4 | 6.4 |

Over plain HTTP, the medians to the first response were 6.7 ms (awskt), 52.4 ms (SDK), 7.1 ms (Rust)
and 7.3 ms (Rust, size-tuned) with DynamoDB, and 8.3 ms (awskt) and 69.6 ms (SDK) with three services.

- **awskt starts faster than the SDK:** 41 ms sooner to the first response with DynamoDB, and 50 ms
  sooner with three services.
- **Rust uses the least memory and has the fastest warm calls.** Its first HTTPS response is slower
  than awskt's here. Its first plain HTTP response is not, so the difference is in TLS setup.
- Part of the SDK's 42 ms is loading the image's CA bundle, which its engine does when it is created.
  With a bundle of one certificate it took 32 ms. The rest was not profiled.

A second run in a different order gave medians within a few percent
([results/summary-repeat.csv](results/summary-repeat.csv)).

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
- Library versions are what each side resolves: the awskt binaries get kotlinx-coroutines 1.10.2 and
  the SDK ones 1.11.0.
- Every client is created on the first invocation. A real function might create them
  during init instead.
- The mock's loopback route has delayed ACKs off. With Linux's default, the SDK waits about 40 ms at
  several points over HTTPS: its three-service warm call took about 50 ms instead of 2.5 ms. That
  depends on the server's network stack, so the tables leave it out.
  [results/summary-delayed-ack.csv](results/summary-delayed-ack.csv) has those numbers.
- The process gets one CPU of an M2 Max. The Mac was in normal use, so its other work adds some noise.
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

Host: Apple M2 Max, 12 cores, 32 GB, macOS 26.7, Docker 29.8.2 under OrbStack. Lambda image:
`public.ecr.aws/lambda/provided@sha256:a1413faebf7e769ee4f70e8dbb1ba45a2902add1362b230086bb3b1a6d2821fb`.

## Running it

It needs macOS or Linux with a JDK 17, Python 3 and Docker, and about 8 GB of disk. Nothing uses an
AWS account, and Gradle's and Kotlin/Native's caches stay in `build/`.

```bash
scripts/publish-awskt.sh   # awskt's klibs, into build/awskt-repo
scripts/build-kotlin.sh    # the six Kotlin binaries
scripts/build-rust.sh      # the two Rust binaries, in a container
scripts/stage.sh           # sizes
scripts/measure.py 60 5    # startup, latency and memory
```

`BENCH_REPEAT=<label>`, `BENCH_SMALL_CA=1` and `BENCH_DELAYED_ACK=1` run the variants above.
