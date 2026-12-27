package skills.claims

import com.steamstreet.aws.test.DynamoLocalBuilder
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.testcontainers.DockerClientFactory
import org.testcontainers.containers.localstack.LocalStackContainer
import org.testcontainers.utility.DockerImageName
import java.net.ServerSocket

/** One DynamoDB for the whole test run. Tests use separate tables. */
internal object LocalDynamo {
    /**
     * In process on x64, which needs no Docker. The SQLite library of the in-process server has no
     * arm64 build, so an Apple silicon Mac uses a container. Null when neither is possible.
     */
    private val startedEndpoint: String? by lazy {
        if (System.getProperty("os.arch") in setOf("amd64", "x86_64")) {
            val port = ServerSocket(0).use { it.localPort }
            DynamoLocalBuilder(port).start()
            "http://localhost:$port"
        } else if (runCatching { DockerClientFactory.instance().isDockerAvailable }.getOrDefault(false)) {
            val container = LocalStackContainer(DockerImageName.parse("localstack/localstack:4.0"))
                .withServices(LocalStackContainer.Service.DYNAMODB)
            container.start()
            container.getEndpointOverride(LocalStackContainer.Service.DYNAMODB).toString()
        } else {
            null
        }
    }

    /** Skips the calling test when there is no DynamoDB to run against. */
    fun endpoint(): String {
        assumeTrue(startedEndpoint != null, "Needs Docker on this machine")
        return startedEndpoint!!
    }
}
