package dev.jpm.build.impl;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ToolsAheadTest {
    @Test
    void loadsSeveralAtATimeAndEachOnce() {
        CountDownLatch both = new CountDownLatch(2);
        AtomicInteger met = new AtomicInteger();
        Runnable meet = () -> {
            both.countDown();
            try {
                if (both.await(20, TimeUnit.SECONDS)) met.incrementAndGet();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        try (ToolsAhead ahead = new ToolsAhead()) {
            ahead.start("a", meet);
            ahead.start("a", meet);
            ahead.start("b", meet);
            ahead.await("a");
            ahead.await("b");
        }
        assertEquals(2, met.get());
    }

    @Test
    void aFailureIsLeftToWhoNeedsTheTools() {
        try (ToolsAhead ahead = new ToolsAhead()) {
            ahead.start("a", () -> {
                throw new IllegalStateException("no such version");
            });
            assertDoesNotThrow(() -> ahead.await("a"));
            assertDoesNotThrow(() -> ahead.await("never started"));
        }
    }

    @Test
    void closingEndsWhatStillLoads() throws InterruptedException {
        CountDownLatch started = new CountDownLatch(1), ended = new CountDownLatch(1);
        try (ToolsAhead ahead = new ToolsAhead()) {
            ahead.start("a", () -> {
                started.countDown();
                try {
                    Thread.sleep(60_000);
                } catch (InterruptedException e) {
                    ended.countDown();
                }
            });
            assertTrue(started.await(20, TimeUnit.SECONDS));
        }
        assertTrue(ended.await(20, TimeUnit.SECONDS));
    }
}
