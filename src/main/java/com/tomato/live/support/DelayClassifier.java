package com.tomato.live.support;

import com.tomato.live.order.OrderStatus;
import com.tomato.live.order.PaymentStatus;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * Deterministic, auditable delay classifier built strictly from real order timestamps,
 * dispatch offer history, and live rider connectivity signals.
 */
public final class DelayClassifier {

    public static final String ON_TIME = "ON_TIME";
    public static final String COMPLETED = "COMPLETED";
    public static final String CANCELLED = "CANCELLED";
    public static final String PAYMENT_FAILED = "PAYMENT_FAILED";
    public static final String PAYMENT_PENDING = "PAYMENT_PENDING";
    public static final String RESTAURANT_ACCEPTANCE_DELAY = "RESTAURANT_ACCEPTANCE_DELAY";
    public static final String KITCHEN_PREP_DELAY = "KITCHEN_PREP_DELAY";
    public static final String RIDER_OFFER_TIMEOUT = "RIDER_OFFER_TIMEOUT";
    public static final String NO_RIDER_AVAILABLE = "NO_RIDER_AVAILABLE";
    public static final String RIDER_OFFLINE = "RIDER_OFFLINE";
    public static final String RIDER_ASSIGNED_AWAITING_PICKUP = "RIDER_ASSIGNED_AWAITING_PICKUP";
    public static final String RIDER_IN_TRANSIT_SLOW = "RIDER_IN_TRANSIT_SLOW";

    private static final long PAYMENT_PENDING_THRESHOLD_MIN = 3;
    private static final long ACCEPTANCE_THRESHOLD_MIN = 3;
    private static final long PREP_ACTIVE_THRESHOLD_MIN = 15;
    private static final long PREP_HISTORICAL_THRESHOLD_MIN = 20;
    private static final long NO_RIDER_THRESHOLD_MIN = 2;
    private static final long AWAITING_PICKUP_THRESHOLD_MIN = 5;
    private static final long IN_TRANSIT_THRESHOLD_MIN = 25;
    private static final double SLOW_SPEED_KMPH = 8.0;

    private DelayClassifier() {}

