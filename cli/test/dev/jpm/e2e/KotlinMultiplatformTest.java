package dev.jpm.e2e;

import dev.jpm.testing.KotlinStubs;
import dev.jpm.util.Fs;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

import java.nio.file.Path;

/**
 * Kotlin Multiplatform modules through the {@code jpm} binary, with a stub of Kotlin's compiler ({@link KotlinStubs}):
 * what each command does with a module built for JavaScript, alone or next to the JVM.
 */
@Tag("e2e")
@Execution(ExecutionMode.CONCURRENT)
class KotlinMultiplatformTest {
    private static void withoutNode(Session s) {
        s.env("PATH", s.project.resolve("no-such-folder").toString());
    }

    private static Session session(Path tmp) {
        Session s = new Session(tmp);
        KotlinStubs.publish(s.repo);
        withoutNode(s);
        KotlinStubs.library(s.repo, "org.example:sockets:1.0.0")
                .entry("package.json", "{\"dependencies\": {\"ws\": \"8.18.0\", \"other\": \"1\"}}")
                .publish();
        KotlinStubs.library(s.repo, "org.example:client:1.0.0", "org.example:sockets:1.0.0").publish();
        KotlinStubs.library(s.repo, "org.example:client:1.1.0", "org.example:sockets:1.0.0").publish();
        s.repo.publish("org.example:markers:1.0.0");
        s.repo.publish("org.example:jvm-only:1.0.0");
        return s;
    }

    @Test
    void aModuleForTheJvmAndJavaScript(@TempDir Path tmp) {
        Session s = session(tmp);
        Fs.write(s.project.resolve("project.jsonc"), """
                {
                  "name": "hello",
                  "version": "1.0.0",
                  "java": "21",
                  "main": "MainKt",
                  "kotlin": {
                    "version": "2.5.0",
                    "targets": {
                      "jvm": {},
                      "js": {
                        "runtime": { "org.example:client": "1.0.0" }
                      }
                    }
                  },
                  "runtime": { "org.jetbrains.kotlin:kotlin-stdlib": "2.5.0" }
                }
                """);
        Fs.write(s.project.resolve("src/Greeting.kt"), "// shared by every target\n");
        Fs.write(
                s.project.resolve("src-jvm/Main.kt"),
                "public class MainKt { public static void main(String[] a) { System.out.println(\"on the JVM\"); } "
                        + "}\n"
        );
        Fs.write(s.project.resolve("src-js/Main.kt"), "import { WebSocket } from 'ws';\n");
        Fs.write(
                s.project.resolve("src-js/assets/index.html"),
                "<script type=\"module\" src=\"hello.mjs\"></script>\n"
        );
        s.jpm("build");
        s.tree("dist").show("dist/hello-js/hello.mjs").show("project.lock");
        s.jpm("start");
        s.jpm("build");
        s.jpm("info");
        s.jpm("why", "org.example:sockets-js");
        s.jpm("sbom");
        s.jpm("add", "--dev", "org.example:markers@1.0.0");
        s.jpm("update", "--check");
        s.jpm("update", "--latest");
        s.show("project.jsonc");
        s.jpm("remove", "org.example:client");
        s.jpm("add", "org.example:jvm-only@1.0.0");
        Fs.write(
                s.project.resolve("test/TestGreeting.kt"),
                "public class TestGreetingKt { @org.junit.jupiter.api.Test void greets() { } }\n"
        );
        s.jpm("test");
        s.jpm("check", "--no-test");
        Fs.write(s.project.resolve("src-js/Main.kt"), "BROKEN\n");
        s.jpm("build");
        s.verify("kotlin-multiplatform");
    }

    @Test
    void whatOnlyTheJvmHasIsRefused(@TempDir Path tmp) {
        Session s = session(tmp);
        String publisher = """
                { "id": "java-package-manager/maven-publish", "commands": { "maven-publish": { "run": ["java:store.Main"], "aliases": ["publish"],
                  "options": { "--module": { "argument": "module", "repeatable": true, "short": "-m" } } } } }""";
        EndToEndTest.extension(tmp, "store", "0.9.2", publisher);
        s.env("JPM_GIT_BASE_GITHUB", tmp.resolve("git").toUri().toString());
        Fs.write(s.project.resolve("project.jsonc"), """
                { "name": "w", "version": "1.0.0", "java": "21", "group": "com.example", "workspace": ["web", "tool"], "kotlin": "2.5.0" }
                """);
        Fs.write(s.project.resolve("web/project.jsonc"), """
                { "name": "web",
                  "kotlin": { "targets": { "js": {} } },
                  "runtime": { "org.jetbrains.kotlin:kotlin-stdlib": "2.5.0" } }
                """);
        Fs.write(s.project.resolve("web/src/Main.kt"), "// web\n");
        Fs.write(s.project.resolve("tool/project.jsonc"), "{ \"name\": \"tool\" }\n");
        Fs.write(s.project.resolve("tool/src/Tool.java"), "class Tool { }\n");
        s.jpm("build", "--bundle");
        s.tree(".");
        s.jpmIn("web", "start");
        s.jpmIn("web", "dev");
        s.jpmIn("web", "build", "--bundle");
        s.jpmIn("web", "build", "--native");
        s.jpmIn("web", "test");
        Fs.write(s.project.resolve("web/test/MainTest.kt"), "// a test\n");
        s.jpmIn("web", "test");
        s.jpm("test");
        s.jpm("check");
        s.env("PATH", Session.pathWithoutOuterJpm());
        Fs.write(
                s.project.resolve("project.jsonc"),
                Fs.read(s.project.resolve("project.jsonc"))
                        .replace("\"2.5.0\"", "\"2.5.0\", \"extensions\": { \"github:me/store\": \"0.9.2\" }")
        );
        s.jpm("publish");
        s.jpm("maven-publish", "--module", "web");
        s.jpm("publish", "-m", "tool");
        EndToEndTest.extension(tmp, "store", "0.10.0", publisher);
        s.jpm("update", "--latest", "github:me/store");
        s.jpm("publish");
        Fs.write(s.project.resolve("web/project.jsonc"), """
                { "name": "web",
                  "kotlin": { "targets": { "js": {}, "wasm": {} } } }
                """);
        s.jpm("build");
        s.verify("kotlin-js-only");
    }
}
