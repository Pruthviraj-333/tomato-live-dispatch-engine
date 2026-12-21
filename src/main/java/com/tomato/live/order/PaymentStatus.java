package com.tomato.live.order;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import java.util.Locale;

public enum PaymentStatus {
    PENDING,
    PAID,
    FAILED,
    REFUNDED;

    @JsonValue
    public String toJson() {
        return name();
    }

    @JsonCreator
    public static PaymentStatus fromString(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Payment status must not be empty");
        }
        return PaymentStatus.valueOf(value.trim().toUpperCase(Locale.ROOT));
    }
}
