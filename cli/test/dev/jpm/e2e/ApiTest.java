package dev.jpm.e2e;

import dev.jpm.api.json.Jsonc;
import dev.jpm.api.protocol.Frames;
import dev.jpm.api.protocol.Protocol;
import dev.jpm.testing.TestRepo;
import dev.jpm.util.Fs;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code jpm api} spoken to over its real stdin and stdout, as docs/protocol.md specifies it.
 */
@SuppressWarnings("unchecked")
@Tag("e2e")
@Execution(ExecutionMode.CONCURRENT)
class ApiTest {
    private Process process;
    private OutputStream in;
    private InputStream out;
    private int nextId;
    private final List<Map<String, Object>> notifications = new ArrayList<>();

    private void start(Session s) throws IOException {
        List<String> cmd = new ArrayList<>(Session.binary());
        cmd.add("api");
        ProcessBuilder pb =
                new ProcessBuilder(cmd).directory(s.project.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD);
        pb.environment().keySet().removeIf(k -> k.startsWith("JPM_"));
        pb.environment().putAll(s.env());
        process = pb.start();
        in = process.getOutputStream();
        out = process.getInputStream();
    }

    @AfterEach
    void stop() {
        if (process != null) Session.stop(process);
    }

    private Map<String, Object> call(String method, Map<String, Object> params) throws IOException {
        int id = ++nextId;
        send(Map.of("jsonrpc", "2.0", "id", id, "method", method, "params", params));
        while (true) {
            String text = Frames.read(out);
            assertNotNull(text, "jpm api closed its stdout");
            Map<String, Object> msg = (Map<String, Object>) Jsonc.parse(text);
            if (msg.containsKey("id")) {
                assertEquals(id, ((Number) msg.get("id")).intValue());
                return msg;
            }
            notifications.add(msg);
        }
    }

    private void send(Map<String, Object> msg) throws IOException {
        Frames.write(in, Jsonc.write(msg));
    }

    private Map<String, Object> initialize() throws IOException {
        return call(
                "initialize",
                Map.of("protocolVersion", Protocol.VERSION, "client", Map.of("name", "ApiTest", "version", "1"))
        );
    }

    private static Map<String, Object> result(Map<String, Object> response) {
        assertFalse(response.containsKey("error"), () -> "error: " + response.get("error"));
        return (Map<String, Object>) response.get("result");
    }

    private static Map<String, Object> error(Map<String, Object> response) {
        assertTrue(response.containsKey("error"), () -> "no error: " + response);
        return (Map<String, Object>) response.get("error");
    }

