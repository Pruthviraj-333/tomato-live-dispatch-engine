package com.tomato.live.dispatch;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class RiderCandidateSelectorTest {

    @Test
    void selectBest_picksNearestWhenAllRidersAreIdle() {
        UUID far = UUID.randomUUID();
        UUID near = UUID.randomUUID();
        var candidates = List.of(
                new RiderCandidateSelector.RiderCandidate(far, 2.5, 2, 0, 0, true),
                new RiderCandidateSelector.RiderCandidate(near, 0.4, 2, 0, 0, true)
        );

        Optional<RiderCandidateSelector.RiderCandidate> best = RiderCandidateSelector.selectBest(candidates, Set.of());
        assertThat(best).isPresent();
        assertThat(best.get().riderId()).isEqualTo(near);
    }

    @Test
    void selectBest_excludesOfflineExcludedFullAndOverOfferedRiders() {
        UUID offline = UUID.randomUUID();
        UUID excluded = UUID.randomUUID();
        UUID atCapacity = UUID.randomUUID();
        UUID saturatedOffers = UUID.randomUUID();
        UUID eligible = UUID.randomUUID();

        var candidates = List.of(
                new RiderCandidateSelector.RiderCandidate(offline, 0.1, 2, 0, 0, false),
                new RiderCandidateSelector.RiderCandidate(excluded, 0.2, 2, 0, 0, true),
                new RiderCandidateSelector.RiderCandidate(atCapacity, 0.3, 2, 2, 0, true),
                new RiderCandidateSelector.RiderCandidate(saturatedOffers, 0.4, 2, 1, 1, true),
                new RiderCandidateSelector.RiderCandidate(eligible, 3.0, 2, 1, 0, true)
        );

        Optional<RiderCandidateSelector.RiderCandidate> best =
                RiderCandidateSelector.selectBest(candidates, Set.of(excluded));
        assertThat(best).isPresent();
        assertThat(best.get().riderId()).isEqualTo(eligible);
    }

    @Test
    void selectBest_spreadsBurstOrdersAcrossNearbyIdleRiders() {
        UUID riderA = UUID.randomUUID();
        UUID riderB = UUID.randomUUID();
        var candidates = List.of(
                new RiderCandidateSelector.RiderCandidate(riderA, 0.1, 2, 0, 1, true),
                new RiderCandidateSelector.RiderCandidate(riderB, 0.3, 2, 0, 0, true)
        );

        Optional<RiderCandidateSelector.RiderCandidate> best = RiderCandidateSelector.selectBest(candidates, Set.of());
        assertThat(best).isPresent();
        assertThat(best.get().riderId()).isEqualTo(riderB);
    }

    @Test
    void selectBest_returnsEmptyWhenNoEligibleRiderExists() {
        var candidates = List.of(
                new RiderCandidateSelector.RiderCandidate(UUID.randomUUID(), 0.2, 1, 1, 0, true)
        );
        assertThat(RiderCandidateSelector.selectBest(candidates, Set.of())).isEmpty();
    }
}