    public static DelayClassification classify(DelayInput input, Instant now) {
        if (input.status() == OrderStatus.DELIVERED) {
            return new DelayClassification(COMPLETED, List.of(COMPLETED), 0, "Order has been delivered.");
        }
        if (input.status() == OrderStatus.CANCELLED) {
            return new DelayClassification(CANCELLED, List.of(CANCELLED), 0, "Order was cancelled.");
        }

        List<String> reasons = new ArrayList<>();
        long maxDelayMinutes = 0;
        StringBuilder summary = new StringBuilder();

        if (input.status() == OrderStatus.PLACED) {
            long minsPlaced = minutesBetween(input.placedAt(), now);
            if (input.paymentStatus() == PaymentStatus.FAILED) {
                reasons.add(PAYMENT_FAILED);
                maxDelayMinutes = Math.max(maxDelayMinutes, minsPlaced);
                summary.append("Payment failed; restaurant cannot accept until payment succeeds. ");
            } else if (input.paymentStatus() == PaymentStatus.PENDING && minsPlaced >= PAYMENT_PENDING_THRESHOLD_MIN) {
                reasons.add(PAYMENT_PENDING);
                maxDelayMinutes = Math.max(maxDelayMinutes, minsPlaced - PAYMENT_PENDING_THRESHOLD_MIN);
                summary.append("Waiting on payment confirmation for ").append(minsPlaced).append(" min. ");
            } else if (input.paymentStatus() == PaymentStatus.PAID && minsPlaced >= ACCEPTANCE_THRESHOLD_MIN) {
                reasons.add(RESTAURANT_ACCEPTANCE_DELAY);
                maxDelayMinutes = Math.max(maxDelayMinutes, minsPlaced - ACCEPTANCE_THRESHOLD_MIN);
                summary.append("Payment succeeded, awaiting restaurant acceptance for ").append(minsPlaced).append(" min. ");
            }
        }

        if (input.status() == OrderStatus.ACCEPTED && input.acceptedAt() != null) {
            long minsPrep = minutesBetween(input.acceptedAt(), now);
            if (minsPrep >= PREP_ACTIVE_THRESHOLD_MIN) {
                reasons.add(KITCHEN_PREP_DELAY);
                maxDelayMinutes = Math.max(maxDelayMinutes, minsPrep - PREP_ACTIVE_THRESHOLD_MIN);
                summary.append("Kitchen preparation has taken ").append(minsPrep).append(" min. ");
            }
        } else if (input.acceptedAt() != null && input.readyAt() != null) {
            long prepMins = minutesBetween(input.acceptedAt(), input.readyAt());
            if (prepMins >= PREP_HISTORICAL_THRESHOLD_MIN) {
                reasons.add(KITCHEN_PREP_DELAY);
                maxDelayMinutes = Math.max(maxDelayMinutes, prepMins - PREP_HISTORICAL_THRESHOLD_MIN);
                summary.append("Kitchen took ").append(prepMins).append(" min to prepare the order. ");
            }
        }

        if (input.status() == OrderStatus.READY) {
            long minsSinceReady = input.readyAt() != null ? minutesBetween(input.readyAt(), now) : 0;
            if (!input.hasAssignedRider()) {
                if (input.expiredOfferCount() > 0 || input.rejectedOfferCount() > 0) {
                    reasons.add(RIDER_OFFER_TIMEOUT);
                    maxDelayMinutes = Math.max(maxDelayMinutes, minsSinceReady);
                    summary.append(input.expiredOfferCount()).append(" expired and ")
                            .append(input.rejectedOfferCount()).append(" rejected rider offer(s) caused re-dispatch. ");
                }
                if (!input.hasActiveOffer() && minsSinceReady >= NO_RIDER_THRESHOLD_MIN) {
                    reasons.add(NO_RIDER_AVAILABLE);
                    maxDelayMinutes = Math.max(maxDelayMinutes, minsSinceReady);
                    summary.append("No eligible rider is currently available near the restaurant (waiting ")
                            .append(minsSinceReady).append(" min). ");
                }
            } else {
                if (Boolean.FALSE.equals(input.riderOnline())) {
                    reasons.add(RIDER_OFFLINE);
                    maxDelayMinutes = Math.max(maxDelayMinutes, minsSinceReady);
                    summary.append("Assigned rider appears offline (no ping in over 60 seconds). ");
                }
                if (minsSinceReady >= AWAITING_PICKUP_THRESHOLD_MIN) {
                    reasons.add(RIDER_ASSIGNED_AWAITING_PICKUP);
                    maxDelayMinutes = Math.max(maxDelayMinutes, minsSinceReady - AWAITING_PICKUP_THRESHOLD_MIN);
                    summary.append("Order has been READY for ").append(minsSinceReady)
                            .append(" min awaiting rider pickup. ");
                }
            }
        }

        if (input.status() == OrderStatus.PICKED_UP) {
            long minsInTransit = input.pickedUpAt() != null ? minutesBetween(input.pickedUpAt(), now) : 0;
            if (Boolean.FALSE.equals(input.riderOnline())) {
                reasons.add(RIDER_OFFLINE);
                maxDelayMinutes = Math.max(maxDelayMinutes, minsInTransit);
                summary.append("Assigned rider appears offline while en route (no ping in over 60 seconds). ");
            }
            boolean slowSpeed = input.riderSpeedKmph() != null && input.riderSpeedKmph() < SLOW_SPEED_KMPH;
            if (minsInTransit >= IN_TRANSIT_THRESHOLD_MIN || (slowSpeed && minsInTransit >= 10)) {
                reasons.add(RIDER_IN_TRANSIT_SLOW);
                maxDelayMinutes = Math.max(maxDelayMinutes, Math.max(0, minsInTransit - IN_TRANSIT_THRESHOLD_MIN));
                summary.append("Transit has taken ").append(minsInTransit).append(" min");
                if (slowSpeed) {
                    summary.append(" (low speed: ").append(String.format("%.1f", input.riderSpeedKmph())).append(" km/h)");
                }
                summary.append(". ");
            }
        }

        if (reasons.isEmpty()) {
            return new DelayClassification(ON_TIME, List.of(ON_TIME), 0, "Order is progressing on schedule.");
        }
        return new DelayClassification(reasons.get(0), List.copyOf(reasons), maxDelayMinutes, summary.toString().trim());
    }

    public static boolean isDelayedReason(String reason) {
        return reason != null
                && !ON_TIME.equals(reason)
                && !COMPLETED.equals(reason)
                && !CANCELLED.equals(reason);
    }

    private static long minutesBetween(Instant start, Instant end) {
        if (start == null || end == null || end.isBefore(start)) {
            return 0;
        }
        return Duration.between(start, end).toMinutes();
    }

    public record DelayInput(
            OrderStatus status,
            PaymentStatus paymentStatus,
            Instant placedAt,
            Instant acceptedAt,
            Instant readyAt,
            Instant pickedUpAt,
            boolean hasAssignedRider,
            Boolean riderOnline,
            Double riderSpeedKmph,
            int expiredOfferCount,
            int rejectedOfferCount,
            boolean hasActiveOffer
    ) {}

    public record DelayClassification(
            String primaryReason,
            List<String> reasons,
            long delayMinutes,
            String summary
    ) {}
}
