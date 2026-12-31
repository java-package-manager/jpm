package dev.jpm.cli.impl;

import com.sun.net.httpserver.HttpServer;
import dev.jpm.Project;
import dev.jpm.api.log.Log;
import dev.jpm.testing.TestRepo;
import dev.jpm.util.Fs;
import dev.jpm.util.JpmException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class UpdateCommandTest {
    @Test
    void namesAnExtensionByItsCommandItsArtifactOrItsKey(@TempDir Path dir) {
        Fs.write(dir.resolve("project.jsonc"), """
                { "name": "app", "version": "1.0.0", "extensions": { "github:me/jpm-hello": "^1.0.0" } }
                """);
        Project p = Project.load(dir);
        assertEquals("github:me/jpm-hello", UpdateCommand.keyOf(p, "hello"));
        assertEquals("github:me/jpm-hello", UpdateCommand.keyOf(p, "jpm-hello"));
        assertEquals("github:me/jpm-hello", UpdateCommand.keyOf(p, "github:me/jpm-hello"));
        assertEquals(
                "github:java-package-manager/jpm-format",
                UpdateCommand.keyOf(p, "format"),
                "a known extension by its name"
        );
        assertEquals("org.slf4j:slf4j-api", UpdateCommand.keyOf(p, "org.slf4j:slf4j-api"));
        assertThrows(JpmException.class, () -> UpdateCommand.keyOf(p, "nothing"));
    }

    @Test
    void checkReportsUpdatesWithinAndPastTheRangesWithoutChangingAnything(@TempDir Path dir) {
        System.setProperty("jpm.home", dir.resolve("home").toString());
        TestRepo repo = new TestRepo(dir.resolve("repo"));
        repo.publish("g:lib:1.0.0");
        Path p = dir.resolve("p");
        String manifest = "{ \"name\": \"app\", \"version\": \"1.0.0\", \"repositories\": [\""
                + dir.resolve("repo").toUri() + "\"],"
                + " \"runtime\": { \"g:lib\": \"^1.0.0\" } }";
        Fs.write(p.resolve("project.jsonc"), manifest);
        List<String> out = new ArrayList<>();
        Log.sink((level, message) -> out.add(message));
        try {
            assertEquals(0, new UpdateCommand(p).run(new ArrayList<>(List.of("--check"))));
            assertTrue(out.contains("All dependencies and extensions are up to date."), out.toString());
            repo.publish("g:lib:1.1.0");
            repo.publish("g:lib:2.0.0");
            String lock = Fs.read(p.resolve("project.lock"));
            out.clear();
            assertEquals(0, new UpdateCommand(p).run(new ArrayList<>(List.of("--check"))));
            assertTrue(
                    out.stream().anyMatch(l -> l.contains("Outdated")
                            && l.contains("g:lib 1.0.0 -> 1.1.0")
                            && l.contains("(project.jsonc runtime)")),
                    out.toString()
            );
            assertTrue(
                    out.stream().anyMatch(
                            l -> l.contains("newer outside ^1.0.0: 2.0.0") && l.contains("jpm update --latest g:lib")
                    ),
                    out.toString()
            );
            assertTrue(out.stream().noneMatch(l -> l.contains("up to date")), out.toString());
            assertEquals(lock, Fs.read(p.resolve("project.lock")), "--check changes nothing");
            assertEquals(manifest, Fs.read(p.resolve("project.jsonc")));
        } finally {
            Log.sink(null);
        }
    }

    /**
     * Without a name, only the server a package is locked from is asked, with every repository on it; with one, all are.
     */
    @Test
    void updateAsksTheServerInTheLock(@TempDir Path dir) throws IOException {
        System.setProperty("jpm.home", dir.resolve("home").toString());
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", ex -> {
            Path file = dir.resolve(ex.getRequestURI().getPath().substring(1));
            byte[] body = Files.isRegularFile(file) ? Files.readAllBytes(file) : new byte[0];
            boolean send = body.length > 0 && !ex.getRequestMethod().equals("HEAD");
            ex.sendResponseHeaders(body.length > 0 ? 200 : 404, send ? body.length : -1);
            if (send) ex.getResponseBody().write(body);
            ex.close();
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            String near = "http://localhost:" + port + "/", far = "http://127.0.0.1:" + port + "/far/";
            new TestRepo(dir.resolve("releases")).publish("g:lib:1.0.0");
            Path p = dir.resolve("p"), lock = p.resolve("project.lock");
            Fs.write(
                    p.resolve("project.jsonc"),
                    "{ \"name\": \"app\", \"version\": \"1.0.0\", \"repositories\": [\"" + far + "\", \"" + near
                            + "releases/\", \"" + near + "snapshots/\"], \"runtime\": { \"g:lib\": \"^1.0.0\" } }"
            );
            assertEquals(0, new UpdateCommand(p).run(new ArrayList<>()));
            assertTrue(Fs.read(lock).contains(near + "releases/"), Fs.read(lock));

            new TestRepo(dir.resolve("snapshots")).publish("g:lib:1.1.0");
            new TestRepo(dir.resolve("far")).publish("g:lib:1.2.0");
            List<String> out = new ArrayList<>();
            Log.sink((level, message) -> out.add(message));
            assertEquals(0, new UpdateCommand(p).run(new ArrayList<>(List.of("--check"))));
            assertTrue(out.stream().anyMatch(l -> l.contains("g:lib 1.0.0 -> 1.1.0")), out.toString());
            out.clear();
            assertEquals(0, new UpdateCommand(p).run(new ArrayList<>(List.of("--check", "g:lib"))));
            assertTrue(out.stream().anyMatch(l -> l.contains("g:lib 1.0.0 -> 1.2.0")), out.toString());

            assertEquals(0, new UpdateCommand(p).run(new ArrayList<>()));
            assertTrue(
                    Fs.read(lock).contains("\"1.1.0\"") && Fs.read(lock).contains(near + "snapshots/"),
                    Fs.read(lock)
            );
            assertEquals(0, new UpdateCommand(p).run(new ArrayList<>(List.of("g:lib"))));
            assertTrue(Fs.read(lock).contains("\"1.2.0\"") && Fs.read(lock).contains(far), Fs.read(lock));
        } finally {
            Log.sink(null);
            server.stop(0);
        }
    }

    @Test
    void latestKeepsDependencyOptionsAndRangesThatReachTheNewest(@TempDir Path dir) {
        System.setProperty("jpm.home", dir.resolve("home").toString());
        TestRepo repo = new TestRepo(dir.resolve("repo"));
        repo.publish("g:kept:3.2.7").publish("g:moved:1.0.0").publish("g:moved:2.0.0");
        repo.publish("g:inside:1.0.0")
                .publish("g:inside:1.1.0")
                .publish("g:preferred:1.0.0")
                .publish("g:preferred:1.1.0");
        repo.publish("g:any:1.0.0").publish("g:any:2.0.0-beta");
        Path file = dir.resolve("p/project.jsonc");
        String manifest =
                """
                        {
                          "name": "app",
                          "version": "1.0.0",
                          "repositories": ["%s"],
                          "runtime": {
                            "g:kept": {
                              "version": "^3.2.7",
                              "exclude": ["g:gson", "g:guava"]
                            },
                            "g:moved": {
                              "version": "^1.0.0", // why
                              "exclude": ["g:gson"],
                              "runtimeOnly": true
                            },
                            "g:inside": "^1.0.0",
                            "g:preferred": "[1.0,2.0)!!1.0.0",
                            "g:any": "*"
                          }
                        }
                        """.formatted(
                        repo.uri()
                );
        Fs.write(file, manifest);
        assertEquals(0, new UpdateCommand(file.getParent()).run(new ArrayList<>(List.of("--latest"))));
        String updated = manifest.replace("\"^1.0.0\", // why", "\"^2.0.0\", // why")
                .replace("[1.0,2.0)!!1.0.0", "[1.1,2.0)!!1.1.0");
        assertEquals(updated, Fs.read(file));
        assertTrue(Fs.read(dir.resolve("p/project.lock")).contains("1.1.0"));
        List<String> out = new ArrayList<>();
        Log.sink((level, message) -> out.add(message));
        try {
            assertEquals(0, new UpdateCommand(file.getParent()).run(new ArrayList<>(List.of("--latest"))));
        } finally {
            Log.sink(null);
        }
        assertTrue(
                out.contains("Nothing changed: every package is already the newest its range allows."),
                out.toString()
        );
        assertEquals(updated, Fs.read(file));
    }

    @Test
    void checkNamesEveryManifestWithAnOutdatedDependency(@TempDir Path dir) {
        System.setProperty("jpm.home", dir.resolve("home").toString());
        TestRepo repo = new TestRepo(dir.resolve("repo"));
        repo.publish("g:lib:1.0.0").publish("g:same:1.0.0");
        Path p = dir.resolve("p");
        Fs.write(
                p.resolve("project.jsonc"),
                "{ \"name\": \"ws\", \"workspace\": [\"a\", \"libs/b\"], \"repositories\": [\"" + repo.uri() + "\"] }"
        );
        for (String m : List.of("a", "libs/b"))
            Fs.write(
                    p.resolve(m + "/project.jsonc"),
                    "{ \"name\": \"" + Path.of(m).getFileName() + "\", \"version\": \"1.0.0\","
                            + " \"runtime\": { \"g:lib\": \"^1.0.0\", \"g:same\": \"^1.0.0\" } }"
            );
        assertEquals(0, new InstallCommand(p).run(new ArrayList<>()));
        repo.publish("g:lib:1.1.0");
        List<String> out = new ArrayList<>();
        Log.sink((level, message) -> out.add(message));
        try {
            assertEquals(0, new UpdateCommand(p).run(new ArrayList<>(List.of("--check"))));
            String all = String.join("\n", out);
            assertTrue(all.contains("a/project.jsonc runtime") && all.contains("libs/b/project.jsonc runtime"), all);
            assertTrue(!all.contains("g:same") && !all.contains("p to date"), all);
            out.clear();
            assertEquals(0, new UpdateCommand(p.resolve("libs/b")).run(new ArrayList<>(List.of("--check"))));
            assertTrue(String.join("\n", out).contains("project.jsonc runtime"), out.toString());
        } finally {
            Log.sink(null);
        }
    }
}
