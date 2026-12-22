package com.tomato.live.tracking;

import static org.assertj.core.api.Assertions.assertThat;

import com.tomato.live.order.OrderStatus;
import org.junit.jupiter.api.Test;

class EtaCalculatorTest {

    @Test
    void terminalStatuses_returnZeroAndCancelledNull() {
        var delivered = EtaCalculator.calculate(
                OrderStatus.DELIVERED, 12.97, 77.59, 12.99, 77.61, 12.99, 77.61, 20.0, 300);
        assertThat(delivered.etaSeconds()).isEqualTo(0);
        assertThat(delivered.remainingKm()).isEqualTo(0.0);
        assertThat(delivered.phase()).isEqualTo("completed");

        var cancelled = EtaCalculator.calculate(
                OrderStatus.CANCELLED, 12.97, 77.59, 12.99, 77.61, null, null, null, 300);
        assertThat(cancelled.etaSeconds()).isNull();
        assertThat(cancelled.remainingKm()).isNull();
        assertThat(cancelled.phase()).isEqualTo("cancelled");
    }

    @Test
    void pickedUp_etaShrinksAsRiderApproachesDropoff() {
        var far = EtaCalculator.calculate(
                OrderStatus.PICKED_UP, 12.97, 77.59, 13.02, 77.59, 12.97, 77.59, 25.0, null);
        var closer = EtaCalculator.calculate(
                OrderStatus.PICKED_UP, 12.97, 77.59, 13.02, 77.59, 13.00, 77.59, 25.0, null);

        assertThat(far.phase()).isEqualTo("to_dropoff");
        assertThat(closer.phase()).isEqualTo("to_dropoff");
        assertThat(closer.remainingKm()).isLessThan(far.remainingKm());
        assertThat(closer.etaSeconds()).isLessThan(far.etaSeconds());
    }

    @Test
    void readyWithRider_includesRiderToPickupAndPickupToDropoff() {
        var withRider = EtaCalculator.calculate(
                OrderStatus.READY, 12.97, 77.59, 13.00, 77.59, 12.95, 77.59, 22.0, null);
        var pickedUpSameSpot = EtaCalculator.calculate(
                OrderStatus.PICKED_UP, 12.97, 77.59, 13.00, 77.59, 12.97, 77.59, 22.0, null);

        assertThat(withRider.phase()).isEqualTo("to_pickup");
        assertThat(withRider.remainingKm()).isGreaterThan(pickedUpSameSpot.remainingKm());
        assertThat(withRider.etaSeconds()).isGreaterThan(pickedUpSameSpot.etaSeconds());
    }

    @Test
    void unassignedStages_includePrepBuffers() {
        var placed = EtaCalculator.calculate(
                OrderStatus.PLACED, 12.97, 77.59, 12.99, 77.59, null, null, null, null);
        var accepted = EtaCalculator.calculate(
                OrderStatus.ACCEPTED, 12.97, 77.59, 12.99, 77.59, null, null, null, null);
        var ready = EtaCalculator.calculate(
                OrderStatus.READY, 12.97, 77.59, 12.99, 77.59, null, null, null, null);

        assertThat(placed.phase()).isEqualTo("pending_assignment");
        assertThat(placed.etaSeconds()).isGreaterThan(accepted.etaSeconds());
        assertThat(accepted.etaSeconds()).isGreaterThan(ready.etaSeconds());
    }
}
