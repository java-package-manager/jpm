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
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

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
}
