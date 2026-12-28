package bench

import com.amazonaws.services.lambda.runtime.Context
import com.amazonaws.services.lambda.runtime.RequestStreamHandler
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.InputStream
import java.io.OutputStream

// The JVM counterpart of ../common. The managed Java runtime supplies the Runtime API loop.

const val TABLE = "bench-table"
const val BUCKET = "bench-bucket"
const val BUS = "bench-bus"

fun idOf(event: String): String =
    Json.parseToJsonElement(event).jsonObject.getValue("id").jsonPrimitive.content

fun response(vararg fields: Pair<String, String?>): String =
    buildJsonObject { fields.forEach { (name, value) -> put(name, value) } }.toString()

fun env(name: String): String = System.getenv(name) ?: error("$name is not set")

abstract class JsonHandler(private val handle: suspend (String) -> String) : RequestStreamHandler {
    override fun handleRequest(input: InputStream, output: OutputStream, context: Context) {
        val event = input.readBytes().decodeToString()
        output.write(runBlocking { handle(event) }.encodeToByteArray())
    }
}
