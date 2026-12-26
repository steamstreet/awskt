# Gradle setup for a native Lambda

Requires Kotlin 2.3, Ktor 3.5 or later, and Java 17. Check for the newest `3.1.x` release. Do not use
3.0.0 (old coordinates), or 3.1.2 and 3.1.3 (they can lose writes on the JVM).

`settings.gradle.kts`:

```kotlin settings.gradle.kts
pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
        maven("https://repo.steamstreet.com") {
            content {
                includeGroup("com.steamstreet.awskt")
                includeGroup("com.steamstreet.awskt.native-lambda")
            }
        }
    }
}

dependencyResolutionManagement {
    repositories {
        mavenCentral()
        maven("https://repo.steamstreet.com") {
            content { includeGroup("com.steamstreet.awskt") }
        }
    }
}

rootProject.name = "orders"
```

`build.gradle.kts` of a Lambda module:

```kotlin build.gradle.kts
plugins {
    kotlin("multiplatform") version "2.3.21"
    kotlin("plugin.serialization") version "2.3.21"
    id("com.steamstreet.awskt.native-lambda") version "3.1.15"
}

val awskt = "3.1.15"

kotlin {
    jvmToolchain(17)

    compilerOptions {
        freeCompilerArgs.add("-Xcontext-parameters")
        optIn.add("kotlin.time.ExperimentalTime")
    }

    jvm()                       // runs the tests
    linuxArm64 {                // runs on Lambda
        binaries {
            executable { entryPoint = "com.example.orders.main" }
        }
    }

    sourceSets {
        commonMain.dependencies {
            implementation("com.steamstreet.awskt:dynamokt:$awskt")
            implementation("com.steamstreet.awskt:events:$awskt")
            implementation("com.steamstreet.awskt:lambda-dynamo-streams:$awskt")
            implementation("com.steamstreet.awskt:env:$awskt")
            implementation("com.steamstreet.awskt:logging:$awskt")
        }
        nativeMain.dependencies {
            implementation("com.steamstreet.awskt:lambda-native:$awskt")
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
        }
    }
}
```

- `-Xcontext-parameters` is required. Event and SQS handlers receive the event or record as a context
  parameter.
- Add `macosArm64()` on an Apple silicon Mac to run `commonTest` natively with
  `./gradlew macosArm64Test`. Kotlin cannot run `linuxArm64` tests on any host.
- The Lambda library modules (`lambda-sqs`, `lambda-eventbridge` and so on) bring in `lambda-native` on
  native targets. Declare it yourself only to call `nativeLambda*` directly.

## Packaging

| Task | Output |
|---|---|
| `./gradlew packageLambda` | `build/lambda/<module>.zip`, holding the release executable as `bootstrap` |
| `./gradlew packageNativeLayer` | `build/lambda/<module>-native-layer.zip`, holding `lib/libcrypt.so.1` (needs Docker) |

Kotlin/Native links against `libcrypt.so.1`, which Amazon Linux 2023 does not include
([KT-55643](https://youtrack.jetbrains.com/issue/KT-55643)). Every native function needs that layer.
Build it once and share it between functions.

`linuxArm64` executables cross-compile from macOS and from x64 Linux.
