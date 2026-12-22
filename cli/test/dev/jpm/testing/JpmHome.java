package dev.jpm.testing;

import dev.jpm.util.Fs;
import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.BeforeEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.parallel.ExecutionMode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Gives every test its own empty jpm home (the {@code jpm.home} system property), so no test reads or writes
 * {@code ~/.jpm}, and restores the previous value afterwards. It is registered for all tests through
 * {@code test/assets/META-INF/services}; a test may still point {@code jpm.home} somewhere else.
 *
 * <p>It also puts an empty directory in place of Maven Central (the {@code jpm.mavenCentral} system property), so a
 * test that resolves from its own {@link TestRepo} does not ask the real Maven Central first: only tests tagged
 * {@code live} reach the network. A test that needs Central's files publishes them to a {@link TestRepo} and points
 * {@code jpm.mavenCentral} at it.
 *
 * <p>A test class that runs its tests concurrently ({@code @Execution(CONCURRENT)}, the end-to-end tests) is left
 * alone: the property is the whole JVM's, so concurrent tests would set and restore it over each other, and the
 * jpm processes those tests start get their own home through {@code JPM_HOME} anyway.
 */
public final class JpmHome implements BeforeEachCallback, AfterEachCallback {
    /**
     * The home of the jpm that runs the tests, read before any test changes {@code jpm.home}.
     */
    private static final Path OUTER = Fs.home();

    private static final ExtensionContext.Namespace NS = ExtensionContext.Namespace.create(JpmHome.class);

    /**
     * The Maven cache of the jpm running the tests: it holds the test frameworks jpm's own tests use.
     */
    public static Path outerRepository() {
        return OUTER.resolve("repository");
    }

    private static boolean concurrent(ExtensionContext context) {
        return context.getTestClass()
                .map(c -> c.getAnnotation(org.junit.jupiter.api.parallel.Execution.class))
                .map(e -> e.value() == ExecutionMode.CONCURRENT)
                .orElse(false);
    }

    private static boolean live(ExtensionContext context) {
        return context.getTags().contains("live");
    }

    @Override
    public void beforeEach(ExtensionContext context) throws IOException {
        if (concurrent(context)) return;
        Path dir = Files.createTempDirectory("jpm-home");
        context.getStore(NS).put("previous", System.getProperty("jpm.home", ""));
        context.getStore(NS).put("dir", dir);
        System.setProperty("jpm.home", dir.toString());
        if (live(context)) return;
        Path central = Files.createTempDirectory("no-maven-central");
        context.getStore(NS).put("previousCentral", System.getProperty("jpm.mavenCentral", ""));
        context.getStore(NS).put("central", central);
        System.setProperty("jpm.mavenCentral", central.toUri().toString());
    }

    @Override
    public void afterEach(ExtensionContext context) {
        if (concurrent(context)) return;
        String previous = context.getStore(NS).get("previous", String.class);
        if (previous == null || previous.isEmpty()) System.clearProperty("jpm.home");
        else System.setProperty("jpm.home", previous);
        String previousCentral = context.getStore(NS).get("previousCentral", String.class);
        if (previousCentral != null) {
            if (previousCentral.isEmpty()) System.clearProperty("jpm.mavenCentral");
            else System.setProperty("jpm.mavenCentral", previousCentral);
        }
        Path dir = context.getStore(NS).get("dir", Path.class);
        if (dir != null) Fs.deleteTree(dir);
        Path central = context.getStore(NS).get("central", Path.class);
        if (central != null) Fs.deleteTree(central);
    }
}
