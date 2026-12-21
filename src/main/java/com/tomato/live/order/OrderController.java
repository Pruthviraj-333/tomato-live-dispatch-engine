package com.tomato.live.order;

import com.tomato.live.auth.AuthenticatedUser;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/orders")
@SecurityRequirement(name = "bearerAuth")
@Tag(name = "Orders", description = "Idempotent order creation, status state machine, and retrieval")
public class OrderController {

    private final OrderService orderService;

    public OrderController(OrderService orderService) {
        this.orderService = orderService;
    }

    @PostMapping
    @PreAuthorize("hasAnyRole('CUSTOMER', 'ADMIN')")
    @Operation(summary = "Create an order idempotently using Idempotency-Key")
    public ResponseEntity<OrderDtos.OrderResponse> createOrder(
            @AuthenticationPrincipal AuthenticatedUser user,
            @Parameter(description = "Unique client key ensuring duplicate retries create only one order", required = true)
            @RequestHeader(value = "Idempotency-Key") String idempotencyKey,
            @Valid @RequestBody OrderDtos.CreateOrderRequest request
    ) {
        OrderDtos.CreateOrderResult result = orderService.createOrder(user, idempotencyKey, request);
        ResponseEntity.BodyBuilder builder = ResponseEntity
                .status(result.replayed() ? HttpStatus.OK : HttpStatus.CREATED);
        if (result.replayed()) {
            builder.header("X-Idempotent-Replay", "true");
        }
        return builder.body(result.order());
    }

    @GetMapping
    @Operation(summary = "List orders visible to the authenticated actor")
    public List<OrderDtos.OrderResponse> listOrders(
            @AuthenticationPrincipal AuthenticatedUser user,
            @RequestParam(defaultValue = "50") int limit
    ) {
        return orderService.listOrders(user, limit);
    }

    @GetMapping("/{id}")
    @Operation(summary = "Get order details and status event timeline")
    public OrderDtos.OrderResponse getOrder(
            @PathVariable UUID id,
            @AuthenticationPrincipal AuthenticatedUser user
    ) {
        return orderService.getOrder(id, user);
    }

    @PostMapping("/{id}/status")
    @Operation(summary = "Transition an order status following legal state machine and role rules")
    public OrderDtos.OrderResponse updateStatus(
            @PathVariable UUID id,
            @Valid @RequestBody OrderDtos.UpdateOrderStatusRequest request,
            @AuthenticationPrincipal AuthenticatedUser user
    ) {
        return orderService.updateStatus(id, request, user);
    }
}
