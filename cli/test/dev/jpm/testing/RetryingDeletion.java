package dev.jpm.testing;

import org.junit.jupiter.api.extension.AnnotatedElementContext;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.io.TempDirDeletionStrategy;

import java.io.IOException;
import java.nio.file.Path;

/**
 * Deletes a {@code @TempDir} the standard way, and tries again for up to ten seconds while that fails. On Windows a
 * folder stays in use for a moment after the processes in it have exited (their console host, a virus scanner
 * reading new files), so the end-to-end tests, which stop the processes they started and wait for them, could
 * still fail to delete their folders. A process that keeps running fails the test as before, ten seconds later.
 * It is the default strategy for all tests through {@code test/assets/junit-platform.properties}.
 */
public final class RetryingDeletion implements TempDirDeletionStrategy {
    private static final long TIMEOUT_MILLIS = 10_000;

    @Override
    @SuppressWarnings("BusyWait")
    public DeletionResult delete(Path dir, AnnotatedElementContext element, ExtensionContext context)
            throws IOException {
        long until = System.currentTimeMillis() + TIMEOUT_MILLIS;
        while (true) {
            DeletionResult result = Standard.INSTANCE.delete(dir, element, context);
            if (result.isSuccessful() || System.currentTimeMillis() >= until) return result;
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return result;
            }
        }
    }
}
