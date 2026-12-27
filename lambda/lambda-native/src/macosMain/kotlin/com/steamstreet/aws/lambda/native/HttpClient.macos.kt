package com.steamstreet.aws.lambda.native

import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.engine.curl.Curl

public actual fun lambdaHttpClient(block: HttpClientConfig<*>.() -> Unit): HttpClient = HttpClient(Curl) {
    block()
}
