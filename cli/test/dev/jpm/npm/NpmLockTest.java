package dev.jpm.npm;

import com.sun.net.httpserver.HttpServer;
import dev.jpm.Project;
import dev.jpm.api.json.Jsonc;
import dev.jpm.audit.Audit;
import dev.jpm.audit.Report;
import dev.jpm.resolve.Graph;
import dev.jpm.sbom.Sbom;
import dev.jpm.util.Fs;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The npm packages that a Kotlin target locks are part of {@code jpm audit} and {@code jpm sbom}.
 */
class NpmLockTest {
    private static Project project(Path dir) {
        Fs.write(
                dir.resolve("project.jsonc"),
                "{ \"name\": \"app\", \"version\": \"1.0.0\", \"group\": \"g\","
                        + " \"kotlin\": { \"version\": \"2.5.0\", \"targets\": { \"js\": {} } } }"
        );
        Fs.write(dir.resolve("project.js.npm-lock.json"), """
                { "lockfileVersion": 3, "packages": {
                  "": { "name": "app", "dependencies": { "@js-joda/core": "3.2.0", "ws": "^8.0.0" } },
                  "node_modules/@js-joda/core": { "version": "3.2.0", "integrity": "sha512-AAE=", "license": "BSD-3-Clause" },
                  "node_modules/ws": { "version": "8.18.0", "license": "MIT", "dependencies": { "ms": "1.0.0" } },
                  "node_modules/ws/node_modules/ms": { "version": "1.0.0", "license": "SEE LICENSE IN x" },
                  "node_modules/ms": { "version": "2.0.0" }
                } }
                """);
        return Project.load(dir);
    }

    @Test
    void followsThePackagesAsNodeDoes(@TempDir Path dir) {
        NpmLock lock = NpmLock.of(project(dir)).getFirst();
        assertEquals(Set.of("@js-joda/core@3.2.0", "ws@8.18.0"), lock.direct());
        assertEquals(Set.of("@js-joda/core@3.2.0", "ws@8.18.0", "ms@1.0.0"), lock.packages().keySet());
        assertEquals(List.of("ws", "ms"), lock.packages().get("ms@1.0.0").path());
        assertEquals("0001", lock.packages().get("@js-joda/core@3.2.0").sha512());
    }

    @Test
    void theBillOfMaterialsNamesThem(@TempDir Path dir) {
        String bom = Jsonc.write(Sbom.of(project(dir), new Graph(), null, "1"));
        assertTrue(bom.contains("pkg:npm/%40js-joda/core@3.2.0"), bom);
        List<?> dependencies = (List<?>) ((Map<?, ?>) Jsonc.parse(bom)).get("dependencies");
        assertTrue(
                dependencies.contains(Map.of("ref", "pkg:npm/ws@8.18.0", "dependsOn", List.of("pkg:npm/ms@1.0.0"))),
                dependencies.toString()
        );
        assertTrue(
                dependencies.contains(Map.of(
                        "ref",
                        "pkg:maven/g/app@1.0.0",
                        "dependsOn",
                        List.of("pkg:npm/%40js-joda/core@3.2.0", "pkg:npm/ws@8.18.0")
                )),
                dependencies.toString()
        );
    }

    @Test
    void theAuditAsksAboutThem(@TempDir Path dir) throws Exception {
        HttpServer osv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        osv.createContext("/", x -> {
            String body = new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String answer = "{\"results\": []}";
            if (x.getRequestURI().getPath().contains("/vulns/")) {
                answer = "{\"id\": \"V-1\", \"summary\": \"bad\", \"affected\": [{\"package\": {\"ecosystem\": \"npm\","
                        + " \"name\": \"ms\"}, \"ranges\": [{\"events\": [{\"introduced\": \"0\"}, {\"fixed\": "
                        + "\"1.0.1\"}]}]}]}";
            } else if (body.contains("\"npm\"") && body.contains("\"ms\"")) {
                answer = "{\"results\": [{}, {}, {\"vulns\": [{\"id\": \"V-1\"}]}]}";
            }
            byte[] bytes = answer.getBytes(StandardCharsets.UTF_8);
            x.sendResponseHeaders(200, bytes.length);
            x.getResponseBody().write(bytes);
            x.close();
        });
        osv.start();
        try {
            Project p = project(dir);
            assertEquals(3, Audit.size(p, new Graph()));
            List<Audit.Finding> found =
                    Audit.run(p, new Graph(), "http://127.0.0.1:" + osv.getAddress().getPort(), Set.of());
            assertEquals(List.of("npm:ms"), found.stream().map(Audit.Finding::pkg).toList());
            assertEquals("1.0.1", found.getFirst().fixed());
            assertEquals(List.of("app", "npm:ws", "npm:ms"), found.getFirst().path());
            String report = String.join("\n", Report.lines(found, 100, false));
            assertTrue(report.contains("update the library that uses it"), report);
            assertTrue(!report.contains("jpm add"), report);
        } finally {
            osv.stop(0);
        }
    }
}
