plugins {
    kotlin("multiplatform")
    id("kotlinx-serialization")
    id("steamstreet-common.container-test-conventions")
}

// Not published. Compiles every Kotlin example in `agent-skills`, and runs the tests among them, so
// that a skill cannot teach an API that does not exist. See `agent-skills/README.md`.

/**
 * Writes each `kotlin <sourceSet>` code block of the skills to its own source file. The blocks of one
 * Markdown file share a package, except that each `nativeMain` block has its own. A block with no
 * source set, or one that is indented or fenced in another way, fails the build, so that an example
 * is never left unchecked by accident.
 */
abstract class ExtractSkillExamples : DefaultTask() {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val skills: DirectoryProperty

    @get:OutputDirectory
    abstract val output: DirectoryProperty

    @TaskAction
    fun extract() {
        val out = output.get().asFile
        out.deleteRecursively()
        SOURCE_SETS.forEach { out.resolve(it).mkdirs() }

        val root = skills.get().asFile
        root.walkTopDown().filter { it.extension == "md" }.sorted().forEach { file ->
            val path = file.relativeTo(root).invariantSeparatorsPath
            val packageName = "skills." + path.removeSuffix(".md").lowercase().replace(Regex("[^a-z0-9]+"), "_")
            val text = file.readText()
            val blocks = FENCE.findAll(text).count()
            val openings = ANY_KOTLIN_FENCE.findAll(text).count()
            if (blocks != openings) {
                throw GradleException(
                    "$path: ${openings - blocks} Kotlin block(s) would not be checked. " +
                        "Start each one with ```kotlin at the beginning of a line, and close it the same way"
                )
            }
            FENCE.findAll(text).forEachIndexed { index, match ->
                val label = match.groupValues[1].trim()
                if (label.endsWith(".kts")) return@forEachIndexed
                if (label !in SOURCE_SETS) {
                    throw GradleException("$path: Kotlin block ${index + 1} needs a source set, one of $SOURCE_SETS")
                }
                // Each native block is an entry point with its own `main`, so it gets its own package.
                val header = if (label == "nativeMain") {
                    "package $packageName.main_$index\n\nimport $packageName.*\n"
                } else {
                    "package $packageName\n\n"
                }
                out.resolve("$label/${packageName.removePrefix("skills.")}_$index.kt")
                    .writeText("// From $path\n$header${match.groupValues[2]}")
            }
        }
    }

    companion object {
        val SOURCE_SETS = listOf("commonMain", "nativeMain", "jvmMain", "commonTest", "jvmTest")
        val FENCE = Regex("""^```kotlin(.*)\n([\s\S]*?)^```$""", RegexOption.MULTILINE)
        val ANY_KOTLIN_FENCE = Regex(
            """^[ \t>*+-]*(?:`{3,}|~{3,})[ \t]*(?:kotlin|kts?)\b""",
            setOf(RegexOption.MULTILINE, RegexOption.IGNORE_CASE)
        )
    }
}

val extractSkillExamples = tasks.register<ExtractSkillExamples>("extractSkillExamples") {
    skills.set(rootProject.layout.projectDirectory.dir("agent-skills/skills"))
    output.set(layout.buildDirectory.dir("generated/skill-examples"))
}

kotlin {
    jvmToolchain(17)

    compilerOptions {
        freeCompilerArgs.add("-Xcontext-parameters")
        optIn.add("kotlin.time.ExperimentalTime")
    }

    jvm()
    linuxX64()
    linuxArm64()
    macosArm64()

    applyDefaultHierarchyTemplate()

    sourceSets {
        ExtractSkillExamples.SOURCE_SETS.forEach { name ->
            named(name) { kotlin.srcDir(extractSkillExamples.map { it.output.dir(name) }) }
        }

        commonMain.dependencies {
            implementation(projects.dynamokt)
            implementation(projects.dynamoktExposed)
            implementation(projects.env)
            implementation(projects.events)
            implementation(projects.logging)
            implementation(projects.lambda.lambdaApiGatewayKtor)
            implementation(projects.lambda.lambdaApiGatewayKtorAuth)
            implementation(projects.lambda.lambdaDynamoStreams)
            implementation(projects.lambda.lambdaEventbridge)
            implementation(projects.lambda.lambdaSqs)
            implementation(projects.aws.awsEventbridge)
            implementation(projects.aws.awsS3)
            implementation(projects.aws.awsScheduler)
            implementation(projects.aws.awsSecretsmanager)
            implementation(projects.aws.awsSqs)
            implementation(libs.kotlin.serialization.json)
            implementation(libs.ktor.server.content.negotiation)
            implementation(libs.ktor.serialization.kotlinx.json)
        }
        nativeMain.dependencies {
            implementation(projects.lambda.lambdaNative)
        }
        jvmMain.dependencies {
            implementation(projects.lambda.lambdaCore)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlin.coroutines.test)
        }
        jvmTest.dependencies {
            implementation(projects.test)
            implementation(libs.testcontainers.localstack)
        }
    }
}

tasks.named<Test>("jvmTest") {
    useJUnitPlatform()
    // DynamoDB Local's native SQLite libraries.
    systemProperty("java.library.path", rootProject.file("dynamokt/dynamo_libs").canonicalPath)
}
