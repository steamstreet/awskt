// Adds a file repository to awskt's modules without editing awskt's build. Used by publish-awskt.sh.
allprojects {
    plugins.withId("maven-publish") {
        extensions.configure<PublishingExtension> {
            repositories.maven {
                name = "bench"
                url = uri(System.getenv("BENCH_REPO"))
            }
        }
    }
    // After awskt's own release plugin has set a version.
    gradle.projectsEvaluated { version = "bench" }
}
