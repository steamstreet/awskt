plugins {
    id("steamstreet-common.multiplatform-library-conventions")
}

description = "A small Ktor client engine for Kotlin/Native on Linux, using the system's OpenSSL."

// Linux only. macOS has no system OpenSSL to load, so awskt keeps Ktor's Curl engine there.
kotlin {
    explicitApi()

    linuxX64()
    linuxArm64()

    sourceSets {
        linuxMain {
            dependencies {
                api(libs.ktor.client.core)
                implementation(libs.kotlin.coroutines.core)
            }
        }
        linuxTest {
            dependencies {
                implementation(kotlin("test"))
            }
        }
    }
}
