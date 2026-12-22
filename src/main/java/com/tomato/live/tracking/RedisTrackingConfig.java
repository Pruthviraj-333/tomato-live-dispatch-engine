package com.tomato.live.tracking;

import com.tomato.live.common.RedisKeys;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.PatternTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

/**
 * Bridges Redis Pub/Sub pattern {@code track:order:*} to the local {@link TrackingService}
 * so any app instance holding a customer's SSE stream receives real-time updates regardless
 * of which instance ingested the rider ping or dispatch transition.
 */
@Configuration
@ConditionalOnProperty(name = "app.scheduling.enabled", havingValue = "true", matchIfMissing = true)
@ConditionalOnBean(RedisConnectionFactory.class)
public class RedisTrackingConfig {

    private static final Logger log = LoggerFactory.getLogger(RedisTrackingConfig.class);
    private static final String CHANNEL_PREFIX = "track:order:";

    @Bean
    public RedisMessageListenerContainer trackingMessageListenerContainer(
            RedisConnectionFactory connectionFactory,
            TrackingService trackingService
    ) {
        RedisMessageListenerContainer container = new RedisMessageListenerContainer();
        container.setConnectionFactory(connectionFactory);
        container.addMessageListener(
                (MessageListener) (Message message, byte[] pattern) -> onMessage(message, trackingService),
                new PatternTopic(RedisKeys.TRACK_ORDER_PATTERN)
        );
        return container;
    }

    static void onMessage(Message message, TrackingService trackingService) {
        String channel = new String(message.getChannel(), StandardCharsets.UTF_8);
        UUID orderId = extractOrderId(channel);
        if (orderId == null) {
            return;
        }
        String payload = new String(message.getBody(), StandardCharsets.UTF_8);
        try {
            trackingService.handlePubSubMessage(orderId, payload);
        } catch (Exception ex) {
            log.warn("Error handling tracking Pub/Sub event for order {}", orderId, ex);
        }
    }

    static UUID extractOrderId(String channel) {
        if (channel == null || !channel.startsWith(CHANNEL_PREFIX)) {
            return null;
        }
        String rawId = channel.substring(CHANNEL_PREFIX.length());
        try {
            return UUID.fromString(rawId);
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }
}
