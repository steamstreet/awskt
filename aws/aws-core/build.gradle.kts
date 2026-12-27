plugins {
    id("steamstreet-common.multiplatform-library-conventions")
}

description = "Signed AWS transport: credentials, endpoints, retries, error mapping."

kotlin {
    explicitApi()

    jvm()
    linuxX64()
    linuxArm64()
    macosArm64()

    sourceSets {
        commonMain {
            dependencies {
                api(project(":aws:aws-signing"))
                api(libs.ktor.client.core)
                implementation(libs.kotlin.serialization.json)
                implementation(libs.kotlin.coroutines.core)
            }
        }

        commonTest {
            dependencies {
                implementation(kotlin("test"))
                implementation(libs.ktor.client.mock)
                implementation(libs.kotlin.coroutines.test)
            }
        }

        // OkHttp rather than CIO on the JVM: CIO opens and closes a socket per request, which
        // exhausts ephemeral ports under load. awsHttpClient's JVM actual records the comparison.
        jvmMain {
            dependencies {
                implementation(libs.ktor.client.okhttp)
            }
        }

        // awskt's own engine on Linux, because Ktor's Curl engine links libcurl, nghttp2 and OpenSSL
        // into every executable, which was most of a native Lambda. It must not come back as a
        // dependency here, even unused: it registers itself, so the linker keeps all of it.
        linuxMain {
            dependencies {
                implementation(projects.linuxHttp)
            }
        }

        // Curl on macOS, which has no system OpenSSL to load and is only for development. CIO has no
        // TLS on native.
        macosMain {
            dependencies {
                implementation(libs.ktor.client.curl)
            }
        }
    }
}

publishing {
    publications {
        withType<MavenPublication> {
            pom {
                description.set("Signed AWS transport for Kotlin Multiplatform.")
            }
        }
    }
}
