import org.gradle.kotlin.dsl.support.serviceOf
import org.gradle.tooling.events.FinishEvent
import org.gradle.tooling.events.OperationCompletionListener
import org.gradle.tooling.events.task.TaskFinishEvent
import org.gradle.build.event.BuildEventsListenerRegistry
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension

// The one Kotlin compiler for every binary. AWS SDK for Kotlin 1.10.1 publishes klibs with ABI
// 2.5.0, which no older compiler can read. awskt's klibs are built by awskt's own compiler, as its
// releases are, and compiled to machine code by this one.
plugins {
    kotlin("multiplatform") version "2.5.0" apply false
}

val awsktVersion = providers.gradleProperty("awskt.version").getOrElse("bench")
val sdkVersion = "1.10.1"
val smithyVersion = "1.8.0" // The one SDK 1.10.1 depends on.

subprojects {
    apply(plugin = "org.jetbrains.kotlin.multiplatform")
    val isBinary = name != "common" && name != "sdk-loop"
    extensions.configure<KotlinMultiplatformExtension> {
        linuxArm64 {
            // Compiler defaults for a release executable. No size options on any side.
            if (isBinary) binaries.executable(listOf(RELEASE)) { entryPoint = "bench.main" }
        }
        sourceSets.getByName("commonMain").dependencies {
            val module = this@subprojects.name
            when {
                module == "common" -> implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
                else -> implementation(project(":common"))
            }
            // Each side has its own Runtime API loop: see sdk-loop/src/nativeMain/kotlin/SdkLambda.kt.
            when {
                module == "sdk-loop" -> {
                    api("aws.smithy.kotlin:http-client-engine-default:$smithyVersion")
                    api("aws.smithy.kotlin:http-client:$smithyVersion")
                }
                module.startsWith("sdk-") -> implementation(project(":sdk-loop"))
                module != "common" -> implementation("com.steamstreet.awskt:lambda-native:$awsktVersion")
            }
            when (module) {
                "awskt-dynamodb" -> implementation("com.steamstreet.awskt:aws-dynamodb:$awsktVersion")
                "awskt-three" -> {
                    implementation("com.steamstreet.awskt:aws-dynamodb:$awsktVersion")
                    implementation("com.steamstreet.awskt:aws-s3:$awsktVersion")
                    implementation("com.steamstreet.awskt:aws-eventbridge:$awsktVersion")
                }
                "sdk-dynamodb" -> implementation("aws.sdk.kotlin:dynamodb:$sdkVersion")
                "sdk-three" -> {
                    implementation("aws.sdk.kotlin:dynamodb:$sdkVersion")
                    implementation("aws.sdk.kotlin:s3:$sdkVersion")
                    implementation("aws.sdk.kotlin:eventbridge:$sdkVersion")
                }
            }
        }
    }
}

// Appends every link task's duration to build/link-times.csv.
abstract class LinkTimes : BuildService<LinkTimes.Params>, OperationCompletionListener {
    interface Params : BuildServiceParameters { val file: RegularFileProperty }
    override fun onFinish(event: FinishEvent) {
        if (event !is TaskFinishEvent || "linkRelease" !in event.descriptor.taskPath) return
        val seconds = (event.result.endTime - event.result.startTime) / 1000.0
        parameters.file.get().asFile.apply { parentFile.mkdirs() }
            .appendText("${event.descriptor.taskPath},$seconds,${event.result::class.simpleName}\n")
    }
}
val linkTimes = gradle.sharedServices.registerIfAbsent("linkTimes", LinkTimes::class) {
    parameters.file.set(layout.buildDirectory.file("link-times.csv"))
}
serviceOf<BuildEventsListenerRegistry>().onTaskCompletion(linkTimes)
