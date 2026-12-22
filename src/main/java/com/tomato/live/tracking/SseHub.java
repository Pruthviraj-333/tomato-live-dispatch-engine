package com.tomato.live.tracking;

import com.tomato.live.config.AppProperties;
import java.io.IOException;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * In-memory registry of active SSE connections grouped by orderId.
 * Each emitter is wrapped in a synchronized session so heartbeat pings and
 * Redis Pub/Sub broadcasts never interleave bytes on the same HTTP stream.
 */
@Component
public class SseHub {

    private static final Logger log = LoggerFactory.getLogger(SseHub.class);
    private static final long DEFAULT_SSE_TIMEOUT_MS = 300_000L;

    private final ConcurrentHashMap<UUID, CopyOnWriteArraySet<EmitterSession>> sessionsByOrder = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, OrderRouteContext> contextsByOrder = new ConcurrentHashMap<>();
    private final long sseTimeoutMs;

    public SseHub(AppProperties properties) {
        this.sseTimeoutMs = (properties.tracking() != null && properties.tracking().sseTimeoutMs() > 0)
                ? properties.tracking().sseTimeoutMs()
                : DEFAULT_SSE_TIMEOUT_MS;
    }

    public SseEmitter register(UUID orderId, OrderRouteContext context, TrackingDtos.TrackingEvent initialSnapshot) {
        SseEmitter emitter = new SseEmitter(sseTimeoutMs);
        EmitterSession session = new EmitterSession(emitter);

        contextsByOrder.put(orderId, context);
        sessionsByOrder.computeIfAbsent(orderId, id -> new CopyOnWriteArraySet<>()).add(session);

        Runnable cleanup = () -> removeSession(orderId, session);
        emitter.onCompletion(cleanup);
        emitter.onTimeout(() -> {
            session.markClosed();
            emitter.complete();
            cleanup.run();
        });
        emitter.onError(ex -> {
            session.markClosed();
            cleanup.run();
        });

        boolean sent = session.sendEvent(initialSnapshot.type(), initialSnapshot);
        if (!sent) {
            removeSession(orderId, session);
        }
        return emitter;
    }

    public boolean hasSubscribers(UUID orderId) {
        Set<EmitterSession> sessions = sessionsByOrder.get(orderId);
        return sessions != null && !sessions.isEmpty();
    }

    public OrderRouteContext getContext(UUID orderId) {
        return contextsByOrder.get(orderId);
    }

    public void putContext(UUID orderId, OrderRouteContext context) {
        if (hasSubscribers(orderId)) {
            contextsByOrder.put(orderId, context);
        }
    }

    public int broadcast(UUID orderId, String eventName, Object payload) {
        Set<EmitterSession> sessions = sessionsByOrder.get(orderId);
        if (sessions == null || sessions.isEmpty()) {
            return 0;
        }
        int delivered = 0;
        for (EmitterSession session : sessions) {
            if (session.sendEvent(eventName, payload)) {
                delivered++;
            } else {
                removeSession(orderId, session);
            }
        }
        return delivered;
    }

    public void completeOrder(UUID orderId) {
        Set<EmitterSession> removed = sessionsByOrder.remove(orderId);
        contextsByOrder.remove(orderId);
        if (removed == null || removed.isEmpty()) {
            return;
        }
        for (EmitterSession session : removed) {
            session.complete();
        }
    }

    @Scheduled(fixedDelayString = "${app.tracking.heartbeat-interval-ms:15000}")
    public void sendHeartbeats() {
        for (UUID orderId : List.copyOf(sessionsByOrder.keySet())) {
            Set<EmitterSession> sessions = sessionsByOrder.get(orderId);
            if (sessions == null || sessions.isEmpty()) {
                continue;
            }
            for (EmitterSession session : sessions) {
                if (!session.sendKeepalive()) {
                    removeSession(orderId, session);
                }
            }
        }
    }

    public int activeOrderCount() {
        return sessionsByOrder.size();
    }

    public int activeConnectionCount() {
        return sessionsByOrder.values().stream().mapToInt(Set::size).sum();
    }

    private void removeSession(UUID orderId, EmitterSession session) {
        sessionsByOrder.computeIfPresent(orderId, (id, set) -> {
            set.remove(session);
            if (set.isEmpty()) {
                contextsByOrder.remove(id);
                return null;
            }
            return set;
        });
    }

    private static final class EmitterSession {
        private final SseEmitter emitter;
        private final AtomicBoolean closed = new AtomicBoolean(false);

        private EmitterSession(SseEmitter emitter) {
            this.emitter = emitter;
        }

        private synchronized boolean sendEvent(String eventName, Object payload) {
            if (closed.get()) {
                return false;
            }
            try {
                emitter.send(SseEmitter.event().name(eventName).data(payload));
                return true;
            } catch (IOException | IllegalStateException ex) {
                closed.set(true);
                safeComplete();
                log.debug("SSE client disconnected during {} event", eventName);
                return false;
            }
        }

        private synchronized boolean sendKeepalive() {
            if (closed.get()) {
                return false;
            }
            try {
                emitter.send(SseEmitter.event().comment("keepalive"));
                return true;
            } catch (IOException | IllegalStateException ex) {
                closed.set(true);
                safeComplete();
                return false;
            }
        }

        private synchronized void complete() {
            if (closed.compareAndSet(false, true)) {
                safeComplete();
            }
        }

        private void markClosed() {
            closed.set(true);
        }

        private void safeComplete() {
            try {
                emitter.complete();
            } catch (Exception ignored) {
                // Already completed or client disconnected.
            }
        }
    }
}
