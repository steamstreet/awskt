package bench

/** The SDK side's runtime loop and the JSON handling alone, with no AWS client. */
fun main() = sdkLambda { event -> response("value" to "value-of-${idOf(event)}") }
