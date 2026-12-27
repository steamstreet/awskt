package com.steamstreet.awskt.core

import com.steamstreet.awskt.http.HttpConnectException
import com.steamstreet.awskt.http.TlsHandshakeException
import com.steamstreet.awskt.http.UnknownHostException

/** The engine throws these three only before it has written any of the request. */
internal actual fun platformTransportFailureHint(failure: Throwable): TransportFailure? = when (failure) {
    is UnknownHostException, is HttpConnectException, is TlsHandshakeException -> TransportFailure.NOT_SENT
    else -> null
}
