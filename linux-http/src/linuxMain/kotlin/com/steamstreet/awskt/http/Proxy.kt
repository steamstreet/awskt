package com.steamstreet.awskt.http

import io.ktor.http.Url

/**
 * The proxy the environment names for [target], by curl's rules. `HTTP_PROXY` in capitals is ignored,
 * also as curl does, because a CGI server sets it from a request's `Proxy` header.
 */
internal fun environmentProxy(target: Url, env: (String) -> String? = ::environment): Url? {
    if (excludedFromProxy(target.host, env("no_proxy") ?: env("NO_PROXY"))) return null
    val named = if (target.protocol.name == "https") {
        env("https_proxy") ?: env("HTTPS_PROXY")
    } else {
        env("http_proxy")
    }
    val proxy = named ?: env("all_proxy") ?: env("ALL_PROXY") ?: return null
    return Url(if ("://" in proxy) proxy else "http://$proxy")
}

/** A `no_proxy` entry covers the host it names and everything below it. `*` covers every host. */
private fun excludedFromProxy(host: String, exclusions: String?): Boolean =
    exclusions.orEmpty().split(',', ' ').map { it.trim().removePrefix(".") }.any { entry ->
        entry.isNotEmpty() &&
            (entry == "*" || host.equals(entry, ignoreCase = true) || host.endsWith(".$entry", ignoreCase = true))
    }
