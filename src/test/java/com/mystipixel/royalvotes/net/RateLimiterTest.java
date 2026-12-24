package com.mystipixel.royalvotes.net;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RateLimiterTest {

    private final AtomicLong now = new AtomicLong(5_000_000);

    @Test
    void aKeyMaySpendItsPermitsAtOnceAndThenWaits() {
        RateLimiter<String> limiter = new RateLimiter<>(3, 60_000, 100, now::get);
        for (int i = 0; i < 3; i++) {
            assertTrue(limiter.tryAcquire("a"));
        }
        assertFalse(limiter.tryAcquire("a"));
        assertTrue(limiter.tryAcquire("b"), "one key's use must not cost another");
    }

    @Test
    void permitsComeBackEvenlyOverTheWindow() {
        RateLimiter<String> limiter = new RateLimiter<>(3, 60_000, 100, now::get);
        for (int i = 0; i < 3; i++) {
            limiter.tryAcquire("a");
        }
        now.addAndGet(19_000);
        assertFalse(limiter.tryAcquire("a"));
        now.addAndGet(1_000);
        assertTrue(limiter.tryAcquire("a"));
        assertFalse(limiter.tryAcquire("a"));
        now.addAndGet(600_000);
        for (int i = 0; i < 3; i++) {
            assertTrue(limiter.tryAcquire("a"));
        }
        assertFalse(limiter.tryAcquire("a"), "an idle key must not bank more than its permits");
    }

    // refused attempts earn nothing back by themselves, so hammering does not keep a key locked out
    // longer than the window, nor let it through sooner
    @Test
    void refusedAttemptsDoNotChangeWhenTheNextPermitArrives() {
        RateLimiter<String> limiter = new RateLimiter<>(1, 10_000, 100, now::get);
        assertTrue(limiter.tryAcquire("a"));
        for (int i = 0; i < 9; i++) {
            now.addAndGet(1_000);
            assertFalse(limiter.tryAcquire("a"));
        }
        now.addAndGet(1_000);
        assertTrue(limiter.tryAcquire("a"));
    }

    @Test
    void trackedKeysAreBounded() {
        RateLimiter<Integer> limiter = new RateLimiter<>(1, 10_000, 50, now::get);
        for (int i = 0; i < 500; i++) {
            assertTrue(limiter.tryAcquire(i));
        }
        assertEquals(50, limiter.tracked());
        assertFalse(limiter.tryAcquire(0), "keys tracked before the map filled are still limited");
        now.addAndGet(10_000);
        assertTrue(limiter.tryAcquire(1000));
        assertEquals(1, limiter.tracked(), "refilled keys should have been forgotten");
    }
}
