package bench

import com.steamstreet.aws.lambda.native.nativeLambda

/** The runtime loop and the JSON handling alone, with no AWS client. */
fun main() = nativeLambda { event -> response("value" to "value-of-${idOf(event)}") }
