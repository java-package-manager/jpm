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
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A rate limit, a server error or a refusal is not "not found": it is reported, never retried, never cached as missing.
 */
class TransientFailureTest {
    private HttpServer server;
    private String base;

    /**
     * Statuses the server answers in turn for every request; 200 serves "content".
     */
    private final List<Integer> statuses = new ArrayList<>();

    private String content = "content";

    private final AtomicInteger requests = new AtomicInteger();

    @BeforeEach
    void start() throws IOException {
        MavenRepo.forgetFailedRepositories();
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", ex -> {
            int i = requests.getAndIncrement();
            int status = statuses.isEmpty() ? 404 : statuses.get(Math.min(i, statuses.size() - 1));
            byte[] body = status == 200 ? content.getBytes(StandardCharsets.UTF_8) : new byte[0];
            ex.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
            try (OutputStream out = ex.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();
        base = "http://" + server.getAddress().getHostString() + ":" + server.getAddress().getPort() + "/repo/";
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private MavenRepo repo() {
        return new MavenRepo(List.of(base), true);
    }

    private static Path missing(Path local) {
        return local.resolveSibling(local.getFileName() + ".missing");
    }

    @Test
    void aRefusalNamesTheLoginAndNotTheNetwork() {
        statuses.add(401);
        JpmException e = assertThrows(JpmException.class, () -> repo().require("g", "a", "1.0", null, "jar"));
        assertTrue(e.getMessage().contains("_USERNAME"), e.getMessage());
        assertNull(e.hint());
    }

    @Test
    void aLoginPageIsNoJar() {
        statuses.add(200);
        content = "<html>Sign in</html>";
        MavenRepo r = repo();
        JpmException e = assertThrows(JpmException.class, () -> r.require("g", "a", "1.0", null, "jar"));
        assertTrue(e.getMessage().contains("web page"), e.getMessage());
        assertFalse(Files.exists(r.local("g", "a", "1.0", null, "jar")));
    }

    @Test
    void rateLimitIsNotRetriedNorCachedAsMissing() {
        statuses.add(429);
        MavenRepo r = repo();
        JpmException e = assertThrows(JpmException.class, () -> r.require("g", "a", "1.0", null, "jar"));
        assertTrue(e.getMessage().contains("HTTP 429"), e.getMessage());
        assertTrue(e.hint().contains("not a missing artifact"), e.hint());
        assertEquals(1, requests.get(), "no retries");
        assertFalse(Files.exists(missing(r.local("g", "a", "1.0", null, "jar"))));

        MavenRepo.forgetFailedRepositories();
        statuses.clear();
        statuses.add(200);
        requests.set(0);
        assertNotNull(repo().fetch("g", "a", "1.0", null, "jar"));
    }

    @Test
    void aFailingRepositoryIsAskedOncePerRun() {
        statuses.add(522);
        MavenRepo r = repo();
        assertNull(r.fetch("g", "a", "1.0", null, "jar"));
        assertNull(r.fetch("g", "b", "1.0", null, "jar"));
        JpmException e = assertThrows(JpmException.class, () -> r.versions("g", "c"));
        assertTrue(e.getMessage().contains("failed earlier (HTTP 522)"), e.getMessage());
        assertEquals(1, requests.get(), "the repository is not asked again after it failed");
        assertFalse(Files.exists(missing(r.local("g", "a", "1.0", null, "jar"))));
        assertFalse(Files.exists(missing(r.local("g", "b", "1.0", null, "jar"))));

        assertNull(repo().fetch("g", "b", "1.0", null, "jar"), "another instance in the same run does not ask either");
        assertEquals(1, requests.get());

        MavenRepo.forgetFailedRepositories();
        statuses.clear();
        statuses.add(200);
        assertNotNull(repo().fetch("g", "b", "1.0", null, "jar"), "the next run asks again");
    }

    @Test
    void aRepositoryThatFailsDoesNotStopTheOthers() throws IOException {
        HttpServer good = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        AtomicInteger served = new AtomicInteger();
        good.createContext("/", ex -> {
            served.incrementAndGet();
            boolean jar = ex.getRequestURI().getPath().endsWith(".jar");
            byte[] body = "content".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(jar ? 200 : 404, jar ? body.length : -1);
            try (OutputStream out = ex.getResponseBody()) {
                if (jar) out.write(body);
            }
        });
        good.start();
        try {
            statuses.add(503);
            String other = "http://" + good.getAddress().getHostString() + ":" + good.getAddress().getPort() + "/repo/";
            MavenRepo r = new MavenRepo(List.of(base, other), true);
            assertNotNull(r.fetch("g", "a", "1.0", null, "jar"));
            assertNotNull(r.fetch("g", "b", "1.0", null, "jar"));
            assertEquals(1, requests.get());
            assertTrue(served.get() >= 2, "the working repository serves both");
        } finally {
            good.stop(0);
        }
    }

    @Test
    void refusalIsNotRetriedNorCached() {
        statuses.add(403);
        MavenRepo r = repo();
        assertNull(r.fetch("g", "a", "1.0", null, "jar"));
        assertEquals(1, requests.get());
        assertFalse(Files.exists(missing(r.local("g", "a", "1.0", null, "jar"))));
    }

    @Test
    void whatTheOtherRepositoriesDoNotHaveIsRememberedNextToARefusal() throws IOException {
        HttpServer empty = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        AtomicInteger asked = new AtomicInteger();
        empty.createContext("/", ex -> {
            asked.incrementAndGet();
            ex.sendResponseHeaders(404, -1);
            ex.close();
        });
        empty.start();
        try {
            statuses.add(403);
            String other =
                    "http://" + empty.getAddress().getHostString() + ":" + empty.getAddress().getPort() + "/repo/";
            for (int run = 1; run <= 3; run++) {
                assertNull(new MavenRepo(List.of(base, other), true).fetch("g", "a", "1.0", "sources", "jar"));
                assertEquals(run, requests.get(), "the one that refused is asked again");
                assertEquals(1, asked.get(), "the one that said no is not");
            }
            statuses.set(0, 200);
            assertNotNull(new MavenRepo(List.of(base, other), true).fetch("g", "a", "1.0", "sources", "jar"));
        } finally {
            empty.stop(0);
        }
    }

    @Test
    void notFoundIsCachedAsMissing() {
        statuses.add(404);
        MavenRepo r = repo();
        assertNull(r.fetch("g", "a", "1.0", null, "jar"));
        assertTrue(Files.exists(missing(r.local("g", "a", "1.0", null, "jar"))));
        JpmException e = assertThrows(JpmException.class, () -> r.require("g", "a", "1.0", null, "jar"));
        assertTrue(e.getMessage().startsWith("Could not find"), e.getMessage());
        assertEquals(1, requests.get(), "the second lookup is answered from the cache");
    }
}
