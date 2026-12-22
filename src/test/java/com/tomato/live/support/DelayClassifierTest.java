package com.tomato.live.support;

import static org.assertj.core.api.Assertions.assertThat;

import com.tomato.live.order.OrderStatus;
import com.tomato.live.order.PaymentStatus;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class DelayClassifierTest {

    private static final Instant NOW = Instant.parse("2026-12-22T15:00:00Z");

    @Test
    void classify_identifiesPaymentPendingAndPaymentFailed() {
        var pending = DelayClassifier.classify(new DelayClassifier.DelayInput(
                OrderStatus.PLACED, PaymentStatus.PENDING, NOW.minusSeconds(600),
                null, null, null, false, null, null, 0, 0, false
        ), NOW);
        assertThat(pending.primaryReason()).isEqualTo(DelayClassifier.PAYMENT_PENDING);
        assertThat(pending.delayMinutes()).isEqualTo(7);

        var failed = DelayClassifier.classify(new DelayClassifier.DelayInput(
                OrderStatus.PLACED, PaymentStatus.FAILED, NOW.minusSeconds(60),
                null, null, null, false, null, null, 0, 0, false
        ), NOW);
        assertThat(failed.primaryReason()).isEqualTo(DelayClassifier.PAYMENT_FAILED);
    }

    @Test
    void classify_identifiesKitchenPrepDelay() {
        var activePrep = DelayClassifier.classify(new DelayClassifier.DelayInput(
                OrderStatus.ACCEPTED, PaymentStatus.PAID, NOW.minusSeconds(1800),
                NOW.minusSeconds(1200), null, null, false, null, null, 0, 0, false
        ), NOW);
        assertThat(activePrep.primaryReason()).isEqualTo(DelayClassifier.KITCHEN_PREP_DELAY);
        assertThat(activePrep.delayMinutes()).isEqualTo(5);
    }

    @Test
    void classify_identifiesOfferTimeoutAndNoRiderAvailable() {
        var result = DelayClassifier.classify(new DelayClassifier.DelayInput(
                OrderStatus.READY, PaymentStatus.PAID, NOW.minusSeconds(900),
                NOW.minusSeconds(700), NOW.minusSeconds(300), null,
                false, null, null, 2, 1, false
        ), NOW);
        assertThat(result.primaryReason()).isEqualTo(DelayClassifier.RIDER_OFFER_TIMEOUT);
        assertThat(result.reasons()).containsExactly(
                DelayClassifier.RIDER_OFFER_TIMEOUT, DelayClassifier.NO_RIDER_AVAILABLE
        );
    }

    @Test
    void classify_identifiesOfflineAndSlowTransitRider() {
        var result = DelayClassifier.classify(new DelayClassifier.DelayInput(
                OrderStatus.PICKED_UP, PaymentStatus.PAID, NOW.minusSeconds(2400),
                NOW.minusSeconds(2100), NOW.minusSeconds(1500), NOW.minusSeconds(1200),
                true, false, 4.5, 0, 0, false
        ), NOW);
        assertThat(result.primaryReason()).isEqualTo(DelayClassifier.RIDER_OFFLINE);
        assertThat(result.reasons()).contains(DelayClassifier.RIDER_IN_TRANSIT_SLOW);
    }

    @Test
    void classify_returnsOnTimeAndTerminalLabelsCorrectly() {
        var onTime = DelayClassifier.classify(new DelayClassifier.DelayInput(
                OrderStatus.READY, PaymentStatus.PAID, NOW.minusSeconds(300),
                NOW.minusSeconds(240), NOW.minusSeconds(30), null,
                false, null, null, 0, 0, true
        ), NOW);
        assertThat(onTime.primaryReason()).isEqualTo(DelayClassifier.ON_TIME);
        assertThat(DelayClassifier.isDelayedReason(onTime.primaryReason())).isFalse();

        var delivered = DelayClassifier.classify(new DelayClassifier.DelayInput(
                OrderStatus.DELIVERED, PaymentStatus.PAID, NOW.minusSeconds(1800),
                NOW.minusSeconds(1500), NOW.minusSeconds(900), NOW.minusSeconds(600),
                true, true, 20.0, 0, 0, false
        ), NOW);
        assertThat(delivered.primaryReason()).isEqualTo(DelayClassifier.COMPLETED);
        assertThat(DelayClassifier.isDelayedReason(delivered.primaryReason())).isFalse();
    }
}
