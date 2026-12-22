package com.tomato.live.dispatch;

import static org.assertj.core.api.Assertions.assertThat;

import com.tomato.live.order.OrderStatus;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class BatchingScorerTest {

    @Test
    void evaluate_acceptsNearbyPickupsWithAlignedDropoffs() {
        var existing = new BatchingScorer.ActiveOrderRoute(
                UUID.randomUUID(), OrderStatus.READY, null,
                12.9716, 77.5946, 12.9916, 77.5946
        );
        var incoming = new BatchingScorer.OrderRoute(
                12.9736, 77.5946, 13.0016, 77.5946
        );

        BatchingScorer.BatchDecision decision = BatchingScorer.evaluate(existing, incoming);
        assertThat(decision.eligible()).isTrue();
        assertThat(decision.dropSequence()).isEqualTo("EXISTING_FIRST");
        assertThat(decision.pickupGapKm()).isLessThan(BatchingScorer.MAX_PICKUP_GAP_KM);
        assertThat(decision.detourRatio()).isLessThanOrEqualTo(BatchingScorer.MAX_DETOUR_RATIO);
    }

    @Test
    void evaluate_rejectsPickupsFartherThanOnePointFiveKm() {
        var existing = new BatchingScorer.ActiveOrderRoute(
                UUID.randomUUID(), OrderStatus.READY, null,
                12.9716, 77.5946, 12.9916, 77.5946
        );
        // ~3.3 km away north
        var incoming = new BatchingScorer.OrderRoute(
                13.0016, 77.5946, 13.0116, 77.5946
        );

        BatchingScorer.BatchDecision decision = BatchingScorer.evaluate(existing, incoming);
        assertThat(decision.eligible()).isFalse();
        assertThat(decision.reason()).isEqualTo("PICKUP_TOO_FAR");
    }

    @Test
    void evaluate_choosesNewFirstWhenIncomingDropoffIsCloserToSecondPickup() {
        var existing = new BatchingScorer.ActiveOrderRoute(
                UUID.randomUUID(), OrderStatus.READY, null,
                12.9716, 77.5946, 13.0200, 77.5946
        );
        var incoming = new BatchingScorer.OrderRoute(
                12.9736, 77.5946, 12.9850, 77.5946
        );

        BatchingScorer.BatchDecision decision = BatchingScorer.evaluate(existing, incoming);
        assertThat(decision.eligible()).isTrue();
        assertThat(decision.dropSequence()).isEqualTo("NEW_FIRST");
    }

    @Test
    void evaluate_rejectsOppositeDirectionHighDetourOncePickedUp() {
        var existing = new BatchingScorer.ActiveOrderRoute(
                UUID.randomUUID(), OrderStatus.PICKED_UP, null,
                12.9716, 77.5946, 13.0300, 77.5946
        );
        // Nearby pickup, opposite direction dropoff far south (~6 km detour)
        var incoming = new BatchingScorer.OrderRoute(
                12.9726, 77.5946, 12.9150, 77.5946
        );

        BatchingScorer.BatchDecision decision = BatchingScorer.evaluate(existing, incoming);
        assertThat(decision.eligible()).isFalse();
        assertThat(decision.reason()).isEqualTo("DETOUR_TOO_HIGH");
    }
}
