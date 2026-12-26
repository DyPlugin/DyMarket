package dev.dymarket.economy;

import org.junit.jupiter.api.Test;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

class RateLimiterTest {
    @Test void theLimitStaysWhenThePlayerRejoins() {
        AtomicLong now = new AtomicLong(1_000);
        RateLimiter limiter = new RateLimiter(now::get);
        UUID player = UUID.randomUUID();
        for (int i = 0; i < 3; i++) assertTrue(limiter.tryAcquire(player, "pay", 3));
        assertFalse(limiter.tryAcquire(player, "pay", 3));
        limiter.prune();
        assertFalse(limiter.tryAcquire(player, "pay", 3), "leaving and joining again does not reset the limit");
        now.addAndGet(20_000);
        assertTrue(limiter.tryAcquire(player, "pay", 3), "one more after 20 seconds");
        assertFalse(limiter.tryAcquire(player, "pay", 3));
        now.addAndGet(60_001);
        limiter.prune();
        for (int i = 0; i < 3; i++) assertTrue(limiter.tryAcquire(player, "pay", 3));
        assertTrue(limiter.tryAcquire(player, "pay", 0), "0 means no limit");
    }
}
