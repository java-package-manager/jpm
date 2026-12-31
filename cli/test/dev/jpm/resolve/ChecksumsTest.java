package dev.jpm.resolve;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpServer;
import dev.jpm.Project;
import dev.jpm.maven.MavenRepo;
import dev.jpm.testing.TestRepo;
import dev.jpm.util.Fs;
import dev.jpm.util.Hash;
import dev.jpm.util.JpmException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Downloads are checked against the checksums repositories publish, and project.lock pins POMs too.
 */
class ChecksumsTest {
    private static Path project(Path dir, Path repo, String runtime) {
        System.setProperty("jpm.home", dir.resolve("home").toString());
        Path p = dir.resolve("p");
        Fs.write(
                p.resolve("project.jsonc"),
                "{ \"name\": \"p\", \"version\": \"1.0.0\", \"repositories\": [\"" + repo.toUri() + "\"],"
                        + " \"runtime\": { " + runtime + " } }"
        );
        return p;
    }

    private static Path jar(Path repo) {
        return repo.resolve("g/lib/1.0/lib-1.0.jar");
    }

    @Test
    void aJarThatDoesNotMatchItsPublishedChecksumIsRefused(@TempDir Path dir) throws Exception {
        Path repo = dir.resolve("repo");
        new TestRepo(repo).artifact("g:lib:1.0").publish();
        Fs.write(
                jar(repo).resolveSibling("lib-1.0.jar.sha1"),
                "0000000000000000000000000000000000000000  lib-1.0.jar\n"
        );
        Project p = Project.load(project(dir, repo, "\"g:lib\": \"1.0\""));
        JpmException e = assertThrows(
                JpmException.class,
                () -> Install.run(p, new MavenRepo(p.root.repositories), Install.Options.normal())
        );
        assertTrue(
                e.getMessage().contains("Checksum mismatch for") && e.getMessage().contains("sha1 published: 0000"),
                e.getMessage()
        );
        assertFalse(Files.exists(dir.resolve("home/repository/g/lib/1.0/lib-1.0.jar")), "nothing is kept");
        Fs.write(jar(repo).resolveSibling("lib-1.0.jar.sha1"), Hash.of("sha1", jar(repo)) + "\n");
        Graph g = Install.run(p, new MavenRepo(p.root.repositories), Install.Options.normal());
        assertEquals(Hash.sha256(jar(repo)), g.get("g:lib").sha256);
    }

    /**
     * A cached jar is read again only when it looks changed, except with {@code --frozen} and by {@code jpm install}.
     */
    @Test
    void theChecksumOfACachedJarIsRemembered(@TempDir Path dir) throws Exception {
        Path repo = dir.resolve("repo");
        new TestRepo(repo).artifact("g:lib:1.0").publish();
        Project p = Project.load(project(dir, repo, "\"g:lib\": \"1.0\""));
        Install.Options build = Install.Options.normal();
        Install.Options frozen = new Install.Options(true, false, Set.of(), true);
        Install.Options install = new Install.Options(false, false, Set.of(), false);
        Install.run(p, new MavenRepo(p.root.repositories), build);
        Path kept = dir.resolve("home/cache/checksums.txt");
        Install.run(p, new MavenRepo(p.root.repositories), build);
        assertFalse(Files.exists(kept), "a file that was just written may change again and look the same");

        Path jar = dir.resolve("home/repository/g/lib/1.0/lib-1.0.jar");
        byte[] original = Files.readAllBytes(jar);
        Thread.sleep(3500);
        Install.run(p, new MavenRepo(p.root.repositories), build);
        String line = Fs.read(kept);
        assertTrue(line.startsWith(Hash.sha256(jar) + " "), line);
        assertTrue(line.endsWith("\trepository/g/lib/1.0/lib-1.0.jar\n"), line);

        FileTime modified = Files.getLastModifiedTime(jar);
        byte[] changed = original.clone();
        changed[changed.length - 1] ^= 1;
        Files.write(jar, changed);
        Files.setLastModifiedTime(jar, modified);
        assumeTrue(jar.getFileSystem().supportedFileAttributeViews().contains("unix"), "no change time to see it by");
        for (Install.Options o : List.of(frozen, install, build)) mismatch(p, o);
        Thread.sleep(3500);
        mismatch(p, build);
        Files.write(jar, original);
        Files.setLastModifiedTime(jar, modified);
        Install.run(p, new MavenRepo(p.root.repositories), build);

        Thread.sleep(3500);
        Install.run(p, new MavenRepo(p.root.repositories), build);
        String now = Fs.read(kept);
        assertTrue(now.startsWith(Hash.sha256(jar)), now);
    }

