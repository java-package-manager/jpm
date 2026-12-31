package dev.jpm.maven;

import com.sun.net.httpserver.HttpServer;
import dev.jpm.util.JpmException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Listing the versions of a module asks each repository once a day, also when it does not have the module.
 */
class VersionListingTest {
    private HttpServer server;
    private ExecutorService threads;
    private String base;

    /**
     * What the repositories answer: a version, a status, or nothing for 404.
     */
    private final Map<String, String> answers = new ConcurrentHashMap<>();

    private final AtomicInteger requests = new AtomicInteger();
    private CountDownLatch together = new CountDownLatch(0);
    private volatile boolean metTogether = true;

    @BeforeEach
    void start() throws IOException {
        MavenRepo.forgetFailedRepositories();
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        threads = Executors.newCachedThreadPool();
        server.setExecutor(threads);
        server.createContext("/", ex -> {
            requests.incrementAndGet();
            together.countDown();
            try {
                if (!together.await(10, TimeUnit.SECONDS)) metTogether = false;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            String answer = answers.get(ex.getRequestURI().getPath().split("/")[1]);
            boolean status = answer != null && answer.matches("\\d{3}");
            byte[] body = answer == null || status
                    ? new byte[0]
                    : ("<version>" + answer + "</version>").getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(
                    answer == null ? 404 : status ? Integer.parseInt(answer) : 200,
                    body.length == 0 ? -1 : body.length
            );
            try (OutputStream out = ex.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();
        base = "http://" + server.getAddress().getHostString() + ":" + server.getAddress().getPort() + "/";
    }

    @AfterEach
    void stop() {
        server.stop(0);
        threads.shutdownNow();
    }

    private List<String> versions(String artifact, boolean refresh) {
        MavenRepo r = new MavenRepo(List.of(base + "one", base + "two", base + "three"), true);
        r.setRefreshMetadata(refresh);
        return r.versions("g", artifact).stream().map(Object::toString).toList();
    }

    @Test
    void aRepositoryWithoutTheModuleIsNotAskedAgain() {
        answers.put("two", "1.0");
        assertEquals(List.of("1.0"), versions("absent", false));
        assertEquals(3, requests.getAndSet(0));
        assertEquals(List.of("1.0"), versions("absent", false));
        assertEquals(0, requests.get());

        answers.put("three", "2.0");
        assertEquals(List.of("1.0", "2.0"), versions("absent", true), "jpm update asks all of them");
    }

    @Test
    void onlyTheServersTheLockNamesAreAsked() {
        String far = "http://localhost:" + server.getAddress().getPort() + "/";
        assertTrue(!far.equals(base), base);
        MavenRepo r = new MavenRepo(List.of(far + "far", base + "releases", base + "snapshots"), true);
        r.setRefreshMetadata(true);
        r.prefer("g", "lib", "3.0", base + "releases");
        r.prefer("g", "moved", "3.0", base + "releases");
        r.askOnlyLockedServers();
        answers.putAll(Map.of("releases", "3.0", "snapshots", "4.0-alpha", "far", "5.0"));
        assertEquals("[3.0, 4.0-alpha]", r.versions("g", "lib").toString());
        assertEquals(2, requests.getAndSet(0));
        assertEquals("[3.0, 4.0-alpha, 5.0]", r.versionsEverywhere("g", "lib").toString());
        assertEquals("[3.0, 4.0-alpha, 5.0]", r.versions("g", "unlocked").toString());

        answers.remove("releases");
        answers.remove("snapshots");
        assertEquals("[5.0]", r.versions("g", "moved").toString(), "the locked server does not have it any more");
    }

    @Test
    void aModuleNobodyHadIsLookedForAgain() {
        JpmException e = assertThrows(JpmException.class, () -> versions("new", false));
        assertTrue(e.getMessage().contains("Could not find g:new"), e.getMessage());
        answers.put("one", "1.0");
        assertEquals(List.of("1.0"), versions("new", false));
    }

    @Test
    void aRepositoryThatFailsIsAskedAgain() {
        answers.put("one", "1.0");
        answers.put("two", "403");
        assertEquals(List.of("1.0"), versions("failing", false));
        answers.put("two", "2.0");
        assertEquals(List.of("1.0", "2.0"), versions("failing", false));
    }

    @Test
    void repositoriesAreAskedAtTheSameTime() {
        answers.put("one", "1.0");
        together = new CountDownLatch(3);
        assertEquals(List.of("1.0"), versions("parallel", false));
        assertTrue(metTogether, "each request waits for the others to arrive");
    }

    @Test
    void recentMetadataIsAskedForAgainAfterTenMinutes() throws IOException {
        answers.put("a", "1.0");
        MavenRepo first = new MavenRepo(List.of(base + "a/"));
        first.useRecentMetadata();
        first.versions("g", "recent");
        int asked = requests.get();
        MavenRepo second = new MavenRepo(List.of(base + "a/"));
        second.useRecentMetadata();
        second.versions("g", "recent");
        assertEquals(asked, requests.get(), "a run right after reuses what the first one asked for");
        try (Stream<Path> files = Files.walk(second.cacheDir().resolve("g/recent"))) {
            for (Path f : files.filter(Files::isRegularFile).toList())
                Files.setLastModifiedTime(f, FileTime.from(Instant.now().minus(Duration.ofMinutes(11))));
        }
        MavenRepo third = new MavenRepo(List.of(base + "a/"));
        third.useRecentMetadata();
        third.versions("g", "recent");
        assertTrue(requests.get() > asked);
    }

    @Test
    void refreshingAsksNowButOnce() {
        answers.put("a", "1.0");
        new MavenRepo(List.of(base + "a/")).versions("g", "now");
        int asked = requests.get();
        MavenRepo update = new MavenRepo(List.of(base + "a/"));
        update.setRefreshMetadata(true);
        update.versions("g", "now");
        int refreshed = requests.get();
        assertTrue(refreshed > asked);
        update.versions("g", "now");
        assertEquals(refreshed, requests.get());
    }
}
