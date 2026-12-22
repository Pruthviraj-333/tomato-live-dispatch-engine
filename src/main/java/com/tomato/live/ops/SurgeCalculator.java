package com.tomato.live.ops;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * Pure surge pricing and dispatch priority calculations keyed by geohash zone.
 * Combines demand/supply pressure with wait-age so low-surge orders never starve.
 */
public final class SurgeCalculator {

    private static final BigDecimal DEFAULT_MAX_MULTIPLIER = new BigDecimal("2.50");

    private SurgeCalculator() {}

    public static BigDecimal computeMultiplier(int activeDemand, int availableSupply, double maxMultiplier) {
        if (activeDemand <= 0) {
            return BigDecimal.ONE.setScale(2, RoundingMode.HALF_UP);
        }
        double ratio = (double) activeDemand / Math.max(availableSupply, 1);
        BigDecimal raw;
        if (ratio <= 1.0) {
            raw = new BigDecimal("1.00");
        } else if (ratio <= 2.0) {
            raw = new BigDecimal("1.25");
        } else if (ratio <= 3.0) {
            raw = new BigDecimal("1.50");
        } else if (ratio <= 4.0) {
            raw = new BigDecimal("2.00");
        } else {
            raw = new BigDecimal("2.50");
        }
        BigDecimal cap = maxMultiplier >= 1.0
                ? BigDecimal.valueOf(maxMultiplier).setScale(2, RoundingMode.HALF_UP)
                : DEFAULT_MAX_MULTIPLIER;
        return raw.compareTo(cap) > 0 ? cap : raw;
    }

    public static double demandSupplyRatio(int activeDemand, int availableSupply) {
        if (activeDemand <= 0) {
            return 0.0;
        }
        return BigDecimal.valueOf((double) activeDemand / Math.max(availableSupply, 1))
                .setScale(2, RoundingMode.HALF_UP)
                .doubleValue();
    }

    /**
     * Higher value dispatches earlier. Aging low-surge orders overtake surging orders
     * after ~30-45 seconds, preventing starvation during peak zones.
     */
    public static double dispatchPriority(double surgeMultiplier, long ageSeconds) {
        double surgeBoost = Math.max(0.0, surgeMultiplier - 1.0) * 2.0;
        double ageBoost = Math.max(0L, ageSeconds) / 15.0;
        return surgeBoost + ageBoost;
    }
}
