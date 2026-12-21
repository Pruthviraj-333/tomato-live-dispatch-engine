package com.tomato.live.config;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Tag(name = "Health", description = "Liveness and readiness probes")
public class HealthController {

    private final ObjectProvider<JdbcClient> jdbcProvider;
    private final ObjectProvider<RedisConnectionFactory> redisFactoryProvider;

    public HealthController(
            ObjectProvider<JdbcClient> jdbcProvider,
            ObjectProvider<RedisConnectionFactory> redisFactoryProvider
    ) {
        this.jdbcProvider = jdbcProvider;
        this.redisFactoryProvider = redisFactoryProvider;
    }

    @GetMapping("/health")
    @Operation(summary = "Liveness check")
    public Map<String, Object> health() {
        return Map.of(
                "status", "ok",
                "service", "tomato-live",
                "timestamp", Instant.now().toString()
        );
    }

    @GetMapping("/ready")
    @Operation(summary = "Readiness check verifying PostgreSQL and Redis connectivity")
    public ResponseEntity<Map<String, Object>> ready() {
        boolean dbOk = checkPostgres();
        boolean redisOk = checkRedis();
        boolean allOk = dbOk && redisOk;

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", allOk ? "ready" : "degraded");
        body.put("postgres", dbOk ? "up" : "down");
        body.put("redis", redisOk ? "up" : "down");
        body.put("timestamp", Instant.now().toString());

        return ResponseEntity.status(allOk ? HttpStatus.OK : HttpStatus.SERVICE_UNAVAILABLE).body(body);
    }

    private boolean checkPostgres() {
        JdbcClient jdbc = jdbcProvider.getIfAvailable();
        if (jdbc == null) {
            return false;
        }
        try {
            Integer result = jdbc.sql("SELECT 1").query(Integer.class).single();
            return Integer.valueOf(1).equals(result);
        } catch (Exception ex) {
            return false;
        }
    }

    private boolean checkRedis() {
        RedisConnectionFactory factory = redisFactoryProvider.getIfAvailable();
        if (factory == null) {
            return false;
        }
        try (RedisConnection connection = factory.getConnection()) {
            String pong = connection.ping();
            return "PONG".equalsIgnoreCase(pong);
        } catch (Exception ex) {
            return false;
        }
    }
}
