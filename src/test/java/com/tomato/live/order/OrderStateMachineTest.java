package com.tomato.live.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.tomato.live.auth.UserRole;
import com.tomato.live.common.AppException;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class OrderStateMachineTest {

    @Test
    void happyPathTransitions_succeedWithAuthorizedRolesAndPaidOrder() {
        assertThatCode(() -> OrderStateMachine.validateTransition(
                OrderStatus.PLACED, OrderStatus.ACCEPTED, PaymentStatus.PAID, UserRole.RESTAURANT, false))
                .doesNotThrowAnyException();

        assertThatCode(() -> OrderStateMachine.validateTransition(
                OrderStatus.ACCEPTED, OrderStatus.READY, PaymentStatus.PAID, UserRole.RESTAURANT, false))
                .doesNotThrowAnyException();

        assertThatCode(() -> OrderStateMachine.validateTransition(
                OrderStatus.READY, OrderStatus.PICKED_UP, PaymentStatus.PAID, UserRole.RIDER, true))
                .doesNotThrowAnyException();

        assertThatCode(() -> OrderStateMachine.validateTransition(
                OrderStatus.PICKED_UP, OrderStatus.DELIVERED, PaymentStatus.PAID, UserRole.RIDER, true))
                .doesNotThrowAnyException();
    }

    @Test
    void acceptBeforePayment_isRejectedWith409PaymentRequired() {
        assertThatThrownBy(() -> OrderStateMachine.validateTransition(
                OrderStatus.PLACED, OrderStatus.ACCEPTED, PaymentStatus.PENDING, UserRole.RESTAURANT, false))
                .isInstanceOf(AppException.class)
                .satisfies(ex -> {
                    AppException appEx = (AppException) ex;
                    assertThat(appEx.getStatus()).isEqualTo(HttpStatus.CONFLICT);
                    assertThat(appEx.getCode()).isEqualTo("PAYMENT_REQUIRED");
                });
    }

    @Test
    void illegalSkipsAndTerminalTransitions_areRejectedWith409() {
        assertThatThrownBy(() -> OrderStateMachine.validateTransition(
                OrderStatus.PLACED, OrderStatus.READY, PaymentStatus.PAID, UserRole.ADMIN, false))
                .isInstanceOf(AppException.class)
                .extracting("code").isEqualTo("INVALID_STATE_TRANSITION");

        assertThatThrownBy(() -> OrderStateMachine.validateTransition(
                OrderStatus.PLACED, OrderStatus.DELIVERED, PaymentStatus.PAID, UserRole.ADMIN, false))
                .isInstanceOf(AppException.class)
                .extracting("code").isEqualTo("INVALID_STATE_TRANSITION");

        assertThatThrownBy(() -> OrderStateMachine.validateTransition(
                OrderStatus.DELIVERED, OrderStatus.CANCELLED, PaymentStatus.PAID, UserRole.ADMIN, false))
                .isInstanceOf(AppException.class)
                .extracting("code").isEqualTo("INVALID_STATE_TRANSITION");

        assertThatThrownBy(() -> OrderStateMachine.validateTransition(
                OrderStatus.CANCELLED, OrderStatus.ACCEPTED, PaymentStatus.PAID, UserRole.ADMIN, false))
                .isInstanceOf(AppException.class)
                .extracting("code").isEqualTo("INVALID_STATE_TRANSITION");
    }

    @Test
    void unassignedRider_cannotPickupOrDeliver() {
        assertThatThrownBy(() -> OrderStateMachine.validateTransition(
                OrderStatus.READY, OrderStatus.PICKED_UP, PaymentStatus.PAID, UserRole.RIDER, false))
                .isInstanceOf(AppException.class)
                .extracting("code").isEqualTo("NOT_ASSIGNED_RIDER");

        assertThatThrownBy(() -> OrderStateMachine.validateTransition(
                OrderStatus.PICKED_UP, OrderStatus.DELIVERED, PaymentStatus.PAID, UserRole.RIDER, false))
                .isInstanceOf(AppException.class)
                .extracting("code").isEqualTo("NOT_ASSIGNED_RIDER");
    }

    @Test
    void cancellationRules_enforceStageAndRole() {
        assertThatCode(() -> OrderStateMachine.validateTransition(
                OrderStatus.PLACED, OrderStatus.CANCELLED, PaymentStatus.PENDING, UserRole.CUSTOMER, false))
                .doesNotThrowAnyException();

        assertThatCode(() -> OrderStateMachine.validateTransition(
                OrderStatus.ACCEPTED, OrderStatus.CANCELLED, PaymentStatus.PAID, UserRole.CUSTOMER, false))
                .doesNotThrowAnyException();

        assertThatThrownBy(() -> OrderStateMachine.validateTransition(
                OrderStatus.READY, OrderStatus.CANCELLED, PaymentStatus.PAID, UserRole.CUSTOMER, false))
                .isInstanceOf(AppException.class)
                .extracting("code").isEqualTo("CANCELLATION_NOT_ALLOWED");

        assertThatCode(() -> OrderStateMachine.validateTransition(
                OrderStatus.READY, OrderStatus.CANCELLED, PaymentStatus.PAID, UserRole.RESTAURANT, false))
                .doesNotThrowAnyException();

        assertThatThrownBy(() -> OrderStateMachine.validateTransition(
                OrderStatus.PICKED_UP, OrderStatus.CANCELLED, PaymentStatus.PAID, UserRole.RESTAURANT, false))
                .isInstanceOf(AppException.class)
                .extracting("code").isEqualTo("CANCELLATION_NOT_ALLOWED");

        assertThatCode(() -> OrderStateMachine.validateTransition(
                OrderStatus.PICKED_UP, OrderStatus.CANCELLED, PaymentStatus.PAID, UserRole.ADMIN, false))
                .doesNotThrowAnyException();
    }

    @Test
    void customerCannotAdvanceToReady() {
        assertThatThrownBy(() -> OrderStateMachine.validateTransition(
                OrderStatus.ACCEPTED, OrderStatus.READY, PaymentStatus.PAID, UserRole.CUSTOMER, false))
                .isInstanceOf(AppException.class)
                .extracting("code").isEqualTo("ROLE_NOT_ALLOWED_FOR_TRANSITION");
    }
}
