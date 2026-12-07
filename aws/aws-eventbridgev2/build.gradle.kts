plugins {
    id("steamstreet-common.multiplatform-library-conventions")
}

description = "A hand-written client for EventBridge's v2 event bus (eventsv2) for Kotlin Multiplatform."

kotlin {
    explicitApi()

    jvm()
    linuxX64()
    linuxArm64()
    macosArm64()

    sourceSets {
        commonMain {
            dependencies {
                api(project(":aws:aws-core"))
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
    }
}

publishing {
    publications {
        withType<MavenPublication> {
            pom {
                description.set(
                    "A hand-written client for EventBridge's v2 event bus (eventsv2) for Kotlin Multiplatform.",
                )
            }
        }
    }
}
