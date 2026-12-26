package bench

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

const val TABLE = "bench-table"
const val BUCKET = "bench-bucket"
const val BUS = "bench-bus"

/** The event is `{"id": "..."}`. Every binary reads it and writes its response the same way. */
fun idOf(event: String): String =
    Json.parseToJsonElement(event).jsonObject.getValue("id").jsonPrimitive.content

fun response(vararg fields: Pair<String, String?>): String =
    buildJsonObject { fields.forEach { (name, value) -> put(name, value) } }.toString()

@OptIn(ExperimentalForeignApi::class)
fun env(name: String): String =
    platform.posix.getenv(name)?.toKString() ?: error("$name is not set")
