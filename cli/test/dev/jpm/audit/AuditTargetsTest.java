package dev.jpm.audit;

import com.sun.net.httpserver.HttpServer;
import dev.jpm.Project;
import dev.jpm.maven.MavenRepo;
import dev.jpm.resolve.Install;
import dev.jpm.testing.KotlinStubs;
import dev.jpm.testing.TestRepo;
import dev.jpm.util.Fs;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * {@code jpm audit} asks about the packages of a module's Kotlin targets too.
 */
class AuditTargetsTest {
    @Test
    void findsWhatOnlyJavaScriptUses(@TempDir Path dir) throws Exception {
        TestRepo repo = new TestRepo(dir.resolve("repo"));
        KotlinStubs.library(repo, "g:lib:1.0").publish();
        Fs.write(
                dir.resolve("p/project.jsonc"),
                "{ \"name\": \"app\", \"version\": \"1.0.0\", \"repositories\": [\"" + repo.uri() + "\"],"
                        + " \"kotlin\": { \"version\": \"2.5.0\", \"targets\": { \"js\": {} } }, \"runtime\": { "
                        + "\"g:lib\": \"1.0\" } }"
        );
        Project p = Project.load(dir.resolve("p"));
        HttpServer osv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        osv.createContext("/", ex -> {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            byte[] answer =
                    (ex.getRequestURI().getPath().endsWith("querybatch")
                            ? body.contains("g:lib-js")
                                    ? "{\"results\": [{}, {\"vulns\": [{\"id\": \"V-1\"}]}]}"
                                    : "{\"results\": []}"
                            : "{\"id\": \"V-1\", \"summary\": \"bad\"}")
                            .getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, answer.length);
            ex.getResponseBody().write(answer);
            ex.close();
        });
        osv.start();
        try {
            List<Audit.Finding> found = Audit.run(
                    p,
                    Install.run(p, new MavenRepo(p.root.repositories), Install.Options.normal()),
                    "http://127.0.0.1:" + osv.getAddress().getPort(),
                    Set.of()
            );
            assertEquals(List.of("g:lib-js"), found.stream().map(Audit.Finding::pkg).toList());
            assertEquals(List.of("app", "g:lib", "g:lib-js"), found.getFirst().path());
        } finally {
            osv.stop(0);
        }
    }
}
