package com.tomato.live.dispatch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.tomato.live.common.RedisKeys;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.core.StreamOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;

class DispatchQueueAndWorkerTest {

    @Test
    void isBusyGroup_detectsNestedBusyGroupMessage() {
        RuntimeException nested = new RuntimeException("outer", new IllegalStateException("BUSYGROUP Consumer Group name already exists"));
        assertThat(DispatchQueueSupport.isBusyGroup(nested)).isTrue();
        assertThat(DispatchQueueSupport.isBusyGroup(new RuntimeException("WRONGTYPE"))).isFalse();
    }

    @SuppressWarnings("unchecked")
    @Test
    void acquireAndReleaseLease_usesNxTtlAndAtomicCompareDelete() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(valueOps);

        UUID orderId = UUID.randomUUID();
        when(valueOps.setIfAbsent(eq(RedisKeys.dispatchLock(orderId)), any(), eq(Duration.ofSeconds(5))))
                .thenReturn(Boolean.TRUE)
                .thenReturn(Boolean.FALSE);

        DispatchQueueSupport support = new DispatchQueueSupport(redis);
        Optional<String> token = support.acquireOrderLease(orderId, Duration.ofSeconds(5));
        assertThat(token).isPresent();
        assertThat(support.acquireOrderLease(orderId, Duration.ofSeconds(5))).isEmpty();

        support.releaseOrderLease(orderId, token.get());
        verify(redis).execute(any(RedisScript.class), eq(List.of(RedisKeys.dispatchLock(orderId))), eq(token.get()));
    }

    @SuppressWarnings("unchecked")
    @Test
    void processRecord_acknowledgesOnSuccessAndLeavesUnackedOnException() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        StreamOperations<String, Object, Object> streamOps = mock(StreamOperations.class);
        DispatchQueueSupport queueSupport = mock(DispatchQueueSupport.class);
        DispatchService dispatchService = mock(DispatchService.class);
        when(redis.opsForStream()).thenReturn(streamOps);

        UUID okOrder = UUID.randomUUID();
        UUID failOrder = UUID.randomUUID();
        UUID lockedOrder = UUID.randomUUID();

        MapRecord<String, Object, Object> okRecord = MapRecord.create(
                RedisKeys.DISPATCH_STREAM, Map.<Object, Object>of("order_id", okOrder.toString())
        ).withId(RecordId.of("1-0"));
        MapRecord<String, Object, Object> failRecord = MapRecord.create(
                RedisKeys.DISPATCH_STREAM, Map.<Object, Object>of("order_id", failOrder.toString())
        ).withId(RecordId.of("2-0"));
        MapRecord<String, Object, Object> lockedRecord = MapRecord.create(
                RedisKeys.DISPATCH_STREAM, Map.<Object, Object>of("order_id", lockedOrder.toString())
        ).withId(RecordId.of("3-0"));

        when(dispatchService.dispatchOrder(okOrder)).thenReturn(DispatchService.DispatchOutcome.OFFERED);
        when(dispatchService.dispatchOrder(failOrder)).thenThrow(new RuntimeException("transient db error"));
        when(dispatchService.dispatchOrder(lockedOrder)).thenReturn(DispatchService.DispatchOutcome.LOCKED_BY_OTHER);

        DispatchWorker worker = new DispatchWorker(redis, queueSupport, dispatchService);

        worker.processRecord(okRecord);
        verify(streamOps).acknowledge(RedisKeys.DISPATCH_STREAM, RedisKeys.DISPATCH_GROUP, RecordId.of("1-0"));

        worker.processRecord(failRecord);
        verify(streamOps, never()).acknowledge(RedisKeys.DISPATCH_STREAM, RedisKeys.DISPATCH_GROUP, RecordId.of("2-0"));

        worker.processRecord(lockedRecord);
        verify(queueSupport).scheduleRetry(eq(lockedOrder), any(Instant.class));
        verify(streamOps).acknowledge(RedisKeys.DISPATCH_STREAM, RedisKeys.DISPATCH_GROUP, RecordId.of("3-0"));
    }
}
