package com.tomato.live.tracking;

import com.tomato.live.common.GeoUtils;
import com.tomato.live.order.OrderStatus;
import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * Computes live remaining distance and ETA based on the order's current lifecycle stage:
 *   - READY/ACCEPTED with rider location: rider -> pickup -> dropoff
 *   - PICKED_UP with rider location:      rider -> dropoff
 *   - Before assignment:                  pickup -> dropoff + stage prep buffer
 *   - DELIVERED / CANCELLED:              0s / null
 */
public final class EtaCalculator {

    private static final int PLACED_PREP_BUFFER_SECONDS = 600;
    private static final int ACCEPTED_PREP_BUFFER_SECONDS = 420;
    private static final int READY_WAIT_BUFFER_SECONDS = 180;

    private EtaCalculator() {}

    public static EtaEstimate calculate(
            OrderStatus status,
            double pickupLat,
            double pickupLng,
            double dropoffLat,
            double dropoffLng,
            Double riderLat,
            Double riderLng,
            Double speedKmph,
            Integer storedEtaSeconds
    ) {
        if (status == OrderStatus.DELIVERED) {
            return new EtaEstimate(0, 0.0, "completed");
        }
        if (status == OrderStatus.CANCELLED) {
            return new EtaEstimate(null, null, "cancelled");
        }

        boolean hasRiderCoords = riderLat != null && riderLng != null;
        if (status == OrderStatus.PICKED_UP) {
            if (hasRiderCoords) {
                double remainingKm = GeoUtils.haversineKm(riderLat, riderLng, dropoffLat, dropoffLng);
                int etaSeconds = GeoUtils.estimateEtaSeconds(remainingKm, speedKmph);
                return new EtaEstimate(etaSeconds, round2(remainingKm), "to_dropoff");
            }
            double fallbackKm = GeoUtils.haversineKm(pickupLat, pickupLng, dropoffLat, dropoffLng);
            int fallbackEta = storedEtaSeconds != null ? storedEtaSeconds : GeoUtils.estimateEtaSeconds(fallbackKm, speedKmph);
            return new EtaEstimate(fallbackEta, round2(fallbackKm), "to_dropoff");
        }

        double pickupToDropoffKm = GeoUtils.haversineKm(pickupLat, pickupLng, dropoffLat, dropoffLng);
        if (hasRiderCoords) {
            double riderToPickupKm = GeoUtils.haversineKm(riderLat, riderLng, pickupLat, pickupLng);
            double totalRemainingKm = riderToPickupKm + pickupToDropoffKm;
            int etaSeconds = GeoUtils.estimateEtaSeconds(totalRemainingKm, speedKmph);
            return new EtaEstimate(etaSeconds, round2(totalRemainingKm), "to_pickup");
        }

        int prepBuffer = switch (status) {
            case PLACED -> PLACED_PREP_BUFFER_SECONDS;
            case ACCEPTED -> ACCEPTED_PREP_BUFFER_SECONDS;
            case READY -> READY_WAIT_BUFFER_SECONDS;
            default -> 0;
        };
        int etaSeconds = GeoUtils.estimateEtaSeconds(pickupToDropoffKm, null) + prepBuffer;
        return new EtaEstimate(etaSeconds, round2(pickupToDropoffKm), "pending_assignment");
    }

    private static double round2(double value) {
        return BigDecimal.valueOf(Math.max(0.0, value))
                .setScale(2, RoundingMode.HALF_UP)
                .doubleValue();
    }

    public record EtaEstimate(Integer etaSeconds, Double remainingKm, String phase) {}
}