    private Session workspace(Path tmp) {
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
    void aClientOfAnOlderMinorIsServed(@TempDir Path tmp) throws Exception {
        assertEquals("1.10", Protocol.VERSION, "the classes of other languages came with 1.10");
        start(workspace(tmp));
        Map<String, Object> ok = result(
                call("initialize", Map.of("protocolVersion", "1.4", "client", Map.of("name", "older", "version", "1")))
        );
        assertEquals(Protocol.VERSION, ok.get("protocolVersion"));
        assertTrue(((List<?>) ok.get("methods")).contains("extensions/list"));
        assertNull(call("shutdown", Map.of()).get("result"));
    }

    @Test
    void handshake(@TempDir Path tmp) throws Exception {
        start(workspace(tmp));
        assertEquals(
                Protocol.NOT_INITIALIZED,
                ((Number) error(call("project/load", Map.of("dir", "."))).get("code")).intValue()
        );
        Map<String, Object> mismatch = error(
                call("initialize", Map.of("protocolVersion", "2.0", "client", Map.of("name", "ide", "version", "9")))
        );
        assertEquals(Protocol.PROTOCOL_MISMATCH, ((Number) mismatch.get("code")).intValue());
        assertTrue(
                mismatch.get("message")
                        .toString()
                        .contains("speaks protocol " + Protocol.VERSION + ", ide 9 speaks protocol 2.0"),
                mismatch.toString()
        );
        Map<String, Object> ok = result(
                call("initialize", Map.of("protocolVersion", "1.10", "client", Map.of("name", "newer", "version", "1")))
        );
        assertEquals(Protocol.VERSION, ok.get("protocolVersion"));
        assertTrue(((List<?>) ok.get("methods")).contains("project/load"));
        assertEquals(-32601, ((Number) error(call("no/such", Map.of())).get("code")).intValue());
        assertNull(call("shutdown", Map.of()).get("result"));
        send(Map.of("jsonrpc", "2.0", "method", "exit"));
        assertTrue(process.waitFor(30, TimeUnit.SECONDS));
        assertEquals(0, process.exitValue());
    }

    @Test
    void exitWithoutShutdownFails(@TempDir Path tmp) throws Exception {
        start(workspace(tmp));
        initialize();
        send(Map.of("jsonrpc", "2.0", "method", "exit"));
        assertTrue(process.waitFor(30, TimeUnit.SECONDS));
        assertEquals(1, process.exitValue());
    }

    @Test
    void loadsTheProjectModel(@TempDir Path tmp) throws Exception {
        Session s = workspace(tmp);
        start(s);
        initialize();
        Map<String, Object> first = result(call("project/load", Map.of("dir", s.project.toString())));
        assertEquals(true, first.get("lockfileChanged"), "the first load writes project.lock");
        Map<String, Object> p = result(call("project/load", Map.of("dir", s.project.resolve("core").toString())));
        assertFalse((Boolean) p.get("lockfileChanged"));
        assertEquals("shop", p.get("name"));
        assertTrue((Boolean) p.get("workspace"));
        assertEquals(
                List.of(Map.of(
                        "name",
                        "hello",
                        "run",
                        "echo hello from a script",
                        "kind",
                        "command",
                        "dependencies",
                        Map.of()
                )),
                p.get("scripts")
        );
        List<Map<String, Object>> modules = (List<Map<String, Object>>) p.get("modules");
        assertEquals(List.of("core", "app"), modules.stream().map(m -> m.get("name")).toList());
        Map<String, Object> core = modules.getFirst(), app = modules.get(1);
        assertEquals(21, ((Number) ((Map<String, Object>) core.get("jdk")).get("release")).intValue());
        assertEquals(
                List.of(s.project.resolve("core/src").toString()),
                ((Map<String, Object>) core.get("folders")).get("sources")
        );
        Map<String, Object> money = ((List<Map<String, Object>>) core.get("dependencies")).getFirst();
        assertEquals("org.example:money", money.get("key"));
        assertEquals("maven", money.get("kind"));
        assertEquals("runtime", money.get("scope"));
        assertEquals("1.2.0", money.get("resolved"));
        List<Map<String, Object>> packages = (List<Map<String, Object>>) app.get("packages");
        Map<String, String> scopes = new LinkedHashMap<>();
        for (Map<String, Object> pk : packages) scopes.put(pk.get("id").toString(), pk.get("scope").toString());
        assertEquals("compile", scopes.get("workspace:core"));
        assertEquals("compile", scopes.get("org.example:money"));
        assertEquals(
                List.of(Map.of("name", "GREETING", "type", "string", "value", "Welcome", "class", "shop.app.Config")),
                app.get("defines")
        );
        assertTrue(((List<?>) ((Map<String, Object>) app.get("folders")).get("generatedSources")).size() == 1);
        assertFalse(Files.exists(s.project.resolve("core/dist")), "project/load builds nothing");
    }

    @Test
    void otherLanguagesHaveClassesOfTheirOwn(@TempDir Path tmp) throws Exception {
        Session s = workspace(tmp);
        Fs.write(s.project.resolve("core/src/shop/core/K.kt"), "package shop.core\n");
        Fs.write(s.project.resolve("core/test/shop/core/G.groovy"), "package shop.core\n");
        start(s);
        initialize();
        List<Map<String, Object>> modules =
                (List<Map<String, Object>>) result(call("project/load", Map.of("dir", s.project.toString())))
                        .get("modules");
        Map<String, Object> core = (Map<String, Object>) modules.getFirst().get("folders");
        Path build = s.project.resolve(".cache/build/core");
        assertEquals(List.of(build.resolve("kotlin-classes").toString()), core.get("otherClasses"));
        assertEquals(List.of(build.resolve("test-groovy-classes").toString()), core.get("otherTestClasses"));
        assertEquals(List.of(), ((Map<String, Object>) modules.get(1).get("folders")).get("otherClasses"));
    }

    @Test
    void classpathsFollowAChangeSinceTheLoad(@TempDir Path tmp) throws Exception {
        Session s = workspace(tmp);
        start(s);
        initialize();
        Map<String, Object> dir = Map.of("dir", s.project.toString());
        result(call("project/load", dir));
        Path lock = s.project.resolve("project.lock");
        Fs.write(lock, Fs.read(lock));
        assertTrue(result(call("project/classpaths", dir)).toString().contains("org.example:money"));
        Path core = s.project.resolve("core/project.jsonc");
        Fs.write(core, "{ \"name\": \"core\" }\n");
        assertFalse(result(call("project/classpaths", dir)).toString().contains("org.example:money"));
    }

    @Test
    void aNamedModulesPathHasTheModulesItIsCompiledWith(@TempDir Path tmp) throws Exception {
        Session s = workspace(tmp);
        Fs.write(s.project.resolve("core/src/module-info.java"), "module shop.core { exports shop.core; }");
        Fs.write(s.project.resolve("app/src/module-info.java"), "module shop.app { requires shop.core; }");
        start(s);
        initialize();
        Map<String, Object> dir = Map.of("dir", s.project.toString());
        List<Map<String, Object>> modules =
                (List<Map<String, Object>>) result(call("project/load", dir)).get("modules");
        Path classes = s.project.resolve(".cache/build/core/classes");
        assertTrue(Files.exists(classes.resolve("module-info.class")));
        assertFalse(Files.exists(s.project.resolve(".cache/build/app/classes/shop")), "nothing needs app's classes");
        assertTrue(modules.get(1).get("modulePath").toString().contains(classes.toString()));
    }

    @Test
    void anEditorsLoadCompilesNothingAndTellsTheSameModulePath(@TempDir Path tmp) throws Exception {
        Session s = workspace(tmp);
        Fs.write(s.project.resolve("core/src/module-info.java"), "module shop.core { exports shop.core; }");
        Fs.write(s.project.resolve("app/src/module-info.java"), "module shop.app { requires shop.core; }");
        start(s);
        initialize();
        Map<String, Object> editor = Map.of("dir", s.project.toString(), "compile", false);
        Object loaded = result(call("project/load", editor)).get("modules");
        Object classpaths = result(call("project/classpaths", editor));
        assertFalse(Files.exists(s.project.resolve(".cache/build/core/classes")), "nothing is compiled");
        Map<String, Object> dir = Map.of("dir", s.project.toString());
        assertEquals(result(call("project/load", dir)).get("modules"), loaded);
        assertEquals(result(call("project/classpaths", dir)), classpaths);
        assertTrue(Files.exists(s.project.resolve(".cache/build/core/classes/module-info.class")));
    }

    @Test
    void classpathsAndSchema(@TempDir Path tmp) throws Exception {
        Session s = workspace(tmp);
        start(s);
        initialize();
        Map<String, Object> cps =
                (Map<String, Object>) result(
                        call("project/classpaths", Map.of("dir", s.project.toString(), "modules", List.of("app")))
                )
                        .get("modules");
        assertEquals(List.of("app"), new ArrayList<>(cps.keySet()));
        List<Map<String, Object>> runtime =
                (List<Map<String, Object>>) ((Map<String, Object>) cps.get("app")).get("runtime");
        assertEquals(List.of("workspace:core", "org.example:money"), runtime.stream().map(m -> m.get("id")).toList());
        Map<String, Object> schema = result(call("schema/manifest", Map.of()));
        assertEquals("jpm project.jsonc", ((Map<String, Object>) schema.get("schema")).get("title"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void versionsOfDependencies(@TempDir Path tmp) throws Exception {
        Session s = workspace(tmp);
        for (String v : List.of("1.0.0", "2.0.0", "2.1.0-rc1")) s.repo.artifact("org.example:money:" + v).publish();
        start(s);
        Map<String, Object> init = result(initialize());
        assertTrue(((List<?>) init.get("methods")).contains("dependencies/versions"));
        Map<String, Object> v =
                (Map<String, Object>) result(call(
                        "dependencies/versions",
                        Map.of("dir", s.project.toString(), "keys", List.of("org.example:money"))
                ))
                        .get("versions");
        Map<String, Object> money = (Map<String, Object>) v.get("org.example:money");
        assertEquals(List.of("1.0.0", "1.2.0", "2.0.0", "2.1.0-rc1"), money.get("versions"));
        assertEquals("2.0.0", money.get("latest"));
        Map<String, Object> bad = error(call("dependencies/versions", Map.of("keys", List.of("github:me/x"))));
        assertEquals(-32602, ((Number) bad.get("code")).intValue());
    }

    @Test
    @SuppressWarnings("unchecked")
    void resolveGivesTheJarsOfDependencies(@TempDir Path tmp) throws Exception {
        Session s = workspace(tmp);
        s.repo.artifact("org.example:fmt-core:1.0.0").publish();
        s.repo.artifact("org.example:fmt:2.0.0")
                .dependsOn("org.example:fmt-core:1.0.0")
                .publish();
        start(s);
        assertTrue(((List<?>) result(initialize()).get("methods")).contains("dependencies/resolve"));
        List<String> cp =
                (List<String>) result(call(
                        "dependencies/resolve",
                        Map.of("dir", s.project.toString(), "dependencies", Map.of("org.example:fmt", "^2.0"))
                ))
                        .get("classpath");
        assertEquals(
                List.of("fmt-2.0.0.jar", "fmt-core-1.0.0.jar"),
                cp.stream().map(p -> Path.of(p).getFileName().toString()).toList()
        );
        for (String p : cp) assertTrue(Files.isRegularFile(Path.of(p)), p);
        assertEquals(
                -32602,
                ((Number) error(call("dependencies/resolve", Map.of("dependencies", Map.of("github:me/x", "1.0"))))
                        .get("code"))
                        .intValue()
        );
        assertEquals(-32602, ((Number) error(call("dependencies/resolve", Map.of())).get("code")).intValue());
    }

    @Test
    void errorsAreProblems(@TempDir Path tmp) throws Exception {
        Session s = workspace(tmp);
        Fs.write(s.project.resolve("core/project.jsonc"), "{\n  \"name\": \"core\",\n  \"runtim\": {}\n}\n");
        start(s);
        initialize();
        Map<String, Object> e = error(call("project/load", Map.of("dir", s.project.toString())));
        assertEquals(Protocol.PROJECT_ERROR, ((Number) e.get("code")).intValue());
        Map<String, Object> problem = (Map<String, Object>) e.get("data");
        assertEquals("error", problem.get("severity"));
        assertEquals("unknown field \"runtim\"", problem.get("message"));
        Map<String, Object> location = (Map<String, Object>) problem.get("location");
        assertEquals(s.project.resolve("core/project.jsonc").toString(), location.get("file"));
        assertEquals(3, ((Number) location.get("line")).intValue());
        assertEquals("did you mean \"runtime\"?", problem.get("hint"));
        assertEquals(-32602, ((Number) error(call("project/load", Map.of())).get("code")).intValue());
    }

    @Test
    void cancelledRequestsAreAnsweredAsCancelled(@TempDir Path tmp) throws Exception {
        start(workspace(tmp));
        initialize();
        send(Map.of("jsonrpc", "2.0", "method", "$/cancelRequest", "params", Map.of("id", nextId + 1)));
        assertEquals(Protocol.CANCELLED, ((Number) error(call("schema/manifest", Map.of())).get("code")).intValue());
        assertEquals(
                "jpm project.jsonc",
                ((Map<String, Object>) result(call("schema/manifest", Map.of())).get("schema")).get("title")
        );
    }

    @Test
    void logsAreNotifications(@TempDir Path tmp) throws Exception {
        Session s = workspace(tmp);
        start(s);
        call(
                "initialize",
                Map.of(
                        "protocolVersion",
                        Protocol.VERSION,
                        "client",
                        Map.of("name", "t", "version", "1"),
                        "logLevel",
                        "debug"
                )
        );
        result(call("project/load", Map.of("dir", s.project.toString())));
        assertTrue(
                notifications.stream().anyMatch(n -> "log".equals(n.get("method"))
                        && "debug".equals(((Map<String, Object>) n.get("params")).get("level"))),
                notifications.toString()
        );
    }

    @Test
    void jvmListGivesTheJdksWithTheirDebugSymbols(@TempDir Path tmp) throws Exception {
        Session s = new Session(tmp);
        Path jdk = s.home.resolve("jdks").resolve("temurin-21.0.5");
        Fs.write(
                jdk.resolve("bin")
                        .resolve(System.getProperty("os.name").toLowerCase().contains("win") ? "javac.exe" : "javac"),
                ""
        );
        Fs.write(jdk.resolve("release"), "IMPLEMENTOR=\"Eclipse Adoptium\"\nJAVA_VERSION=\"21.0.5\"\n");
        Fs.write(
                jdk.resolve(".jpm-jdk"),
                "temurin\n21.0.5\nhttps://x/jdk.tar.gz\ndebug-symbols https://x/debugimage.tar.gz\n"
        );
        Fs.write(s.home.resolve("default-java"), "temurin-21.0.5\n");
        start(s);
        assertTrue(((List<?>) result(initialize()).get("methods")).contains("jvm/list"));
        List<Map<String, Object>> jdks = (List<Map<String, Object>>) result(call("jvm/list", Map.of())).get("jdks");
        Map<String, Object> temurin = jdks.stream()
                .filter(j -> "temurin-21.0.5".equals(j.get("name")))
                .findFirst()
                .orElseThrow(() -> new AssertionError("no temurin-21.0.5 in " + jdks));
        assertEquals(jdk.toRealPath().toString(), temurin.get("home"));
        assertEquals("21.0.5", temurin.get("version"));
        assertEquals(21, ((Number) temurin.get("release")).intValue());
        assertEquals("temurin", temurin.get("distribution"));
        assertEquals("jpm", temurin.get("origin"));
        assertEquals(true, temurin.get("managed"));
        assertEquals(false, temurin.get("nativeImage"));
        assertEquals(true, temurin.get("debugSymbols"));
        assertEquals(true, temurin.get("default"));
        assertTrue(
                jdks.stream().filter(j -> !j.equals(temurin)).noneMatch(j -> Boolean.TRUE.equals(j.get("default"))),
                jdks.toString()
        );
    }
}
