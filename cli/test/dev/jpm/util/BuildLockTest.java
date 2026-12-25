package dev.jpm.util;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(60)
class BuildLockTest {
    @Test
    void theHolderTakesItAgainAndTellsItsChildren(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("locks/build.lock"), real = dir.toRealPath().resolve("locks/build.lock");
        assertTrue(BuildLock.childEnv().isEmpty());
        String held = BuildLock.hold(
                file,
                "app",
                () -> BuildLock.hold(file, "app", () -> BuildLock.childEnv().get(BuildLock.HELD))
        );
        assertTrue(List.of(held.split(File.pathSeparator)).contains(real.toString()), held);
        assertTrue(BuildLock.childEnv().isEmpty(), "and frees it");
        assertTrue(Files.exists(file));
    }

    @Test
    void onlyALockThatIsNamedIsInherited(@TempDir Path dir) {
        Path a = dir.resolve("a.lock"), b = dir.resolve("b.lock");
        assertTrue(BuildLock.inherited(b + File.pathSeparator + a, a));
        assertFalse(BuildLock.inherited(b.toString(), a));
        assertFalse(BuildLock.inherited(null, a));
    }

    @Test
    void oneThreadAtATimeAndAFailureFreesIt(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("build.lock");
        assertThrows(IllegalStateException.class, () -> BuildLock.hold(file, "app", () -> {
            throw new IllegalStateException();
        }));
        AtomicInteger inside = new AtomicInteger(), most = new AtomicInteger();
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < 8; i++)
            threads.add(
                    Thread.ofPlatform().start(() -> BuildLock.hold(file, "app", () -> {
                        most.accumulateAndGet(inside.incrementAndGet(), Math::max);
                        Thread.yield ();
                        return inside.decrementAndGet();
                    }))
            );
        for (Thread t : threads) t.join();
        assertEquals(1, most.get());
    }

    @Test
    void namesTheProcessThatHoldsIt(@TempDir Path dir) {
        Path file = dir.resolve("build.lock");
        assertEquals("", BuildLock.holder(file));
        assertEquals(
                " (PID " + ProcessHandle.current().pid() + ")",
                BuildLock.hold(file, "app", () -> BuildLock.holder(file))
        );
        assertEquals("", BuildLock.holder(file), "and no longer once it is free");
        Fs.write(file, Long.toString(Long.MAX_VALUE));
        assertEquals("", BuildLock.holder(file), "a jpm that was killed leaves its id");
    }

    @Test
    void worksWithoutALockWhereNoneCanBeMade(@TempDir Path dir) {
        Fs.write(dir.resolve("file"), "");
        assertEquals("built", BuildLock.hold(dir.resolve("file/build.lock"), "app", () -> "built"));
    }
}
