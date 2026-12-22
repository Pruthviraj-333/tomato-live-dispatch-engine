package com.tomato.live.common;

import java.util.UUID;

/**
 * Centralized Redis key and channel conventions shared across location, dispatch,
 * realtime tracking, surge pricing, and rate limiting modules.
 */
public final class RedisKeys {

    public static final String RIDERS_GEO = "riders:geo";
    public static final String RIDERS_HEARTBEAT = "riders:heartbeat";
    public static final String RIDERS_DIRTY = "riders:dirty";
    public static final String DISPATCH_STREAM = "dispatch:stream";
    public static final String DISPATCH_GROUP = "dispatch-workers";
    public static final String DISPATCH_RETRY = "dispatch:retry";
    public static final String TRACK_ORDER_PATTERN = "track:order:*";

    private RedisKeys() {}

    public static String riderState(UUID riderId) {
        return "rider:state:" + riderId;
    }

    public static String riderActiveOrders(UUID riderId) {
        return "rider:active_orders:" + riderId;
    }

    public static String trackOrderChannel(UUID orderId) {
        return "track:order:" + orderId;
    }

    public static String dispatchLock(UUID orderId) {
        return "dispatch:lock:" + orderId;
    }
}
