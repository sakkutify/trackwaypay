package io.github.sakkutify.trackwaypay;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

@Component
class MerchantRateLimiter {
    private static final RedisScript<Long> RESERVE = RedisScript.of("""
            local count = redis.call('INCR', KEYS[1])
            if count == 1 then
                redis.call('PEXPIRE', KEYS[1], ARGV[1])
            end
            return count
            """, Long.class);

    private final StringRedisTemplate redis;
    private final long limit;
    private final long windowMillis;

    MerchantRateLimiter(StringRedisTemplate redis,
                        @Value("${trackwaypay.rate-limit.requests:60}") long limit,
                        @Value("${trackwaypay.rate-limit.window:60s}") Duration window) {
        if (limit < 1 || window.toMillis() < 1) {
            throw new IllegalArgumentException("Payment rate limit and window must be positive");
        }
        this.redis = redis;
        this.limit = limit;
        this.windowMillis = window.toMillis();
    }

    void reserve(UUID merchantId) {
        reserve("trackwaypay:payment-writes:v1:" + merchantId, limit, windowMillis,
                "Merchant payment write limit exceeded");
    }

    void reserveSharedDemoLinks() {
        reserve("trackwaypay:public-demo-link-requests:v1", 30, Duration.ofMinutes(1).toMillis(),
                "Public demo link limit exceeded");
    }

    private void reserve(String redisKey, long maximum, long window, String exceededMessage) {
        Long count;
        try {
            count = redis.execute(RESERVE, List.of(redisKey),
                    Long.toString(window));
        } catch (DataAccessException exception) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "Payment write limiter unavailable", exception);
        }
        if (count == null) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Payment write limiter unavailable");
        }
        if (count > maximum) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, exceededMessage);
        }
    }
}
