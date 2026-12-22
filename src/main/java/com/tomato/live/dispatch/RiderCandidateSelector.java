package com.tomato.live.dispatch;

import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Pure ranking logic for choosing the best eligible rider for an order offer.
 * Keeps riders strictly within capacity (including outstanding offers) and
 * breaks tight distance ties toward idle riders to avoid burst head-of-line blocking.
 */
public final class RiderCandidateSelector {

    private static final double OPEN_OFFER_PENALTY_KM = 0.50;
    private static final double ACTIVE_ORDER_PENALTY_KM = 0.75;

    private RiderCandidateSelector() {}

    public static Optional<RiderCandidate> selectBest(
            List<RiderCandidate> candidates,
            Set<UUID> excludedRiderIds
    ) {
        if (candidates == null || candidates.isEmpty()) {
            return Optional.empty();
        }
        Set<UUID> excluded = excludedRiderIds != null ? excludedRiderIds : Set.of();

        return candidates.stream()
                .filter(c -> isEligible(c, excluded))
                .min(Comparator
                        .comparingDouble(RiderCandidateSelector::score)
                        .thenComparingDouble(RiderCandidate::distanceKm)
                        .thenComparing(RiderCandidate::riderId));
    }

    public static boolean isEligible(RiderCandidate candidate, Set<UUID> excludedRiderIds) {
        if (!candidate.online() || excludedRiderIds.contains(candidate.riderId())) {
            return false;
        }
        int remainingCapacity = candidate.capacity() - candidate.activeOrderCount();
        return remainingCapacity > 0 && candidate.openOfferCount() < remainingCapacity;
    }

    static double score(RiderCandidate candidate) {
        return candidate.distanceKm()
                + (candidate.openOfferCount() * OPEN_OFFER_PENALTY_KM)
                + (candidate.activeOrderCount() * ACTIVE_ORDER_PENALTY_KM);
    }

    public record RiderCandidate(
            UUID riderId,
            double distanceKm,
            int capacity,
            int activeOrderCount,
            int openOfferCount,
            boolean online
    ) {}
}
