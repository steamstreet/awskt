package com.steamstreet.events

import com.steamstreet.env.Env
import com.steamstreet.mutableLazy

/**
 * The process-wide poster, configured from `EventBusArn` and `EventPosterSource`.
 *
 * An `EventBusArn` naming a v2 bus (`...:event-busv2/<name>/<id>`) gets an [EventBridgeV2Submitter];
 * anything else, a v1 bus ARN or name, gets an [EventBridgeSubmitter] as before.
 */
public var poster: ApplicationEventPoster by mutableLazy {
    val bus = Env.optional("EventBusArn") ?: throw IllegalStateException("Missing EventBusArn")
    val source = Env.optional("EventPosterSource") ?: throw IllegalStateException("Missing EventPosterSource")
    if (isEventBridgeV2BusArn(bus)) EventBridgeV2Submitter(bus, source) else EventBridgeSubmitter(bus, source)
}
