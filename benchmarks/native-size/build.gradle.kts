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
    kotlin("jvm") version "2.5.0" apply false
}

val awsktVersion = providers.gradleProperty("awskt.version").getOrElse("bench")
val sdkVersion = "1.10.1"
val smithyVersion = "1.8.0" // The one SDK 1.10.1 depends on.

// The services each side's functions depend on, native and JVM alike.
fun clients(module: String): List<String> {
    val services = if (module.endsWith("-three")) listOf("dynamodb", "s3", "eventbridge") else listOf("dynamodb")
    return when {
        "awskt-" in module -> services.map { "com.steamstreet.awskt:aws-$it:$awsktVersion" }
        module.endsWith("sdk-dynamodb") || module.endsWith("sdk-three") -> services.map { "aws.sdk.kotlin:$it:$sdkVersion" }
        else -> emptyList()
    }
}

// The JVM functions: an ordinary Lambda package, with the classes at its root and the jars in lib/.
configure(subprojects.filter { it.name.startsWith("jvm-") }) {
    apply(plugin = "org.jetbrains.kotlin.jvm")
    extensions.configure<org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension> { jvmToolchain(17) }
    dependencies {
        "implementation"("com.amazonaws:aws-lambda-java-core:1.2.0") // awskt's own version.
        "implementation"("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
        clients(name).forEach { "implementation"(it) }
    }
    val main = extensions.getByType<SourceSetContainer>()["main"]
    main.java.srcDir("../jvm-common")
    extensions.getByType<org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension>()
        .sourceSets["main"].kotlin.srcDir("../jvm-common")
    tasks.register<Sync>("packageDir") {
        from(main.output)
        from(configurations["runtimeClasspath"]) { into("lib") }
        into(layout.buildDirectory.dir("package"))
    }
}

configure(subprojects.filter { !it.name.startsWith("jvm-") }) {
    apply(plugin = "org.jetbrains.kotlin.multiplatform")
    val isBinary = name != "common" && name != "sdk-loop"
    extensions.configure<KotlinMultiplatformExtension> {
        linuxArm64 {
            // Compiler defaults for a release executable. No size options on any side.
            if (isBinary) binaries.executable(listOf(RELEASE)) { entryPoint = "bench.main" }
        }
        sourceSets.getByName("commonMain").dependencies {
            val module = project.name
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
            clients(module).forEach { implementation(it) }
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
