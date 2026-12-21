package com.tomato.live.location;

import java.util.List;
import java.util.UUID;

/**
 * Extension hook allowing downstream modules (e.g. dispatch) to react when riders
 * go offline after exceeding the silence threshold.
 */
@FunctionalInterface
public interface OfflineRiderListener {
    void onRidersOffline(List<UUID> riderIds);
}
