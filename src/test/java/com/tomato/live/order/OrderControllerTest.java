package com.tomato.live.order;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.tomato.live.auth.AuthenticatedUser;
import com.tomato.live.auth.JwtService;
import com.tomato.live.auth.UserRole;
import com.tomato.live.common.AppException;
import com.tomato.live.common.GlobalExceptionHandler;
import com.tomato.live.config.AppProperties;
import com.tomato.live.config.SecurityConfig;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(controllers = OrderController.class)
@Import({SecurityConfig.class, GlobalExceptionHandler.class, JwtService.class})
@EnableConfigurationProperties(AppProperties.class)
@ActiveProfiles("test")
class OrderControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JwtService jwtService;

    @MockitoBean
    private OrderService orderService;

    private String tokenFor(UserRole role) {
        UUID id = UUID.randomUUID();
        return jwtService.issueToken(new AuthenticatedUser(id, role.toJson() + "@test.local", role, id));
    }

    private OrderDtos.OrderResponse sampleOrder(UUID orderId, UUID restaurantId, OrderStatus status) {
        return new OrderDtos.OrderResponse(
                orderId,
                status,
                new BigDecimal("250.00"),
                PaymentStatus.PENDING,
                new BigDecimal("250.00"),
                new BigDecimal("1.00"),
                UUID.randomUUID(),
                restaurantId,
                null,
                List.of(new OrderDtos.OrderItemResponse("Dosa", 2, new BigDecimal("125.00"))),
                new OrderDtos.GeoPoint(12.97, 77.59),
                new OrderDtos.GeoPoint(12.98, 77.60),
                null,
                null,
                null,
                Instant.now(),
                null, null, null, null, null,
                List.of()
        );
    }

    @Test
    void createOrder_requiresAuthentication() throws Exception {
        mockMvc.perform(post("/api/orders")
                        .header("Idempotency-Key", "k-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"restaurant_id\":\"" + UUID.randomUUID() + "\",\"total\":250}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("UNAUTHORIZED"));
    }

    @Test
    void createOrder_requiresIdempotencyKeyHeader() throws Exception {
        mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + tokenFor(UserRole.CUSTOMER))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"restaurant_id\":\"" + UUID.randomUUID() + "\",\"total\":250}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("MISSING_HEADER"));
    }

    @Test
    void createOrder_forbidsNonCustomerRole() throws Exception {
        mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + tokenFor(UserRole.RIDER))
                        .header("Idempotency-Key", "k-2")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"restaurant_id\":\"" + UUID.randomUUID() + "\",\"total\":250}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("FORBIDDEN"));
    }

    @Test
    void createOrder_returns201Then200OnIdempotentReplay() throws Exception {
        UUID orderId = UUID.randomUUID();
        UUID restId = UUID.randomUUID();
        OrderDtos.OrderResponse response = sampleOrder(orderId, restId, OrderStatus.PLACED);
        String token = tokenFor(UserRole.CUSTOMER);

        when(orderService.createOrder(any(), eq("idem-abc"), any()))
                .thenReturn(new OrderDtos.CreateOrderResult(response, false))
                .thenReturn(new OrderDtos.CreateOrderResult(response, true));

        String payload = "{\"restaurant_id\":\"" + restId + "\",\"total\":250}";

        mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + token)
                        .header("Idempotency-Key", "idem-abc")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").value(orderId.toString()))
                .andExpect(jsonPath("$.status").value("PLACED"))
                .andExpect(jsonPath("$.total").value(250.00));

        mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + token)
                        .header("Idempotency-Key", "idem-abc")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Idempotent-Replay", "true"))
                .andExpect(jsonPath("$.id").value(orderId.toString()));
    }

    @Test
    void getOrder_returnsIdStatusAndTotal() throws Exception {
        UUID orderId = UUID.randomUUID();
        UUID restId = UUID.randomUUID();
        when(orderService.getOrder(eq(orderId), any())).thenReturn(sampleOrder(orderId, restId, OrderStatus.READY));

        mockMvc.perform(get("/api/orders/" + orderId)
                        .header("Authorization", "Bearer " + tokenFor(UserRole.CUSTOMER)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(orderId.toString()))
                .andExpect(jsonPath("$.status").value("READY"))
                .andExpect(jsonPath("$.total").value(250.00));
    }

    @Test
    void updateStatus_returns409OnIllegalTransition() throws Exception {
        UUID orderId = UUID.randomUUID();
        when(orderService.updateStatus(eq(orderId), any(), any()))
                .thenThrow(AppException.conflict("INVALID_STATE_TRANSITION", "Cannot transition order from PLACED to READY"));

        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", "Bearer " + tokenFor(UserRole.RESTAURANT))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"READY\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("INVALID_STATE_TRANSITION"))
                .andExpect(jsonPath("$.error.request_id").exists());
    }
}
