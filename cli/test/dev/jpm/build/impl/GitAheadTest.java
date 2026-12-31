package dev.jpm.build.impl;

import dev.jpm.util.JpmException;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GitAheadTest {
    private final List<String> said = new ArrayList<>();

    @Test
    void whatIsSaidComesInTheOrderOfTheWaiting() throws InterruptedException {
        CountDownLatch last = new CountDownLatch(1);
        try (GitAhead ahead = new GitAhead()) {
            GitAhead.Build base = ahead.start(this, "base", List.of(), say -> {
                say.accept(() -> said.add("base"));
                return Path.of("base.jar");
            });
            GitAhead.Build other = ahead.start(this, "other", List.of(), say -> {
                say.accept(() -> said.add("other"));
                last.countDown();
                return Path.of("other.jar");
            });
            GitAhead.Build top = ahead.start(this, "top", List.of(base), say -> {
                say.accept(() -> said.add("top on " + base.jar()));
                return Path.of("top.jar");
            });
            assertTrue(last.await(20, TimeUnit.SECONDS));
            assertEquals(List.of(), said);
            assertEquals(Path.of("top.jar"), ahead.await(top));
            assertEquals(Path.of("base.jar"), ahead.await(base));
            assertEquals(Path.of("other.jar"), ahead.await(other));
        }
        assertEquals(List.of("base", "top on base.jar", "other"), said);
    }

    @Test
    void aFailureReachesThoseThatNeedItAfterWhatItSaid() {
        try (GitAhead ahead = new GitAhead()) {
            GitAhead.Build base = ahead.start(this, "base", List.of(), say -> {
                say.accept(() -> said.add("error"));
                throw new JpmException("base: compilation failed");
            });
            GitAhead.Build top = ahead.start(this, "top", List.of(base), say -> base.jar());
            JpmException e = assertThrows(JpmException.class, () -> ahead.await(top));
            assertEquals("base: compilation failed", e.getMessage());
            assertEquals(List.of("error"), said);
        }
    }

    @Test
    void anotherOwnerOnlyWaits() {
        try (GitAhead ahead = new GitAhead()) {
            GitAhead.Build b = ahead.start(this, "lib", List.of(), say -> Path.of("lib.jar"));
            assertSame(b, ahead.of(this, "lib"));
            assertNull(ahead.of("another", "lib"));
            assertTrue(ahead.started("lib"));
            ahead.finish("lib");
            ahead.finish("unknown");
        }
    }
}
