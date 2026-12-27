package com.steamstreet.aws.lambda.native

import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig

/**
 * An [HttpClient] configured for AWS Lambda on Kotlin/Native. It uses awskt's own engine on Linux,
 * and Ktor's Curl engine on macOS.
 *
 * **Do not install `HttpTimeout` on a client used for the Runtime API.** See [LambdaRuntime] for
 * why: `GET /invocation/next` is a long poll that legitimately blocks for as long as the function
 * sits idle.
 */
public expect fun lambdaHttpClient(block: HttpClientConfig<*>.() -> Unit = {}): HttpClient
