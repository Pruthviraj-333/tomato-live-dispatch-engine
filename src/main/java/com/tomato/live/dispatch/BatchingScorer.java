package com.tomato.live.dispatch;

import com.tomato.live.common.GeoUtils;
import com.tomato.live.order.OrderStatus;
import java.util.UUID;

/**
 * Pure geometric evaluator for 2-order route-aware batching.
 * A rider carrying 1 active order (with capacity &gt;= 2) can receive a second order only when:
 *   1. The two pickup restaurants are within {@value #MAX_PICKUP_GAP_KM} km, AND
 *   2. The best combined stop sequence stays within {@value #MAX_DETOUR_RATIO}x standalone distance
 *      OR adds no more than {@value #MAX_ADDED_DETOUR_KM} km of total detour.
 */
public final class BatchingScorer {

    public static final double MAX_PICKUP_GAP_KM = 1.5;
    public static final double MAX_DETOUR_RATIO = 1.35;
    public static final double MAX_ADDED_DETOUR_KM = 2.5;

    private BatchingScorer() {}

    public static BatchDecision evaluate(ActiveOrderRoute existing, OrderRoute incoming) {
        double pickupGapKm = GeoUtils.haversineKm(
                existing.pickupLat(), existing.pickupLng(), incoming.pickupLat(), incoming.pickupLng()
        );
        if (pickupGapKm > MAX_PICKUP_GAP_KM) {
            return BatchDecision.rejected("PICKUP_TOO_FAR", pickupGapKm);
        }

        double standaloneExistingKm = GeoUtils.haversineKm(
                existing.pickupLat(), existing.pickupLng(), existing.dropoffLat(), existing.dropoffLng()
        );
        double standaloneIncomingKm = GeoUtils.haversineKm(
                incoming.pickupLat(), incoming.pickupLng(), incoming.dropoffLat(), incoming.dropoffLng()
        );
        double standaloneTotalKm = Math.max(standaloneExistingKm + standaloneIncomingKm, 0.1);

        // Evaluate both delivery drop-off orders after picking up the second order:
        //   Sequence A: p1 -> p2 -> d1 -> d2
        //   Sequence B: p1 -> p2 -> d2 -> d1
        double legP2ToD1 = GeoUtils.haversineKm(
                incoming.pickupLat(), incoming.pickupLng(), existing.dropoffLat(), existing.dropoffLng()
        );
        double legP2ToD2 = GeoUtils.haversineKm(
                incoming.pickupLat(), incoming.pickupLng(), incoming.dropoffLat(), incoming.dropoffLng()
        );
        double legBetweenDrops = GeoUtils.haversineKm(
                existing.dropoffLat(), existing.dropoffLng(), incoming.dropoffLat(), incoming.dropoffLng()
        );

        double seqAKm = pickupGapKm + legP2ToD1 + legBetweenDrops;
        double seqBKm = pickupGapKm + legP2ToD2 + legBetweenDrops;

        String sequence = seqAKm <= seqBKm ? "EXISTING_FIRST" : "NEW_FIRST";
        double combinedKm = Math.min(seqAKm, seqBKm);
        double addedDetourKm = Math.max(0.0, combinedKm - standaloneTotalKm);
        double detourRatio = combinedKm / standaloneTotalKm;

        // If the rider already picked up order 1, tighten tolerance if existing drop-off would suffer huge detour.
        double effectiveMaxRatio = existing.status() == OrderStatus.PICKED_UP ? 1.25 : MAX_DETOUR_RATIO;
        double effectiveMaxDetour = existing.status() == OrderStatus.PICKED_UP ? 1.8 : MAX_ADDED_DETOUR_KM;

        boolean eligible = detourRatio <= effectiveMaxRatio || addedDetourKm <= effectiveMaxDetour;
        if (!eligible) {
            return BatchDecision.rejected("DETOUR_TOO_HIGH", pickupGapKm, combinedKm, addedDetourKm, detourRatio);
        }
        return new BatchDecision(true, "OK", sequence, pickupGapKm, combinedKm, addedDetourKm, detourRatio);
    }

    public record ActiveOrderRoute(
            UUID orderId,
            OrderStatus status,
            UUID batchId,
            double pickupLat,
            double pickupLng,
            double dropoffLat,
            double dropoffLng
    ) {}

    public record OrderRoute(
            double pickupLat,
            double pickupLng,
            double dropoffLat,
            double dropoffLng
    ) {}

    public record BatchDecision(
            boolean eligible,
            String reason,
            String dropSequence,
            double pickupGapKm,
            double combinedRouteKm,
            double addedDetourKm,
            double detourRatio
    ) {
        static BatchDecision rejected(String reason, double pickupGapKm) {
            return new BatchDecision(false, reason, null, pickupGapKm, 0.0, 0.0, Double.MAX_VALUE);
        }

        static BatchDecision rejected(
                String reason, double pickupGapKm, double combinedKm, double addedDetourKm, double detourRatio
        ) {
            return new BatchDecision(false, reason, null, pickupGapKm, combinedKm, addedDetourKm, detourRatio);
        }
    }
}
