package com.javatechie.modulithallocationservice.chatallocation.api;

import java.util.Map;
import java.util.OptionalInt;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * SEC-4: a token bucket per (limit name, tenant). A bucket holds one second's worth of requests, so a quiet tenant can
 * burst briefly and a busy one is held to the sustained rate. The map holds one small object per tenant that has ever
 * called, which is bounded by the number of tenants.
 */
final class RateLimiter {

    private final LongSupplier nanoClock;
    private final Map<String, Bucket> buckets = new ConcurrentHashMap<>();

    RateLimiter(LongSupplier nanoClock) {
        this.nanoClock = nanoClock;
    }

    /**
     * Takes one token.
     *
     * @return empty when the request may proceed, otherwise the whole seconds to put in Retry-After
     */
    OptionalInt tryAcquire(String limit, long tenantId, double perSecond) {
        Bucket bucket = buckets.computeIfAbsent(limit + ':' + tenantId, key -> new Bucket(perSecond, nanoClock.getAsLong()));
        return bucket.take(perSecond, nanoClock.getAsLong());
    }

    private static final class Bucket {
        private double tokens;
        private long lastNanos;

        Bucket(double capacity, long nowNanos) {
            this.tokens = Math.max(1, capacity);
            this.lastNanos = nowNanos;
        }

        synchronized OptionalInt take(double perSecond, long nowNanos) {
            double capacity = Math.max(1, perSecond);
            tokens = Math.min(capacity, tokens + (nowNanos - lastNanos) / 1_000_000_000.0 * perSecond);
            lastNanos = nowNanos;
            if (tokens >= 1) {
                tokens -= 1;
                return OptionalInt.empty();
            }
            return OptionalInt.of((int) Math.max(1, Math.ceil((1 - tokens) / perSecond)));
        }
    }
}
