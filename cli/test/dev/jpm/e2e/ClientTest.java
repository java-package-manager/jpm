package dev.jpm.e2e;

import com.sun.net.httpserver.HttpServer;
import dev.jpm.api.client.JpmClient;
import dev.jpm.api.client.JpmError;
import dev.jpm.api.client.LoadOptions;
import dev.jpm.api.model.CheckReport;
import dev.jpm.api.model.Classpaths;
import dev.jpm.api.model.Extension;
import dev.jpm.api.model.Module;
import dev.jpm.api.model.Problem;
import dev.jpm.api.model.Project;
import dev.jpm.api.protocol.Protocol;
import dev.jpm.testing.TestRepo;
import dev.jpm.util.Exec;
import dev.jpm.util.Fs;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The client, dev.jpm:jpm-api, against a real jpm api.
 */
@Tag("e2e")
@Execution(ExecutionMode.CONCURRENT)
class ClientTest {
    private static JpmClient connect(Session s) {
        List<String> cmd = new ArrayList<>(Session.binary());
        cmd.add("api");
        return JpmClient.start(cmd, s.project, s.env(), "ClientTest", "1");
    }

    private static Session workspace(Path tmp) {
        Session s = new Session(tmp).fixture("workspace-demo");
        new TestRepo(s.repo.root())
                .artifact("org.example:money:1.2.0")
                .javaClass(
                        "org.example.money.Money",
                        "package org.example.money; public final class Money { public static String format(long c) { "
                                + "return \"\" + c; } }"
                )
                .publish();
        return s;
    }

    @Test
    void loadsAProject(@TempDir Path tmp) {
        Session s = workspace(tmp);
        List<String> logs = new ArrayList<>();
        try (JpmClient jpm = connect(s)) {
            jpm.onLog((level, message) -> logs.add(level + " " + message));
            assertEquals(Protocol.VERSION, jpm.protocolVersion());
            assertTrue(jpm.supports("project/load"));
            Project p = jpm.load(s.project, LoadOptions.defaults());
            assertEquals("shop", p.name());
            assertTrue(p.lockfileChanged());
            Module app = p.module("app");
            assertEquals(Map.of("main", "shop.app.Main"), app.main());
            assertEquals(21, app.jdk().release());
            assertEquals("Welcome", app.defines().getFirst().value());
            assertEquals("shop.app.Config", app.defines().getFirst().className());
            Module core = p.module("core");
            assertEquals("1.2.0", core.dependencies().getFirst().resolved());
            assertEquals(List.of(s.project.resolve("core/src")), core.folders().sources());
            assertEquals("hello", p.scripts().getFirst().name());
            Map<String, Classpaths> cps = jpm.classpaths(s.project, List.of("app"));
            assertEquals(
                    List.of("workspace:core", "org.example:money"),
                    cps.get("app").runtime().stream().map(x -> x.id()).toList()
            );
            assertEquals("jpm project.jsonc", jpm.manifestSchema().get("title"));
            assertTrue(jpm.supports("dependencies/resolve"));
            List<Path> jars = jpm.resolve(s.project, Map.of("org.example:money", "1.2.0"));
            assertEquals(List.of("money-1.2.0.jar"), jars.stream().map(j -> j.getFileName().toString()).toList());
            assertFalse(logs.isEmpty(), "loading the project logs what it locks");
        }
    }

    @Test
    void aModuleHasTheRootsJavacArgsThenItsOwn(@TempDir Path tmp) {
        Session s = workspace(tmp);
        Fs.write(
                s.project.resolve("project.jsonc"),
                Fs.read(s.project.resolve("project.jsonc"))
                        .replace("\"java\": \"21\",", "\"java\": \"21\",\n  \"javacArgs\": [\"-parameters\"],")
        );
        Fs.write(
                s.project.resolve("app/project.jsonc"),
                Fs.read(s.project.resolve("app/project.jsonc")).replace(
                        "\"name\": \"app\",",
                        "\"name\": \"app\",\n  \"javacArgs\": [\"--add-modules\", \"jdk.httpserver\"],"
                )
        );
        try (JpmClient jpm = connect(s)) {
            Project p = jpm.load(s.project, LoadOptions.defaults());
            assertEquals(List.of("-parameters"), p.module("core").javacArgs());
            assertEquals(List.of("-parameters", "--add-modules", "jdk.httpserver"), p.module("app").javacArgs());
        }
    }

