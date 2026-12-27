package com.steamstreet.aws.lambda.native

import com.steamstreet.awskt.http.LinuxHttp
import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig

public actual fun lambdaHttpClient(block: HttpClientConfig<*>.() -> Unit): HttpClient = HttpClient(LinuxHttp) {
    block()
}
