// A standalone build: it is not part of awskt's own settings.gradle.kts. See README.md.
rootProject.name = "native-size"

pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositories {
        // awskt as built from this checkout by scripts/publish-awskt.sh.
        maven(uri("${rootDir}/build/awskt-repo")) {
            content { includeGroup("com.steamstreet.awskt") }
        }
        mavenCentral()
    }
}

include("common", "sdk-loop", "baseline", "sdk-baseline", "awskt-dynamodb", "sdk-dynamodb", "awskt-three", "sdk-three")
include("jvm-awskt-dynamodb", "jvm-sdk-dynamodb", "jvm-awskt-three", "jvm-sdk-three")