    private static void mismatch(Project p, Install.Options o) {
        JpmException e = assertThrows(JpmException.class, () -> Install.run(p, new MavenRepo(p.root.repositories), o));
        assertTrue(e.getMessage().contains("Checksum mismatch"), e.getMessage());
    }

    @Test
    void theStrongestPublishedChecksumDecides(@TempDir Path dir) {
        Path repo = dir.resolve("repo");
        new TestRepo(repo).artifact("g:lib:1.0").publish();
        Fs.write(jar(repo).resolveSibling("lib-1.0.jar.sha1"), Hash.of("sha1", jar(repo)) + "\n");
        Fs.write(jar(repo).resolveSibling("lib-1.0.jar.sha512"), "ab".repeat(64) + "\n");
        Project p = Project.load(project(dir, repo, "\"g:lib\": \"1.0\""));
        JpmException e = assertThrows(
                JpmException.class,
                () -> Install.run(p, new MavenRepo(p.root.repositories), Install.Options.normal())
        );
        assertTrue(e.getMessage().contains("sha512 published"), e.getMessage());
    }

    @Test
    void theLockPinsPomsAndRefusesOneThatChanged(@TempDir Path dir) {
        Path repo = dir.resolve("repo");
        TestRepo r = new TestRepo(repo);
        r.artifact("g:lib:1.0").publish();
        r.artifact("g:other:1.0").publish();
        Path p = project(dir, repo, "\"g:lib\": \"1.0\"");
        Project project = Project.load(p);
        Graph g = Install.run(project, new MavenRepo(project.root.repositories), Install.Options.normal());
        String pinned = g.get("g:lib").pomSha256;
        assertNotNull(pinned);
        assertEquals(pinned, Lockfile.read(project.lockFile()).graph.get("g:lib").pomSha256);
        Path pom = repo.resolve("g/lib/1.0/lib-1.0.pom");
        Fs.write(pom, Fs.read(pom).replace("</project>", "<description>changed</description></project>"));
        Fs.deleteTree(dir.resolve("home/repository/g/lib"));
        Fs.write(
                p.resolve("project.jsonc"),
                Fs.read(p.resolve("project.jsonc"))
                        .replace("\"g:lib\": \"1.0\"", "\"g:lib\": \"1.0\", \"g:other\": \"1.0\"")
        );
        Project changed = Project.load(p);
        JpmException e = assertThrows(
                JpmException.class,
                () -> Install.run(changed, new MavenRepo(changed.root.repositories), Install.Options.normal())
        );
        assertTrue(e.getMessage().contains("Checksum mismatch for the POM of g:lib 1.0"), e.getMessage());
    }

