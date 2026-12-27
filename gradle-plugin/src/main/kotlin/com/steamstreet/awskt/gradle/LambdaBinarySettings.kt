package com.steamstreet.awskt.gradle

import org.gradle.api.Project
import org.gradle.kotlin.dsl.getByType
import org.gradle.kotlin.dsl.withType
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jetbrains.kotlin.gradle.plugin.mpp.Executable
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
import org.jetbrains.kotlin.gradle.plugin.mpp.NativeBuildType
import org.jetbrains.kotlin.konan.target.Family

/**
 * Kotlin/Native binary options that suit a small, single-purpose process. `smallBinary` is left out on
 * purpose: on `linuxArm64` with Kotlin 2.3.21 it makes the executable larger.
 */
private val BINARY_OPTIONS = mapOf(
    // The allocator takes memory a page at a time for each size of object, on each thread. At the
    // default size a function that has done almost nothing holds about 17 MB of nearly empty
    // pages. The value is in KB.
    "fixedBlockPageSize" to "16",
    // One byte for each character in strings that allow it, where the default is always two.
    "latin1Strings" to "true",
)

private val LINKER_OPTIONS = listOf(
    // Kotlin/Native asks for libcrypt.so.1 whether or not anything calls it (KT-55643), and Amazon
    // Linux 2023 does not have it. This records only the libraries the executable really uses.
    "--as-needed",
    // Nothing loads symbols from a Lambda's executable. Stack traces do not need them exported.
    "--no-export-dynamic",
    // Already the default for linuxArm64, but not for linuxX64.
    "--gc-sections",
)

/**
 * Applies the settings to every Linux release executable. An option the build script has already set
 * is left as it is. Kept out of [NativeLambdaPlugin] because these are the Kotlin Gradle plugin's
 * classes, which are only there if the project applies it.
 */
internal fun configureLambdaBinaries(project: Project) {
    project.extensions.getByType<KotlinMultiplatformExtension>().targets.withType<KotlinNativeTarget>().configureEach {
        if (konanTarget.family != Family.LINUX) return@configureEach
        binaries.withType<Executable>().configureEach {
            if (buildType != NativeBuildType.RELEASE) return@configureEach
            BINARY_OPTIONS.forEach { (name, value) -> if (name !in binaryOptions) binaryOption(name, value) }
            linkerOpts(LINKER_OPTIONS)
        }
    }
}