    @Test
    void searchesCoordinates(@TempDir Path tmp) throws Exception {
        Session s = workspace(tmp);
        List<String> asked = new ArrayList<>();
        HttpServer search = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        search.createContext("/solrsearch/select", ex -> {
            asked.add(URLDecoder.decode(ex.getRequestURI().getRawQuery(), StandardCharsets.UTF_8));
            byte[] b =
                    ("{\"response\": {\"docs\": [{\"g\": \"org.example\", \"a\": \"money\", \"latestVersion\": "
                            + "\"2.0.0\"},"
                            + " {\"g\": \"org.example\", \"a\": \"money-extra\", \"latestVersion\": \"0.3\"}]}}")
                            .getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        search.start();
        try {
            s.env("JPM_MAVEN_SEARCH_URL", "http://127.0.0.1:" + search.getAddress().getPort());
            try (JpmClient jpm = connect(s)) {
                jpm.load(s.project, LoadOptions.defaults());
                assertTrue(jpm.supports("dependencies/search"));
                List<Map<String, Object>> hits = jpm.search("org.example:mo", 5);
                assertEquals(
                        List.of(
                                Map.of("key", "org.example:money", "latest", "2.0.0"),
                                Map.of("key", "org.example:money-extra", "latest", "0.3")
                        ),
                        hits
                );
                assertEquals(List.of("q=g:\"org.example\" AND a:mo*&rows=5&wt=json"), asked);
                assertEquals(List.of(Map.of("key", "org.example:money")), jpm.search("org.example:mo", 1));
            }
            search.stop(0);
            try (JpmClient jpm = connect(s)) {
                assertEquals(
                        List.of(Map.of("key", "org.example:money")),
                        jpm.search("org.example:", 5),
                        "the cache answers when the service cannot"
                );
            }
        } finally {
            search.stop(0);
        }
    }

    private static void git(Path dir, String... args) {
        List<String> cmd = new ArrayList<>(List.of(
                "git",
                "-c",
                "user.name=e2e",
                "-c",
                "user.email=e2e@example.com",
                "-c",
                "commit.gpgsign=false",
                "-c",
                "tag.gpgsign=false"
        ));
        cmd.addAll(List.of(args));
        Exec.Result r = Exec.capture(dir, cmd);
        if (r.exit() != 0) throw new AssertionError(String.join(" ", cmd) + ": " + r.out() + r.err());
    }

    private static void extension(Path dir, String name, String version, String descriptor) {
        Fs.write(
                dir.resolve("src/x/Main.java"),
                "package x; public class Main { public static void main(String[] a) {} }"
        );
        Fs.write(
                dir.resolve("project.jsonc"),
                "{ \"name\": \"" + name + "\", \"version\": \"" + version + "\", \"main\": \"x.Main\","
                        + " \"extension\": " + descriptor + " }"
        );
        if (!Files.isDirectory(dir.resolve(".git"))) git(dir, "init", "-q", "-b", "main");
        git(dir, "add", "-A");
        git(dir, "commit", "-qm", version);
        git(dir, "tag", version);
    }

    @Test
    void resolvesAndBuildsGitDependencies(@TempDir Path tmp) {
        Session s = workspace(tmp);
        Path lib = tmp.resolve("git/me/fmt");
        Fs.write(
                lib.resolve("src/fmt/Upper.java"),
                "package fmt; public class Upper { public static String of(String s) {"
                        + " return org.example.money.Money.format(s.length()) + s.toUpperCase(); } }"
        );
        Fs.write(
                lib.resolve("project.jsonc"),
                "{ \"name\": \"fmt\", \"version\": \"1.0.0\", \"runtime\": { \"org.example:money\": \"1.2.0\" } }"
        );
        git(lib, "init", "-q", "-b", "main");
        git(lib, "add", "-A");
        git(lib, "commit", "-qm", "1.0.0");
        git(lib, "tag", "1.0.0");
        s.env("JPM_GIT_BASE_GITHUB", tmp.resolve("git").toUri().toString());
        try (JpmClient jpm = connect(s)) {
            List<Path> cp = jpm.resolve(s.project, Map.of("github:me/fmt", "^1.0.0"));
            assertEquals(2, cp.size(), cp.toString());
            assertTrue(cp.stream().anyMatch(p -> p.getFileName().toString().equals("money-1.2.0.jar")), cp.toString());
            Path built = cp.stream()
                    .filter(p -> !p.getFileName().toString().startsWith("money"))
                    .findFirst()
                    .orElseThrow();
            assertTrue(Files.exists(built), built.toString());
            JpmError e = assertThrows(JpmError.class, () -> jpm.resolve(null, Map.of("github:me/fmt", "^1.0.0")));
            assertTrue(e.getMessage().contains("pass \"dir\""), e.getMessage());
        }
    }

    @Test
    void listsExtensionsWithoutRunningThem(@TempDir Path tmp) {
        Session s = new Session(tmp);
        s.env("JPM_GIT_BASE_GITHUB", tmp.resolve("git").toUri().toString());
        Path lint = tmp.resolve("git/me/jpm-lint");
        extension(
                lint,
                "jpm-lint",
                "1.0.0",
                "{ \"id\": \"me/lint\", \"commands\": { \"lint\": { \"run\": [\"java:x.Main\"] } } }"
        );
        Fs.write(lint.resolve("schema/lint.schema.json"), "{ \"title\": \"lint.jsonc\" }");
        extension(
                lint,
                "jpm-lint",
                "2.0.0",
                "{ \"id\": \"me/lint\", \"description\": \"Lints the sources\","
                        + " \"settings\": { \"file\": \"lint.jsonc\", \"schema\": \"schema/lint.schema.json\" }, "
                        + "\"commands\": {"
                        + " \"lint\": { \"description\": \"Lint\", \"run\": [\"java:x.Main\"], \"requires\": "
                        + "[\"build\"], \"aliases\": [\"verify\"],"
                        + " \"arguments\": [{ \"name\": \"path\", \"argument\": \"file\", \"repeatable\": true }],"
                        + " \"options\": { \"--fix\": { \"description\": \"Fix it\" }, \"--module\": { \"argument\": "
                        + "\"module\", \"repeatable\": true, \"short\": \"-m\" } } },"
                        + " \"lint report\": { \"run\": [\"java:x.Main\", \"report\"], \"parallel\": true } },"
                        + " \"after\": { \"test\": [\"java:x.Main\"] }, \"checks\": { \"style\": { \"description\": "
                        + "\"The style\" } } }"
        );
        extension(
                tmp.resolve("git/me/jpm-hello"),
                "jpm-hello",
                "1.0.0",
                "{ \"id\": \"me/hello\","
                        + " \"settings\": { \"file\": \"hello.jsonc\", \"schema\": \"hello.schema.json\" } }"
        );
        String lintAdded = s.jpm("add", "-g", "github:me/jpm-lint@1.0.0");
        assertFalse(lintAdded.contains("but no check"), "lint 1.0.0 declares no settings: " + lintAdded);
        String added = s.jpm("add", "-g", "github:me/jpm-hello@1.0.0");
        assertTrue(
                added.contains(
                        "me/hello declares the schema hello.schema.json for hello.jsonc, which is not a file of the "
                                + "extension"
                ),
                added
        );
        assertTrue(
                added.contains(
                        "me/hello declares the settings file hello.jsonc but no check; jpm check cannot verify it (ADR "
                                + "0026"
                ),
                added
        );
        Fs.write(
                s.project.resolve("project.jsonc"),
                "{ \"name\": \"app\", \"version\": \"1.0.0\", \"extensions\": { \"github:me/jpm-lint\": \"^2.0\" } }"
        );
        try (JpmClient jpm = connect(s)) {
            assertTrue(jpm.supports("extensions/list"));
            List<Extension> all = jpm.extensions(s.project);
            assertEquals(
                    List.of("me/lint project 2.0.0"),
                    all.stream().map(e -> e.id() + " " + e.source() + " " + e.version()).toList(),
                    "what the project declares; the global ones are for jpm x"
            );
            Extension l = all.getFirst();
            assertEquals("github:me/jpm-lint", l.key());
            assertEquals("Lints the sources", l.description());
            assertEquals(List.of("lint", "lint report"), l.commands().stream().map(Extension.Command::name).toList());
            Extension.Command c = l.commands().getFirst();
            assertEquals(List.of("verify"), c.aliases());
            assertEquals(List.of("build"), c.requires());
            assertEquals(List.of(new Extension.Argument("path", "file", null, true, false)), c.arguments());
            assertEquals(
                    List.of(
                            new Extension.Option("--fix", null, false, "Fix it"),
                            new Extension.Option("--module", "module", true, null, "-m")
                    ),
                    c.options()
            );
            assertTrue(l.commands().get(1).parallel());
            assertEquals(List.of("test"), l.after());
            assertEquals(List.of(new Extension.Check("style", "The style")), l.checks());
            Extension.Settings settings = l.settings();
            assertEquals("lint.jsonc", settings.file());
            assertFalse(settings.schemaIsUrl());
            Path schema = Path.of(settings.schema());
            assertTrue(schema.isAbsolute(), schema.toString());
            assertEquals(
                    "{ \"title\": \"lint.jsonc\" }",
                    Fs.read(schema),
                    "the schema is the file in the installed extension"
            );

            List<Extension> global = jpm.extensions(null);
            assertEquals(
                    List.of("me/lint global 1.0.0", "me/hello global 1.0.0"),
                    global.stream().map(e -> e.id() + " " + e.source() + " " + e.version()).toList()
            );
            assertEquals(List.of(), global.get(1).commands(), "an extension may have no commands");
            assertEquals("hello.jsonc", global.get(1).settings().file());
            assertTrue(
                    global.get(1).settings().schema().endsWith("hello.schema.json"),
                    "a missing schema is still named"
            );
        }
        String installed = s.jpm("install");
        assertFalse(installed.contains("declares the schema"), "the project's lint has its schema: " + installed);
        assertFalse(installed.contains("but no check"), "the project's lint has a check: " + installed);
    }

    @Test
    void runsTheChecks(@TempDir Path tmp) {
        Session s = new Session(tmp);
        Fs.write(
                s.project.resolve("project.jsonc"),
                "{\n  \"name\": \"app\",\n  \"version\": \"1.0.0\",\n  \"sources\": [\"src\", \"gen\"]\n}\n"
        );
        Fs.write(s.project.resolve("src/app/A.java"), "package app; public class A {}");
        try (JpmClient jpm = connect(s)) {
            assertTrue(jpm.supports("check/run"));
            CheckReport r = jpm.check(s.project, List.of(), false);
            assertEquals(
                    List.of(
                            "manifest",
                            "dependencies",
                            "repositories",
                            "paths",
                            "license",
                            "compile",
                            "unused-dependencies",
                            "duplicate-classes"
                    ),
                    r.ran()
            );
            assertTrue(r.failed());
            Problem p = r.problems().getFirst();
            assertEquals("paths", p.check());
            assertEquals("error", p.severity());
            assertEquals("the source folder gen does not exist", p.message());
            assertEquals(s.project.resolve("project.jsonc"), p.file());
            assertEquals(4, p.line());
            CheckReport only = jpm.check(s.project, List.of("license"), false);
            assertEquals(List.of("license"), only.ran());
            assertFalse(only.failed());
        }
    }

    @Test
    void errorsCarryTheProblem(@TempDir Path tmp) {
        Session s = workspace(tmp);
        Fs.write(s.project.resolve("project.jsonc"), "{ \"name\": \"shop\", \"versoin\": \"1\" }");
        try (JpmClient jpm = connect(s)) {
            JpmError e = assertThrows(JpmError.class, () -> jpm.load(s.project, LoadOptions.defaults()));
            assertEquals(Protocol.PROJECT_ERROR, e.code());
            assertEquals("unknown field \"versoin\"", e.getMessage());
            assertEquals(s.project.resolve("project.jsonc"), e.problem().file());
            assertEquals(1, e.problem().line());
            assertEquals("did you mean \"version\"?", e.problem().hint());
            assertFalse(jpm.supports("no/such"));
        }
    }

    /**
     * What a library update with breaking changes leaves: the project must still load, with the new library, so that an
     * editor can show the errors.
     */
    @Test
    void aProjectThatDoesNotCompileIsLoaded(@TempDir Path tmp) {
        Session s = workspace(tmp);
        Fs.write(s.project.resolve("core/src/module-info.java"), "module shop.core { }");
        Fs.write(s.project.resolve("app/src/module-info.java"), "module shop.app { requires shop.core; }");
        Fs.write(s.project.resolve("core/src/shop/core/Broken.java"), "package shop.core; class Broken { Gone gone; }");
        List<String> logs = new ArrayList<>();
        try (JpmClient jpm = connect(s)) {
            jpm.onLog((level, message) -> logs.add(level + " " + message));
            Project p = jpm.load(s.project, LoadOptions.defaults());
            assertEquals(2, p.modules().size());
            assertTrue(
                    logs.stream().anyMatch(l -> l.startsWith("warn") && l.contains("is loaded without")),
                    logs.toString()
            );
            Map<String, Classpaths> cps = jpm.classpaths(s.project, List.of());
            assertEquals(
                    List.of("workspace:core", "org.example:money"),
                    cps.get("app").compile().stream().map(x -> x.id()).toList()
            );
        }
    }

    @Test
    void aGitDependencyThatDoesNotBuildLeavesTheOthers(@TempDir Path tmp) {
        Session s = workspace(tmp);
        Path lib = tmp.resolve("git/me/broken");
        Fs.write(lib.resolve("src/x/Broken.java"), "package x; class Broken { Gone gone; }");
        Fs.write(lib.resolve("project.jsonc"), "{ \"name\": \"broken\", \"version\": \"1.0.0\" }");
        git(lib, "init", "-q", "-b", "main");
        git(lib, "add", "-A");
        git(lib, "commit", "-qm", "1.0.0");
        git(lib, "tag", "1.0.0");
        s.env("JPM_GIT_BASE_GITHUB", tmp.resolve("git").toUri().toString());
        Path core = s.project.resolve("core/project.jsonc");
        Fs.write(core, Fs.read(core).replace("\"runtime\": {", "\"runtime\": { \"github:me/broken\": \"1.0.0\","));
        try (JpmClient jpm = connect(s)) {
            Module module = jpm.load(s.project, LoadOptions.defaults()).module("core");
            List<String> ids = module.packages().stream().map(x -> x.id()).toList();
            assertTrue(ids.contains("org.example:money") && !ids.contains("github:me/broken"), ids.toString());
            assertEquals(
                    1,
                    jpm.classpaths(s.project, List.of("core"))
                            .get("core")
                            .compile()
                            .stream()
                            .filter(x -> !x.jars().isEmpty())
                            .count()
            );
        }
    }

    @Test
    void closingDoesNotWaitForARequestThatHangs(@TempDir Path tmp) throws Exception {
        Session s = workspace(tmp);
        CountDownLatch asked = new CountDownLatch(1), done = new CountDownLatch(1);
        HttpServer search = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        search.createContext("/", ex -> {
            asked.countDown();
            try {
                done.await(60, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            ex.close();
        });
        search.start();
        s.env("JPM_MAVEN_SEARCH_URL", "http://127.0.0.1:" + search.getAddress().getPort());
        JpmClient jpm = connect(s);
        try {
            CompletableFuture<Object> request = CompletableFuture.supplyAsync(() -> jpm.search("money", 5));
            assertTrue(asked.await(30, TimeUnit.SECONDS));
            assertTimeoutPreemptively(Duration.ofSeconds(4), jpm::close);
            assertThrows(ExecutionException.class, () -> request.get(10, TimeUnit.SECONDS));
        } finally {
            done.countDown();
            search.stop(0);
        }
    }
}