    @Test
    void aDownloadThatMatchesTheLockNeedsNoPublishedChecksum(@TempDir Path dir) throws Exception {
        Path files = dir.resolve("repo");
        TestRepo r = new TestRepo(files);
        r.artifact("g:lib:1.0").publish();
        r.artifact("g:other:1.0").publish();
        for (String name : List.of("lib-1.0.jar", "lib-1.0.pom")) {
            Path file = jar(files).resolveSibling(name);
            Fs.write(file.resolveSibling(name + ".sha512"), Hash.of("sha512", file) + "\n");
        }
        List<String> asked = new CopyOnWriteArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", x -> {
            Path file = files.resolve(x.getRequestURI().getPath().substring(1));
            asked.add(file.getFileName().toString());
            byte[] body = Files.isRegularFile(file) ? Files.readAllBytes(file) : null;
            x.sendResponseHeaders(body == null ? 404 : 200, body == null || body.length == 0 ? -1 : body.length);
            if (body != null && body.length > 0) x.getResponseBody().write(body);
            x.close();
        });
        server.start();
        try {
            Path p = project(dir, files, "\"g:lib\": \"1.0\"");
            Path manifest = p.resolve("project.jsonc");
            Fs.write(
                    manifest,
                    Fs.read(manifest).replace(
                            files.toUri().toString(),
                            "http://127.0.0.1:" + server.getAddress().getPort() + "/"
                    )
            );
            install(p);
            assertTrue(
                    asked.containsAll(List.of("lib-1.0.jar.sha512", "lib-1.0.pom.sha512")),
                    "nothing is pinned yet: " + asked
            );

            Fs.deleteTree(dir.resolve("home/repository"));
            asked.clear();
            install(p);
            assertTrue(asked.contains("lib-1.0.jar"), asked.toString());
            assertFalse(asked.contains("lib-1.0.jar.sha512"), asked.toString());

            Fs.deleteTree(dir.resolve("home/repository"));
            asked.clear();
            Fs.write(
                    manifest,
                    Fs.read(manifest).replace("\"g:lib\": \"1.0\"", "\"g:lib\": \"1.0\", \"g:other\": \"1.0\"")
            );
            install(p);
            assertTrue(asked.contains("lib-1.0.pom"), asked.toString());
            assertFalse(asked.contains("lib-1.0.pom.sha512"), asked.toString());

            Fs.deleteTree(dir.resolve("home/repository"));
            Files.write(jar(files), new byte[]{1});
            JpmException broken = assertThrows(JpmException.class, () -> install(p));
            assertTrue(broken.getMessage().contains("sha512 published"), broken.getMessage());
            Fs.write(jar(files).resolveSibling("lib-1.0.jar.sha512"), Hash.of("sha512", jar(files)) + "\n");
            JpmException changed = assertThrows(JpmException.class, () -> install(p));
            assertTrue(changed.getMessage().contains("locked:"), changed.getMessage());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void aChecksumSentWithTheFileNeedsNoRequestOfItsOwn(@TempDir Path dir) throws Exception {
        Path files = dir.resolve("repo");
        TestRepo r = new TestRepo(files);
        r.artifact("g:lib:1.0").publish();
        r.artifact("g:other:1.0").publish();
        AtomicReference<String> wrong = new AtomicReference<>();
        List<String> asked = new CopyOnWriteArrayList<>();
        HttpServer server = serve(files, asked, (file, headers) -> {
            headers.set("X-Checksum-MD5", "0".repeat(32));
            headers.set("X-Checksum-SHA1", wrong.get() != null ? wrong.get() : Hash.of("sha1", file));
        });
        try {
            Path p = projectOn(dir, files, server, "\"g:lib\": \"1.0\", \"g:other\": \"1.0\"");
            install(p);
            assertEquals(
                    List.of("lib-1.0.jar", "lib-1.0.pom", "other-1.0.jar", "other-1.0.pom"),
                    asked.stream().sorted().toList()
            );

            Fs.deleteTree(dir.resolve("home/repository"));
            Files.delete(p.resolve("project.lock"));
            wrong.set("0".repeat(40));
            JpmException e = assertThrows(JpmException.class, () -> install(p));
            assertTrue(e.getMessage().contains("sha1 published: 0000"), e.getMessage());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void theKindOfChecksumARepositoryPublishesIsAskedForFirst(@TempDir Path dir) throws Exception {
        Path files = dir.resolve("repo");
        new TestRepo(files).artifact("g:lib:1.0").publish();
        for (String name : List.of("lib-1.0.jar", "lib-1.0.pom")) {
            Path file = jar(files).resolveSibling(name);
            Fs.write(file.resolveSibling(name + ".sha1"), Hash.of("sha1", file) + "\n");
        }
        List<String> asked = new CopyOnWriteArrayList<>();
        HttpServer server = serve(files, asked, (file, headers) -> {
        });
        try {
            install(projectOn(dir, files, server, "\"g:lib\": \"1.0\""));
            assertEquals(
                    List.of(
                            "lib-1.0.pom",
                            "lib-1.0.pom.sha512",
                            "lib-1.0.pom.sha256",
                            "lib-1.0.pom.sha1",
                            "lib-1.0.jar",
                            "lib-1.0.jar.sha1"
                    ),
                    asked
            );
        } finally {
            server.stop(0);
        }
    }

    @Test
    void aRepositoryWithoutAVersionsPomIsNotAskedForItsJar(@TempDir Path dir) throws Exception {
        Path files = dir.resolve("repo"), empty = dir.resolve("empty");
        new TestRepo(files).artifact("g:lib:1.0").publish();
        List<String> asked = new CopyOnWriteArrayList<>(), first = new CopyOnWriteArrayList<>();
        HttpServer server = serve(files, asked, (file, headers) -> {
        }), other = serve(empty, first, (f, h) -> {
        });
        try {
            Path p = projectOn(dir, files, server, "\"g:lib\": \"1.0\"");
            Path manifest = p.resolve("project.jsonc");
            Fs.write(
                    manifest,
                    Fs.read(manifest).replace("\"" + url(server), "\"" + url(other) + "\", \"" + url(server))
            );
            install(p);
            assertEquals(List.of("lib-1.0.pom"), first);
            assertTrue(asked.contains("lib-1.0.jar"), asked.toString());
            assertTrue(Fs.read(p.resolve("project.lock")).contains(url(server)), "the lock names who serves it");
        } finally {
            server.stop(0);
            other.stop(0);
        }
    }

    private static String url(HttpServer server) {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/";
    }

    private static Path projectOn(Path dir, Path files, HttpServer server, String deps) {
        Path p = project(dir, files, deps), manifest = p.resolve("project.jsonc");
        Fs.write(manifest, Fs.read(manifest).replace(files.toUri().toString(), url(server)));
        return p;
    }

    private static HttpServer serve(Path files, List<String> asked, BiConsumer<Path, Headers> headers)
            throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", x -> {
            Path file = files.resolve(x.getRequestURI().getPath().substring(1));
            asked.add(file.getFileName().toString());
            byte[] body = Files.isRegularFile(file) ? Files.readAllBytes(file) : null;
            if (body != null) headers.accept(file, x.getResponseHeaders());
            x.sendResponseHeaders(body == null ? 404 : 200, body == null || body.length == 0 ? -1 : body.length);
            if (body != null && body.length > 0) x.getResponseBody().write(body);
            x.close();
        });
        server.start();
        return server;
    }

    private static void install(Path dir) {
        Project p = Project.load(dir);
        Install.run(p, new MavenRepo(p.root.repositories), Install.Options.normal());
    }

    @Test
    void theSameFileCanBeDownloadedManyTimesAtOnce(@TempDir Path dir) throws Exception {
        Path repo = dir.resolve("repo");
        new TestRepo(repo).artifact("g:lib:1.0").publish();
        Fs.write(jar(repo).resolveSibling("lib-1.0.jar.sha1"), Hash.of("sha1", jar(repo)) + "\n");
        System.setProperty("jpm.home", dir.resolve("home").toString());
        MavenRepo maven = new MavenRepo(List.of(repo.toUri().toString()));
        int threads = 8;
        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            for (int round = 0; round < 50; round++) {
                Fs.deleteTree(dir.resolve("home/repository/g"));
                CyclicBarrier start = new CyclicBarrier(threads);
                List<Future<Path>> fetches = new ArrayList<>();
                for (int i = 0; i < threads; i++) {
                    fetches.add(pool.submit(() -> {
                        start.await();
                        return maven.fetch("g", "lib", "1.0", null, "jar");
                    }));
                }
                for (Future<Path> f : fetches) assertEquals(Hash.sha256(jar(repo)), Hash.sha256(f.get()));
            }
        }
        try (Stream<Path> files = Files.list(dir.resolve("home/repository/g/lib/1.0"))) {
            assertEquals(
                    List.of("lib-1.0.jar", "lib-1.0.jar.from"),
                    files.map(f -> f.getFileName().toString()).sorted().toList()
            );
        }
    }
}
