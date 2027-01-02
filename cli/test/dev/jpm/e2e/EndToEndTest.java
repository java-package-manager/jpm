package dev.jpm.e2e;

import com.sun.net.httpserver.HttpServer;
import dev.jpm.BuildConfig;
import dev.jpm.resolve.InstalledExtension;
import dev.jpm.signing.SignaturesTest;
import dev.jpm.testing.TestRepo;
import dev.jpm.util.Exec;
import dev.jpm.util.Fs;
import dev.jpm.util.Hash;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

import javax.tools.ToolProvider;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Runs the {@code jpm} binary on the projects in {@code fixtures/} and compares everything it prints with
 * {@code fixtures/expected/}. These tests are the safety net for the restructure: a change to an expected
 * transcript is a change in behavior.
 */
@Tag("e2e")
@Execution(ExecutionMode.CONCURRENT)
class EndToEndTest {
    private static final String MONEY_V1 = """
            package org.example.money;
            public final class Money {
                public static String format(long cents) {
                    return String.format("EUR %d.%02d", cents / 100, cents % 100);
                }
            }
            """;

    private static void money(TestRepo repo) {
        repo.artifact("org.example:money:1.0.0")
                .javaClass("org.example.money.Money", MONEY_V1)
                .publish();
        repo.artifact("org.example:money:1.2.0")
                .javaClass("org.example.money.Money", MONEY_V1)
                .publish();
        repo.artifact("org.example:money:2.0.0")
                .javaClass("org.example.money.Money", MONEY_V1)
                .publish();
    }

    @Test
    void initBuildStartTest(@TempDir Path tmp) {
        Session s = new Session(tmp);
        s.jpm("init", "hello");
        s.tree(".").show("hello/project.jsonc").show("hello/.gitignore");
        s.jpmIn("hello", "add", "--test", "org.junit.jupiter:junit-jupiter@*");
        s.jpmIn("hello", "build");
        s.tree("hello/dist");
        s.jpmIn("hello", "start");
        s.jpmIn("hello", "test");
        s.jpmIn("hello", "info");
        s.jpmIn("hello", "clean");
        s.tree("hello/dist");
        s.jpmIn("hello", "init");
        s.jpm("init", "hello");
        Fs.write(s.project.resolve("notes/todo.txt"), "");
        s.jpm("init", "notes");
        s.jpm("init", "apps/greeter");
        s.tree("apps");
        s.verify("init");
    }

    @Test
    void dependencyWithNewerTarget(@TempDir Path tmp) {
        Session s = new Session(tmp);
        money(s.repo);
        s.repo.artifact("org.example:lib:1.0.0").dependsOn("org.example:money:1.2.0").publish();
        Fs.write(
                s.project.resolve("src/app/Main.java"),
                "package app;\npublic class Main { public static void main(String[] a) {} }\n"
        );
        Fs.write(s.project.resolve("project.jsonc"), """
                {
                  "name": "app",
                  "version": "1.0.0",
                  "java": "21",
                  "target": "8",
                  "runtime": {
                    "org.example:money": "1.2.0"
                  }
                }
                """);
        s.jpm("build");
        s.jpm("build");
        Fs.write(s.project.resolve("project.jsonc"), """
                {
                  "name": "app",
                  "version": "1.0.0",
                  "java": "21",
                  "target": "8",
                  "runtime": {
                    "org.example:lib": "1.0.0"
                  }
                }
                """);
        s.jpm("build");
        Fs.write(s.project.resolve("project.jsonc"), """
                {
                  "name": "app",
                  "version": "1.0.0",
                  "java": "21",
                  "target": "11",
                  "runtime": {
                    "org.example:lib": "1.0.0"
                  }
                }
                """);
        s.jpm("build");
        Fs.write(s.project.resolve("project.jsonc"), """
                {
                  "name": "app",
                  "version": "1.0.0",
                  "java": "21",
                  "target": "8",
                  "runtime": {
                    "org.example:money": { "version": "1.2.0", "runtimeOnly": true }
                  }
                }
                """);
        s.jpm("build");
        Fs.write(s.project.resolve("project.jsonc"), """
                {
                  "name": "app",
                  "version": "1.0.0",
                  "java": "21",
                  "target": "8",
                  "dev": {
                    "org.example:money": "1.2.0"
                  }
                }
                """);
        s.jpm("build");
        Path futureLib = tmp.resolve("future-lib-classes");
        Fs.mkdirs(futureLib.resolve("org/example/future"));
        try {
            Files.write(
                    futureLib.resolve("org/example/future/Lib.class"),
                    new byte[]{(byte) 0xCA, (byte) 0xFE, (byte) 0xBA, (byte) 0xBE, 0, 0, 0, (byte) (99 + 44)}
            );
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        s.repo.artifact("org.example:future-lib:1.0.0").entries(futureLib).publish();
        Fs.write(s.project.resolve("project.jsonc"), """
                {
                  "name": "app",
                  "version": "1.0.0",
                  "java": "21",
                  "target": "8",
                  "dev": {
                    "org.example:future-lib": "1.0.0"
                  }
                }
                """);
        s.jpm("build");
        s.repo.artifact("org.example:proc:1.0.0")
                .javaClass("org.example.proc.Proc", """
                        package org.example.proc;
                        import java.util.Set;
                        import javax.annotation.processing.*;
                        import javax.lang.model.element.TypeElement;
                        @SupportedAnnotationTypes("*")
                        public class Proc extends AbstractProcessor {
                            public boolean process(Set<? extends TypeElement> a, RoundEnvironment r) { return false; }
                            public javax.lang.model.SourceVersion getSupportedSourceVersion() { return javax.lang.model.SourceVersion.latestSupported(); }
                        }
                        """)
                .entry("META-INF/services/javax.annotation.processing.Processor", "org.example.proc.Proc\n")
                .publish();
        Fs.write(s.project.resolve("project.jsonc"), """
                {
                  "name": "app",
                  "version": "1.0.0",
                  "java": "21",
                  "target": "8",
                  "dev": {
                    "org.example:proc": "1.0.0"
                  }
                }
                """);
        s.jpm("build");
        Path future = tmp.resolve("future-classes");
        Fs.mkdirs(future.resolve("org/example/future"));
        try {
            Files.write(
                    future.resolve("org/example/future/Proc.class"),
                    new byte[]{(byte) 0xCA, (byte) 0xFE, (byte) 0xBA, (byte) 0xBE, 0, 0, 0, (byte) (99 + 44)}
            );
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        s.repo.artifact("org.example:future-proc:1.0.0")
                .entries(future)
                .entry("META-INF/services/javax.annotation.processing.Processor", "org.example.future.Proc\n")
                .publish();
        Fs.write(s.project.resolve("project.jsonc"), """
                {
                  "name": "app",
                  "version": "1.0.0",
                  "java": "21",
                  "target": "8",
                  "dev": {
                    "org.example:future-proc": "1.0.0"
                  }
                }
                """);
        s.jpm("build");
        s.verify("newer-target");
    }

    /**
     * A named module with an annotation processor: after each edit the build compiles what the edit affects, and the
     * result runs as if everything had been compiled.
     */
    @Test
    void incrementalBuild(@TempDir Path tmp) {
        Session s = new Session(tmp);
        s.repo.artifact("org.example:label-ap:1.0.0")
                .javaClass("org.example.ap.LabelProcessor", """
                        package org.example.ap;
                        import java.io.Writer;
                        import java.util.Set;
                        import javax.annotation.processing.*;
                        import javax.lang.model.SourceVersion;
                        import javax.lang.model.element.Element;
                        import javax.lang.model.element.TypeElement;
                        @SupportedAnnotationTypes("java.lang.Deprecated")
                        public class LabelProcessor extends AbstractProcessor {
                            public SourceVersion getSupportedSourceVersion() { return SourceVersion.latestSupported(); }
                            public boolean process(Set<? extends TypeElement> a, RoundEnvironment env) {
                                for (Element e : env.getElementsAnnotatedWith(Deprecated.class)) {
                                    StringBuilder fields = new StringBuilder();
                                    for (Element f : e.getEnclosedElements()) if (f.getKind().isField()) fields.append(" ").append(f);
                                    try (Writer w = processingEnv.getFiler().createSourceFile(e + "Label", e).openWriter()) {
                                        w.write("package app; class " + e.getSimpleName() + "Label { static final String TEXT = \\"" + e.getSimpleName() + ":" + fields + "\\"; }");
                                    } catch (java.io.IOException ex) {
                                        throw new java.io.UncheckedIOException(ex);
                                    }
                                }
                                return false;
                            }
                        }
                        """)
                .entry("META-INF/services/javax.annotation.processing.Processor", "org.example.ap.LabelProcessor\n")
                .entry("META-INF/gradle/incremental.annotation.processors", "org.example.ap.LabelProcessor,isolating\n")
                .publish();
        Fs.write(s.project.resolve("src/module-info.java"), "module app { }\n");
        Fs.write(s.project.resolve("src/app/User.java"), "package app;\n@Deprecated class User { int name; }\n");
        Fs.write(
                s.project.resolve("src/app/Limits.java"),
                "package app;\nclass Limits { static final int MAX = 1; }\n"
        );
        Fs.write(s.project.resolve("src/app/Main.java"), """
                package app;
                public class Main {
                    public static void main(String[] a) {
                        System.out.println(UserLabel.TEXT + ", max " + Limits.MAX);
                    }
                }
                """);
        Fs.write(s.project.resolve("project.jsonc"), """
                {
                  "name": "app",
                  "version": "1.0.0",
                  "java": "21",
                  "main": "app.Main",
                  "dev": {
                    "org.example:label-ap": "1.0.0"
                  }
                }
                """);
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        s.jpm("build");
        s.exec(java, "-jar", "dist/app-1.0.0.jar");
        Fs.write(
                s.project.resolve("src/app/Limits.java"),
                "package app;\nclass Limits { static final int MAX = 2; }\n"
        );
        Fs.write(
                s.project.resolve("src/app/User.java"),
                "package app;\n@Deprecated class User { int name; int age; }\n"
        );
        s.jpm("build");
        s.exec(java, "-jar", "dist/app-1.0.0.jar");
        Fs.write(s.project.resolve("src/app/User.java"), "package app;\nclass User { int name; int age; }\n");
        s.jpm("build");
        Fs.write(s.project.resolve("src/app/User.java"), "package app;\n@Deprecated class User { int age; }\n");
        s.jpm("build");
        s.exec(java, "-jar", "dist/app-1.0.0.jar");
        s.jpm("build");
        s.verify("incremental-build");
    }

    @Test
    void annotationProcessorWritesAResource(@TempDir Path tmp) {
        Session s = new Session(tmp);
        s.repo.artifact("org.example:plugin-ap:1.0.0")
                .javaClass("org.example.ap.PluginProcessor", """
                        package org.example.ap;
                        import java.io.Writer;
                        import java.util.Set;
                        import javax.annotation.processing.*;
                        import javax.lang.model.SourceVersion;
                        import javax.lang.model.element.Element;
                        import javax.lang.model.element.TypeElement;
                        import javax.tools.StandardLocation;
                        @SupportedAnnotationTypes("*")
                        public class PluginProcessor extends AbstractProcessor {
                            private String main;
                            public SourceVersion getSupportedSourceVersion() { return SourceVersion.latestSupported(); }
                            public boolean process(Set<? extends TypeElement> a, RoundEnvironment env) {
                                for (Element e : env.getRootElements()) if (e.getSimpleName().contentEquals("Main")) main = e.toString();
                                if (env.processingOver() && main != null) {
                                    try (Writer w = processingEnv.getFiler().createResource(StandardLocation.CLASS_OUTPUT, "",
                                            "plugin.json").openWriter()) {
                                        w.write("{\\"main\\":\\"" + main + "\\"}\\n");
                                    } catch (java.io.IOException ex) {
                                        throw new java.io.UncheckedIOException(ex);
                                    }
                                }
                                return false;
                            }
                        }
                        """)
                .entry("META-INF/services/javax.annotation.processing.Processor", "org.example.ap.PluginProcessor\n")
                .publish();
        Fs.write(s.project.resolve("src/app/Main.java"), """
                package app;
                public class Main {
                    public static void main(String[] a) throws Exception {
                        System.out.print(new String(Main.class.getResourceAsStream("/plugin.json").readAllBytes()));
                    }
                }
                """);
        Fs.write(s.project.resolve("project.jsonc"), """
                {
                  "name": "app",
                  "version": "1.0.0",
                  "java": "21",
                  "main": "app.Main",
                  "dev": {
                    "org.example:plugin-ap": "1.0.0"
                  }
                }
                """);
        s.jpm("build");
        s.exec(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-jar", "dist/app-1.0.0.jar");
        s.verify("annotation-processor-resource");
    }

    @Test
    void annotationProcessorResourceIsFiltered(@TempDir Path tmp) {
        Session s = new Session(tmp);
        s.repo.artifact("org.example:plugin-ap:1.0.0")
                .javaClass("org.example.ap.PluginProcessor", """
                        package org.example.ap;
                        import java.io.Writer;
                        import java.util.Set;
                        import javax.annotation.processing.*;
                        import javax.lang.model.SourceVersion;
                        import javax.lang.model.element.TypeElement;
                        import javax.tools.StandardLocation;
                        @SupportedAnnotationTypes("*")
                        public class PluginProcessor extends AbstractProcessor {
                            public SourceVersion getSupportedSourceVersion() { return SourceVersion.latestSupported(); }
                            public boolean process(Set<? extends TypeElement> a, RoundEnvironment env) {
                                if (env.processingOver()) {
                                    try (Writer w = processingEnv.getFiler().createResource(StandardLocation.CLASS_OUTPUT, "",
                                            "plugin.json").openWriter()) {
                                        w.write("{\\"version\\":\\"${version}\\",\\"url\\":\\"${url}\\"}\\n");
                                    } catch (java.io.IOException ex) {
                                        throw new java.io.UncheckedIOException(ex);
                                    }
                                }
                                return false;
                            }
                        }
                        """)
                .entry("META-INF/services/javax.annotation.processing.Processor", "org.example.ap.PluginProcessor\n")
                .publish();
        Fs.write(s.project.resolve("src/app/Main.java"), """
                package app;
                public class Main {
                    public static void main(String[] a) throws Exception {
                        System.out.print(new String(Main.class.getResourceAsStream("/plugin.json").readAllBytes()));
                    }
                }
                """);
        String manifest = """
                {
                  "name": "app",
                  "version": "VERSION",
                  "url": "https://example.org/app",
                  "java": "21",
                  "main": "app.Main",
                  "dev": {
                    "org.example:plugin-ap": "1.0.0"
                  },
                  "filter": ["plugin.json"]
                }
                """;
        Fs.write(s.project.resolve("project.jsonc"), manifest.replace("VERSION", "1.0.0"));
        s.jpm("build");
        s.exec(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-jar", "dist/app-1.0.0.jar");
        Fs.write(s.project.resolve("project.jsonc"), manifest.replace("VERSION", "1.1.0"));
        s.jpm("build");
        s.exec(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-jar", "dist/app-1.1.0.jar");
        s.verify("annotation-processor-filter");
    }

    @Test
    void workspace(@TempDir Path tmp) {
        Session s = new Session(tmp).fixture("workspace-demo");
        money(s.repo);
        s.jpm("install");
        s.show("project.lock");
        s.jpm("install", "--frozen");
        s.jpm("why", "org.example:money");
        s.jpm("update", "--check");
        s.jpm("build");
        s.tree("core/dist").tree("app/dist");
        s.jpmIn("app", "start");
        s.jpm("test");
        s.jpm("run", "hello");
        s.jpm("run");
        s.jpm("info");
        s.jpm("update", "--latest", "org.example:money");
        s.show("core/project.jsonc");
        s.jpmIn("core", "remove", "org.example:money");
        s.jpmIn("core", "add", "org.example:money@1.0.0");
        s.show("core/project.jsonc");
        s.jpm("why", "org.example:nothing");
        s.jpm("frobnicate");
        s.jpm("test", "shop.core.CartTest");
        s.jpm("test", "shop.core.Missing");
        s.verify("workspace");
    }

    @Test
    void moduleInAnotherModulesFolder(@TempDir Path tmp) {
        Session s = new Session(tmp).fixture("workspace-demo");
        money(s.repo);
        Fs.write(
                s.project.resolve("project.jsonc"),
                "{ \"name\": \"shop\", \"version\": \"1.0.0\", \"java\": \"21\", \"workspace\": [\"core\", "
                        + "\"core/gifts\", \"app\"] }"
        );
        Fs.write(
                s.project.resolve("core/gifts/project.jsonc"),
                "{ \"name\": \"gifts\", \"main\": \"shop.gifts.Main\", \"runtime\": { \"workspace:core\": \"*\" } }"
        );
        Fs.write(
                s.project.resolve("core/gifts/src/shop/gifts/Main.java"),
                "package shop.gifts; public class Main { public static void main(String[] a) {"
                        + " System.out.println(new shop.core.Cart().add(500).total()); } }"
        );
        s.jpmUnrecorded("install");
        s.jpmIn("core/gifts", "install", "--frozen");
        s.jpmIn("core/gifts", "why", "workspace:core");
        s.jpmIn("core/gifts", "start");
        s.jpmIn("core/gifts", "add", "org.example:money@1.0.0");
        s.show("core/gifts/project.jsonc").show("core/gifts/project.lock");
        s.verify("nested-modules");
    }

    @Test
    void bundle(@TempDir Path tmp) {
        Session s = new Session(tmp).fixture("bundle-demo");
        s.repo.artifact("org.apache.commons:commons-text:1.12.0")
                .javaClass("org.apache.commons.text.WordUtils", """
                        package org.apache.commons.text;
                        public final class WordUtils {
                            public static String capitalizeFully(String s) {
                                StringBuilder b = new StringBuilder();
                                for (String w : s.split(" ")) {
                                    if (b.length() > 0) b.append(' ');
                                    b.append(Character.toUpperCase(w.charAt(0))).append(w.substring(1).toLowerCase());
                                }
                                return b.toString();
                            }
                        }
                        """)
                .publish();
        s.jpm("build");
        s.tree("app/dist");
        s.exec(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-jar",
                "app/dist/app-1.0.0-bundle.jar"
        );
        s.verify("bundle");
    }

    @Test
    void artifactName(@TempDir Path tmp) {
        Session s = new Session(tmp);
        Fs.write(s.project.resolve("project.jsonc"), """
                { "name": "shop", "version": "1.0.0", "java": "21", "workspace": ["core", "app"] }
                """);
        Fs.write(s.project.resolve("core/project.jsonc"), """
                { "name": "core", "artifactName": "ShopCore" }
                """);
        Fs.write(
                s.project.resolve("core/src/shop/core/Core.java"),
                "package shop.core;\npublic class Core { public static String name() { return \"core\"; } }\n"
        );
        String app = """
                {
                  "name": "app",
                  "artifactName": "%s",
                  "main": "shop.app.Main",
                  "runtime": { "workspace:core": "*" }
                }
                """;
        Fs.write(s.project.resolve("app/project.jsonc"), app.formatted("Shop"));
        Fs.write(
                s.project.resolve("app/src/shop/app/Main.java"),
                "package shop.app;\npublic class Main { public static void main(String[] a) { "
                        + "System.out.println(shop.core.Core.name()); } }\n"
        );
        s.jpm("build", "--bundle");
        s.tree("core/dist").tree("app/dist");
        s.exec(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-jar",
                "app/dist/Shop-1.0.0-bundle.jar"
        );
        s.jpmIn("app", "start");
        Fs.write(s.project.resolve("app/project.jsonc"), app.formatted("../Shop"));
        s.jpm("build");
        s.verify("artifact-name");
    }

    /**
     * A build after a change to a project.jsonc, or to the settings file of an extension with "affectsBuild", recommends
     * jpm clean: once, not for comments, and not on a first build or after a clean.
     */
    @Test
    void changedConfiguration(@TempDir Path tmp) {
        Session s = new Session(tmp);
        extension(tmp, "gen", """
                { "id": "me/gen", "after": { "build": ["java:gen.After"] },
                  "settings": { "file": "gen.jsonc", "schema": "https://example.org/gen.json", "affectsBuild": true } }""");
        s.env("JPM_GIT_BASE_GITHUB", tmp.resolve("git").toUri().toString());
        String manifest = """
                {
                  "name": "app",
                  "version": "1.0.0",
                  "java": "21",
                  "main": "app.Main",
                  "extensions": { "github:me/gen": "1.0.0" }%s
                }
                """;
        Fs.write(s.project.resolve("project.jsonc"), manifest.formatted(""));
        Fs.write(
                s.project.resolve("src/app/Main.java"),
                "package app;\npublic class Main { public static void main(String[] a) { System.out.println(\"hi\"); } "
                        + "}\n"
        );
        s.jpm("build");
        s.jpm("build");
        Fs.write(s.project.resolve("project.jsonc"), "// a comment\n" + manifest.formatted(""));
        s.jpm("build");
        Fs.write(s.project.resolve("project.jsonc"), manifest.formatted(",\n  \"artifactName\": \"Shop\""));
        s.jpm("build");
        s.jpm("build");
        Fs.write(s.project.resolve("gen.jsonc"), "{ \"loud\": true }\n");
        s.jpm("start");
        s.jpm("start");
        Fs.write(s.project.resolve("project.jsonc"), manifest.formatted(""));
        s.jpm("clean");
        s.jpm("build");
        s.verify("changed-configuration");
    }

    @Test
    void minify(@TempDir Path tmp) {
        Session s = new Session(tmp);
        s.repo.artifact("org.example:lib:1.0.0")
                .javaClass(
                        "org.example.lib.Used",
                        "package org.example.lib; public class Used { public static String hi() { return \"hi\"; } }"
                )
                .javaClass("org.example.lib.Unused", "package org.example.lib; public class Unused {}")
                .publish();
        s.repo.artifact("org.example:other:1.0.0")
                .javaClass("org.example.other.Spi", "package org.example.other; public interface Spi {}")
                .javaClass("org.example.other.SpiImpl", "package org.example.other; public class SpiImpl {}")
                .javaClass("org.example.other.Unused", "package org.example.other; public class Unused {}")
                .entry("META-INF/services/org.example.other.Spi", "org.example.other.SpiImpl\n")
                .publish();
        Fs.write(s.project.resolve("src/app/Main.java"), """
                package app;
                public class Main {
                    public static void main(String[] a) {
                        System.out.println(org.example.lib.Used.hi());
                    }
                }
                """);
        String manifest = """
                {
                  "name": "app",
                  "version": "1.0.0",
                  "java": "21",
                  "main": "app.Main",
                  "minify": %s,
                  "runtime": {
                    "org.example:lib": "1.0.0",
                    "org.example:other": "1.0.0"
                  }
                }
                """;
        String jar = Path.of(System.getProperty("java.home"), "bin", "jar").toString();
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        Fs.write(s.project.resolve("project.jsonc"), manifest.formatted("true"));
        s.jpm("build", "--flat");
        s.exec(jar, "tf", "dist/app-1.0.0-bundle.jar");
        s.exec(java, "-jar", "dist/app-1.0.0-bundle.jar");
        Fs.write(s.project.resolve("project.jsonc"), manifest.formatted("{ \"include\": [\"org.example:other\"] }"));
        s.jpm("build", "--flat");
        s.exec(jar, "tf", "dist/app-1.0.0-bundle.jar");
        Fs.write(
                s.project.resolve("project.jsonc"),
                manifest.formatted("{ \"include\": [\"org.example.lib\"], \"exclude\": [\"org.example.lib\"] }")
        );
        s.jpm("build", "--flat");
        s.exec(jar, "tf", "dist/app-1.0.0-bundle.jar");
        s.jpm("check");
        s.verify("minify");
    }

    @Test
    void unusedDependencyThatBringsInWhatIsNeeded(@TempDir Path tmp) throws Exception {
        Session s = new Session(tmp);
        Path src = tmp.resolve("stub-src"), classes = tmp.resolve("stub-classes");
        Fs.write(src.resolve("org/example/api/Logger.java"), "package org.example.api; public class Logger {}");
        Fs.write(
                src.resolve("org/example/wrapper/Wrapper.java"),
                "package org.example.wrapper; public class Wrapper extends org.example.api.Logger {}"
        );
        Fs.write(
                src.resolve("org/example/backend/Backend.java"),
                "package org.example.backend; public class Backend {}"
        );
        List<String> args = new ArrayList<>(List.of("--release", "11", "-d", classes.toString()));
        for (Path f : Fs.files(src, null)) args.add(f.toString());
        ToolProvider.getSystemJavaCompiler().run(null, null, null, args.toArray(String[]::new));
        for (String name : List.of("api", "wrapper", "backend")) {
            Path only = tmp.resolve("stub-" + name);
            Fs.copyTree(classes.resolve("org/example/" + name), only.resolve("org/example/" + name));
            TestRepo.Artifact a = s.repo.artifact("org.example:" + name + ":1.0.0").entries(only);
            if (name.equals("backend")) a.dependsOn("org.example:api:1.0.0");
            a.publish();
        }
        Fs.write(
                s.project.resolve("src/app/Main.java"),
                "package app; public class Main { public static void main(String[] a) { new "
                        + "org.example.wrapper.Wrapper(); } }\n"
        );
        String manifest = """
                {
                  "name": "app",
                  "version": "1.0.0",
                  "java": "21",
                  "runtime": {
                    "org.example:wrapper": "1.0.0",
                    "%s": "1.0.0"
                  }
                }
                """;
        Fs.write(s.project.resolve("project.jsonc"), manifest.formatted("org.example:backend"));
        s.jpmUnrecorded("install");
        s.jpm("check", "--no-test");
        Fs.write(s.project.resolve("project.jsonc"), manifest.formatted("org.example:api"));
        s.jpmUnrecorded("install");
        s.jpm("check", "--no-test");
        s.verify("unused-transitive");
    }

    @Test
    void moduleRepositories(@TempDir Path tmp) {
        Session s = new Session(tmp);
        TestRepo extra = new TestRepo(tmp.resolve("extra-repo"));
        extra.artifact("com.acme:extra:1.0.0")
                .javaClass("com.acme.extra.Extra", "package com.acme.extra; public class Extra {}")
                .publish();
        Fs.write(
                s.project.resolve("project.jsonc"),
                "{ \"name\": \"shop\", \"version\": \"1.0.0\", \"java\": \"21\", \"workspace\": [\"api\", \"plugin\"] "
                        + "}"
        );
        Fs.write(s.project.resolve("api/project.jsonc"), "{ \"name\": \"api\" }");
        Fs.write(s.project.resolve("api/src/shop/api/Api.java"), "package shop.api; public class Api {}\n");
        Fs.write(
                s.project.resolve("plugin/project.jsonc"),
                "{ \"name\": \"plugin\", \"repositories\": [\"" + extra.uri()
                        + "\"], \"runtime\": { \"workspace:api\": \"*\", \"com.acme:extra\": \"1.0.0\" } }"
        );
        Fs.write(
                s.project.resolve("plugin/src/shop/plugin/Plugin.java"),
                "package shop.plugin; public class Plugin { shop.api.Api api; com.acme.extra.Extra extra; }\n"
        );
        s.jpm("install");
        s.jpm("build");
        s.jpm("check", "--no-test");
        s.verify("module-repositories");
    }

    @Test
    void devDependenciesWithVersionsPerModule(@TempDir Path tmp) {
        Session s = new Session(tmp);
        s.repo.artifact("com.acme:shared:1.0.0")
                .javaClass("com.acme.shared.Shared", "package com.acme.shared; public class Shared {}")
                .publish();
        s.repo.artifact("com.acme:shared:2.0.0")
                .javaClass("com.acme.shared.Shared", "package com.acme.shared; public class Shared {}")
                .publish();
        s.repo.artifact("com.acme:holo:1.0.0")
                .dependsOn("com.acme:shared:1.0.0")
                .javaClass(
                        "com.acme.holo.Holo",
                        "package com.acme.holo; public class Holo { public static String one() { return \"1\"; } }"
                )
                .publish();
        s.repo.artifact("com.acme:holo:2.0.0")
                .dependsOn("com.acme:shared:2.0.0")
                .javaClass(
                        "com.acme.holo.Holo",
                        "package com.acme.holo; public class Holo { public static String two() { return \"2\"; } }"
                )
                .publish();
        s.repo.artifact("com.acme:platform:1.0.0")
                .javaClass("com.acme.platform.Platform", "package com.acme.platform; public class Platform {}")
                .publish();
        Fs.write(
                s.project.resolve("project.jsonc"),
                "{ \"name\": \"service\", \"version\": \"1.0.0\", \"java\": \"21\","
                        + " \"workspace\": [\"holo-one\", \"holo-two\", \"plugin\"] }"
        );
        Fs.write(
                s.project.resolve("holo-one/project.jsonc"),
                "{ \"name\": \"holo-one\","
                        + " \"dev\": { \"com.acme:holo\": \"1.0.0\", \"com.acme:platform\": \"1.0.0\" } }"
        );
        Fs.write(
                s.project.resolve("holo-one/src/service/one/One.java"),
                "package service.one; public class One { public static String v() { com.acme.platform.Platform p; "
                        + "return com.acme.holo.Holo.one(); } }\n"
        );
        Fs.write(
                s.project.resolve("holo-two/project.jsonc"),
                "{ \"name\": \"holo-two\","
                        + " \"dev\": { \"com.acme:holo\": \"2.0.0\", \"com.acme:platform\": \"1.0.0\" } }"
        );
        Fs.write(
                s.project.resolve("holo-two/src/service/two/Two.java"),
                "package service.two; public class Two { public static String v() { com.acme.platform.Platform p; "
                        + "return com.acme.holo.Holo.two(); } }\n"
        );
        Fs.write(
                s.project.resolve("plugin/project.jsonc"),
                "{ \"name\": \"plugin\","
                        + " \"runtime\": { \"workspace:holo-one\": \"*\", \"workspace:holo-two\": \"*\" } }"
        );
        Fs.write(
                s.project.resolve("plugin/src/service/plugin/Plugin.java"),
                "package service.plugin; public class Plugin { String v = service.one.One.v() + service.two.Two.v(); "
                        + "}\n"
        );
        s.jpm("install");
        s.show("project.lock");
        s.jpm("why", "com.acme:holo");
        s.jpm("why", "com.acme:shared");
        s.jpm("info");
        s.jpm("build");
        s.jpm("install", "--frozen");
        Fs.write(
                s.project.resolve("plugin/project.jsonc"),
                "{ \"name\": \"plugin\","
                        + " \"runtime\": { \"workspace:holo-one\": \"*\", \"workspace:holo-two\": \"*\", "
                        + "\"com.acme:holo\": \"1.0.0\" } }"
        );
        s.jpm("install");
        Fs.write(
                s.project.resolve("plugin/project.jsonc"),
                "{ \"name\": \"plugin\","
                        + " \"runtime\": { \"workspace:holo-one\": \"*\", \"workspace:holo-two\": \"*\" } }"
        );
        Fs.write(
                s.project.resolve("holo-two/project.jsonc"),
                "{ \"name\": \"holo-two\","
                        + " \"runtime\": { \"com.acme:holo\": \"2.0.0\" }, \"dev\": { \"com.acme:platform\": \"1.0.0\" "
                        + "} }"
        );
        s.jpm("install");
        s.verify("dev-versions-per-module");
    }

    @Test
    void cachedPackagesNeedTheProjectsOwnRepositories(@TempDir Path tmp) throws IOException {
        Session s = new Session(tmp);
        TestRepo extra = new TestRepo(tmp.resolve("extra-repo"));
        extra.artifact("com.acme:extra:1.0.0")
                .javaClass("com.acme.extra.Extra", "package com.acme.extra; public class Extra {}")
                .publish();
        money(s.repo);
        Fs.write(
                s.project.resolve("other/project.jsonc"),
                "{ \"name\": \"other\", \"version\": \"1.0.0\", \"repositories\": [\"" + extra.uri()
                        + "\"], \"runtime\": { \"com.acme:extra\": \"1.0.0\", \"org.example:money\": \"1.0.0\" } }"
        );
        String other = s.jpmIn("other", "install");
        Assertions.assertTrue(other.contains("Locked 2 packages"), other);
        try (Stream<Path> files = Files.walk(s.home.resolve("repository"))) {
            for (Path f : files.filter(f -> f.toString().endsWith(".from")).toList()) Files.delete(f);
        }
        Fs.write(
                s.project.resolve("app/project.jsonc"),
                "{ \"name\": \"app\", \"version\": \"1.0.0\"," + " \"runtime\": { \"com.acme:extra\": \"1.0.0\" } }"
        );
        s.jpmIn("app", "install");
        Fs.write(
                s.project.resolve("app/project.jsonc"),
                "{ \"name\": \"app\", \"version\": \"1.0.0\", \"repositories\": [\"" + extra.uri()
                        + "\"], \"runtime\": { \"org.example:money\": \"1.0.0\" } }"
        );
        s.jpmIn("app", "install");
        s.jpmIn("app", "check", "--frozen", "repositories");
        s.verify("cached-packages-need-own-repositories");
    }

    @Test
    void jvmCommand(@TempDir Path tmp) {
        Session s = new Session(tmp);
        s.jpm("jvm");
        s.jpm("jvm", "--version");
        s.jpm("java", "--version");
        s.jpm("java", "frobnicate");
        s.verify("jvm-command");
    }

    @Test
    void importMaven(@TempDir Path tmp) {
        Session s = new Session(tmp).fixture("maven-demo");
        money(s.repo);
        s.jpm("import", "--dry-run");
        s.jpm("import");
        s.show("project.jsonc");
        s.jpm("import");
        s.jpm("build");
        s.jpm("start");
        s.verify("import-maven");
    }

    @Test
    void importGradleWithoutRunningIt(@TempDir Path tmp) {
        Session s = new Session(tmp).fixture("gradle-demo");
        s.repo.publish("com.google.guava:guava:33.3.1-jre");
        s.repo.publish("org.apache.commons:commons-lang3:3.14.0");
        s.repo.publish("org.projectlombok:lombok:1.18.34");
        s.repo.publish("com.fasterxml.jackson.core:jackson-databind:2.17.2");
        s.repo.artifact("com.fasterxml.jackson:jackson-bom:2.17.2")
                .pom("<packaging>pom</packaging><dependencyManagement><dependencies>"
                        + "<dependency><groupId>com.fasterxml.jackson.core</groupId><artifactId>jackson-databind</artifactId>"
                        + "<version>2.17.2</version></dependency></dependencies></dependencyManagement>")
                .publish();
        s.repo.publish("org.junit.jupiter:junit-jupiter:5.11.4");
        s.jpm("import", "--static");
        s.show("project.jsonc").show("jpm-format.jsonc").show("core/project.jsonc").show("app/project.jsonc");
        s.verify("import-gradle-static");
    }

    @Test
    void signaturesAreCheckedAgainstTrustedKeys(@TempDir Path tmp) throws IOException {
        Session s = new Session(tmp);
        Path assets = SignaturesTest.assets();
        for (String[] a : new String[][]{{"com.example", "signed", "rsa"}, {"org.other", "lib", "other"}}) {
            s.repo.publish(a[0] + ":" + a[1] + ":1.0.0");
            Path v = s.repo.root().resolve(a[0].replace('.', '/')).resolve(a[1]).resolve("1.0.0");
            Files.copy(assets.resolve("data.txt"), v.resolve(a[1] + "-1.0.0.jar"), StandardCopyOption.REPLACE_EXISTING);
            Files.copy(assets.resolve("data.txt." + a[2] + ".asc"), v.resolve(a[1] + "-1.0.0.jar.asc"));
        }
        s.env("JPM_KEYSERVER", assets.resolve("keys").toUri() + "/");
        String deps = "  \"runtime\": { \"com.example:signed\": \"1.0.0\", \"org.other:lib\": \"1.0.0\" },\n";
        Fs.write(
                s.project.resolve("project.jsonc"),
                "{\n  \"name\": \"app\",\n  \"version\": \"1.0.0\",\n" + deps
                        + "  \"trustedKeys\": { \"" + SignaturesTest.RSA + "\": \"com.example\" }\n}\n"
        );
        s.jpm("install");
        Fs.write(
                s.project.resolve("project.jsonc"),
                "{\n  \"name\": \"app\",\n  \"version\": \"1.0.0\",\n" + deps
                        + "  \"trustedKeys\": {\n    \"" + SignaturesTest.RSA
                        + "\": \"com.example\",\n    \"" + SignaturesTest.OTHER + "\": \"org.other\"\n  }\n}\n"
        );
        s.jpm("install");
        s.verify("signatures");
    }

    @Test
    void removedCommandsSayWhatReplacesThem(@TempDir Path tmp) {
        Session s = new Session(tmp);
        Fs.write(s.project.resolve("project.jsonc"), "{ \"name\": \"app\", \"version\": \"1.0.0\" }");
        s.jpm("schema");
        s.jpm("info", "--json");
        s.jpm("info");
        s.verify("removed-commands");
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

    @Test
    void gitDependencies(@TempDir Path tmp) {
        Session s = new Session(tmp);
        Path lib = tmp.resolve("git/me/lib");
        Fs.write(
                lib.resolve("src/lib/Lib.java"),
                "package lib; public class Lib { public static String v() { return \"one\"; } }"
        );
        Fs.write(lib.resolve("project.jsonc"), "{ \"name\": \"lib\", \"version\": \"1.0.0\" }");
        git(lib, "init", "-q", "-b", "main");
        git(lib, "add", "-A");
        git(lib, "commit", "-qm", "1.0.0");
        git(lib, "tag", "1.0.0");
        Fs.write(
                lib.resolve("src/lib/Lib.java"),
                "package lib; public class Lib { public static String v() { return \"two\"; } }"
        );
        Fs.write(lib.resolve("project.jsonc"), "{ \"name\": \"lib\", \"version\": \"1.1.0\" }");
        git(lib, "commit", "-qam", "1.1.0");
        git(lib, "tag", "1.1.0-canary1");
        s.env("JPM_GIT_BASE_GITHUB", tmp.resolve("git").toUri().toString());
        Fs.write(
                s.project.resolve("src/app/Main.java"),
                "package app; public class Main { public static void main(String[] a) { "
                        + "System.out.println(lib.Lib.v()); } }"
        );
        for (String spec : List.of("1.0.0", "main", "#main")) {
            Fs.write(
                    s.project.resolve("project.jsonc"),
                    "{ \"name\": \"app\", \"version\": \"1.0.0\", \"java\": \"21\","
                            + " \"main\": \"app.Main\", \"runtime\": { \"github:me/lib\": \"" + spec + "\" } }"
            );
            Fs.deleteTree(s.project.resolve("project.lock"));
            s.jpm("install");
            s.jpm("start");
        }
        s.verify("git");
    }

    /**
     * An extension is built with the JDK its own "java" names, not the project's: here one that opens javac
     * with "javacArgs", which javac refuses with the --release a newer project JDK would need. Needs two
     * JDKs from {@code JPM_TEST_JDKS}.
     */
    @Test
    void extensionsBuildWithTheirOwnJava(@TempDir Path tmp) {
        List<Path> jdks = new ArrayList<>(JavaVersionsTest.jdks());
        jdks.add(Path.of(System.getProperty("java.home")));
        jdks.sort(Comparator.comparingInt(JavaVersionsTest::major));
        Path newer = jdks.getLast();
        Path older = jdks.stream()
                .filter(
                        h -> JavaVersionsTest.major(h) >= 9 && JavaVersionsTest.major(h) < JavaVersionsTest.major(newer)
                )
                .findFirst()
                .orElse(null);
        Assumptions.assumeTrue(older != null, "needs a JDK 9+ older than " + newer + " in JPM_TEST_JDKS");
        Session s = new Session(tmp).env("JAVA_HOME", newer.toString());
        Fs.mkdirs(s.home.resolve("jdks"));
        Exec.Result link =
                Exec.capture(tmp, List.of("ln", "-s", older.toString(), s.home.resolve("jdks/older").toString()));
        assertEquals(0, link.exit(), link.err());
        Path ext = tmp.resolve("git/me/jpm-hello");
        Fs.write(
                ext.resolve("src/hello/Main.java"),
                "package hello; public class Main {"
                        + " static com.sun.tools.javac.tree.JCTree unused() { return null; }"
                        + " public static void main(String[] a) { System.out.println(\"hello on \" + "
                        + "Runtime.version().feature()); } }"
        );
        Fs.write(
                ext.resolve("project.jsonc"),
                "{ \"name\": \"jpm-hello\", \"version\": \"1.0.0\","
                        + " \"java\": \"" + JavaVersionsTest.major(older)
                        + "\", \"extension\": { \"id\": \"me/hello\", \"commands\": { \"hello\": { \"run\": "
                        + "[\"java:hello.Main\"], \"arguments\": [{ \"name\": \"words\", \"repeatable\": true }] } } },"
                        + " \"javacArgs\": [\"--add-exports\", \"jdk.compiler/com.sun.tools.javac.tree=ALL-UNNAMED\"] "
                        + "}"
        );
        git(ext, "init", "-q", "-b", "main");
        git(ext, "add", "-A");
        git(ext, "commit", "-qm", "1.0.0");
        git(ext, "tag", "1.0.0");
        s.env("JPM_GIT_BASE_GITHUB", tmp.resolve("git").toUri().toString());
        Fs.write(
                s.project.resolve("project.jsonc"),
                "{ \"name\": \"app\", \"version\": \"1.0.0\", \"java\": \"" + JavaVersionsTest.major(newer)
                        + "\", \"extensions\": { \"github:me/jpm-hello\": \"1.0.0\" } }"
        );
        s.jpm("install");
        String out = s.jpm("hello");
        assertTrue(
                out.contains("Building github:me/jpm-hello 1.0.0")
                        && out.contains("hello on " + JavaVersionsTest.major(older) + "\n")
                        && !out.contains("error:"),
                out
        );
    }

    @Test
    void githubAnnotations(@TempDir Path tmp) {
        Session s = new Session(tmp);
        s.env("GITHUB_ACTIONS", "true").env("JPM_ANNOTATIONS", "1").env("GITHUB_WORKSPACE", s.project.toString());
        Fs.write(
                s.project.resolve("project.jsonc"),
                "{\n  \"name\": \"app\",\n  \"version\": \"1.0.0\",\n  \"licence\": \"MIT\"\n}\n"
        );
        s.jpm("build");
        Fs.write(
                s.project.resolve("project.jsonc"),
                "{\n  \"name\": \"app\",\n  \"version\": \"1.0.0\",\n  \"license\": \"MIT\"\n}\n"
        );
        Fs.write(s.project.resolve("src/app/A.java"), "package app; public class A { }");
        s.jpm("check", "--no-test");
        s.env("JPM_ANNOTATIONS", "0");
        s.jpm("check", "--no-test");
        s.verify("github-annotations");
    }

    @Test
    @DisabledOnOs(value = OS.WINDOWS, disabledReason = "the pinned jpm of this test is a shell script")
    void runsThePinnedJpm(@TempDir Path tmp) throws Exception {
        Session s = new Session(tmp);
        Path release = tmp.resolve("release");
        String script = "#!/bin/sh\necho \"jpm 9.9.9 runs: $* (JPM_PINNED=$JPM_PINNED)\"\nexit 3\n";
        StringBuilder sums = new StringBuilder();
        for (String asset : List.of("jpm-linux-x64", "jpm-linux-arm64", "jpm-macos-x64", "jpm-macos-arm64")) {
            Fs.write(release.resolve(asset), script);
            sums.append(Hash.sha256(release.resolve(asset))).append("  ").append(asset).append('\n');
        }
        Fs.write(release.resolve("SHA256SUMS"), sums.toString());
        s.env("JPM_INSTALL_BASE", release.toUri().toString());
        Fs.write(
                s.project.resolve("project.jsonc"),
                "{ \"name\": \"app\", \"version\": \"1.0.0\", \"jpm\": \"9.9.9\", \"workspace\": [\"core\"] }\n"
        );
        Fs.write(s.project.resolve("core/project.jsonc"), "{ \"name\": \"core\" }\n");
        s.jpm("build", "--release");
        s.jpmIn("core", "-v", "test");
        s.jpm("--version");
        s.env("JPM_NO_PIN", "1");
        s.jpm("install");
        s.env("JPM_NO_PIN", "");
        for (String asset : List.of("jpm-linux-x64", "jpm-linux-arm64", "jpm-macos-x64", "jpm-macos-arm64")) {
            Fs.write(release.resolve(asset), "#!/bin/sh\necho tampered\n");
        }
        Fs.write(
                s.project.resolve("project.jsonc"),
                "{ \"name\": \"app\", \"version\": \"1.0.0\", \"jpm\": \"9.9.10\", \"workspace\": [\"core\"] }\n"
        );
        s.jpm("build");
        Fs.write(
                s.project.resolve("project.jsonc"),
                "{ \"name\": \"app\", \"version\": \"1.0.0\", \"jpm\": \"0.18.0\" }\n"
        );
        s.jpm("build");
        s.env("JPM_NO_PIN", "1");
        Fs.write(
                s.project.resolve("project.jsonc"),
                "{ \"name\": \"app\", \"version\": \"1.0.0\", \"jpm\": \"0.20\" }\n"
        );
        s.jpm("install");
        Fs.write(s.project.resolve("core/project.jsonc"), "{ \"name\": \"core\", \"jpm\": \"9.9.9\" }\n");
        Fs.write(
                s.project.resolve("project.jsonc"),
                "{ \"name\": \"app\", \"version\": \"1.0.0\", \"workspace\": [\"core\"] }\n"
        );
        s.jpm("install");
        s.verify("pinned-jpm");
    }

    @Test
    @DisabledOnOs(value = OS.WINDOWS, disabledReason = "the pinned jpm of this test is a shell script")
    void runsTheJpmARangeIsLockedTo(@TempDir Path tmp) {
        Session s = new Session(tmp);
        Path jpm = tmp.resolve("git/java-package-manager/jpm");
        Fs.write(jpm.resolve("README.md"), "jpm\n");
        git(jpm, "init", "-q", "-b", "main");
        git(jpm, "add", "-A");
        git(jpm, "commit", "-qm", "jpm");
        for (String v : List.of("0.20.0", "0.36.0", "97.0.0", "97.0.1", "98.1.0", "99.0.0-beta.0", "canary"))
            git(jpm, "tag", v);
        s.env("JPM_GIT_BASE_GITHUB", tmp.resolve("git").toUri().toString());
        for (String v : List.of("0.36.0", "97.0.0", "97.0.1", "98.1.0"))
            executable(s.home.resolve("versions/" + v + "/jpm"), "#!/bin/sh\necho \"jpm " + v + " runs: $*\"\n");
        String manifest = "{ \"name\": \"app\", \"version\": \"1.0.0\", \"jpm\": \"%s\" }\n";
        Path file = s.project.resolve("project.jsonc");

        Fs.write(file, manifest.formatted("~97.0.0"));
        s.jpm("build");
        s.jpm("version");
        s.env("JPM_NO_PIN", "1");
        s.jpm("install", "--frozen");
        s.jpm("install");
        s.show("project.lock");
        git(jpm, "tag", "97.0.2");
        s.jpm("install", "--frozen");
        s.jpm("update", "--check");
        s.jpm("update", "jpm");
        s.jpm("update", "--latest");
        s.show("project.jsonc");
        s.jpm("update", "--check", "jpm");
        s.env("JPM_NO_PIN", "");
        s.jpm("build");
        s.jpm("version");

        Fs.write(file, manifest.formatted("0.36.0"));
        s.jpm("version");
        s.jpm("update", "--check", "jpm");
        s.jpm("update", "jpm");
        s.jpm("update", "--latest", "jpm");
        s.show("project.jsonc");
        s.jpm("--offline", "build");

        Fs.write(file, manifest.formatted("~0.36.0"));
        s.jpm("build");
        Fs.write(file, manifest.formatted("^90"));
        s.jpm("--offline", "build");
        s.verify("jpm-version-range");
    }

    private static void executable(Path file, String script) {
        Fs.write(file, script);
        assertTrue(file.toFile().setExecutable(true));
    }

    @Test
    void updatesProjectExtensions(@TempDir Path tmp) {
        Session s = new Session(tmp);
        Path ext = tmp.resolve("git/me/jpm-hello");
        String main =
                "package hello; public class Main { public static void main(String[] a) { System.out.println(\"hello "
                        + "VERSION\"); } }";
        git(tmp, "init", "-q", "-b", "main", ext.toString());
        for (String v : List.of("1.0.0", "1.1.0", "2.0.0")) {
            Fs.write(ext.resolve("src/hello/Main.java"), main.replace("VERSION", v));
            Fs.write(
                    ext.resolve("project.jsonc"),
                    "{ \"name\": \"jpm-hello\", \"version\": \"" + v
                            + "\", \"extension\": { \"id\": \"me/hello\", \"commands\": { \"hello\": { \"run\": "
                            + "[\"java:hello.Main\"], \"arguments\": [{ \"name\": \"words\", \"repeatable\": true }] } "
                            + "} } }"
            );
            git(ext, "add", "-A");
            git(ext, "commit", "-qm", v);
            git(ext, "tag", v);
            if (v.equals("1.0.0")) {
                s.env("JPM_GIT_BASE_GITHUB", tmp.resolve("git").toUri().toString());
                s.repo.publish("org.example:lib:1.0.0");
                Fs.write(
                        s.project.resolve("project.jsonc"),
                        "{\n  \"name\": \"app\",\n  \"version\": \"1.0.0\",\n  \"java\": \"21\",\n"
                                + "  \"runtime\": {\n    \"org.example:lib\": \"^1.0.0\"\n  },\n"
                                + "  \"extensions\": {\n    \"github:me/jpm-hello\": \"^1.0.0\"\n  }\n}\n"
                );
                s.jpm("install");
            }
        }
        s.repo.publish("org.example:lib:1.1.0");
        s.jpm("update", "--check");
        s.jpm("update", "--extensions", "--check");
        s.jpm("update", "--extensions");
        s.jpm("hello");
        s.jpm("update", "--check", "hello");
        s.jpm("update", "--latest", "jpm-hello");
        s.show("project.jsonc");
        s.jpm("hello");
        s.jpm("update", "--check");
        s.jpm("update", "--extensions", "--check");
        s.jpm("update", "--extensions", "--latest");
        s.show("project.jsonc");
        s.jpm("update", "--extensions", "hello");
        s.verify("project-extension-updates");
    }

    @Test
    void checksGlobalExtensionsForUpdates(@TempDir Path tmp) {
        Session s = new Session(tmp);
        Path ext = tmp.resolve("git/me/jpm-hello");
        String main =
                "package hello; public class Main { public static void main(String[] a) { System.out.println(\"hello "
                        + "VERSION\"); } }";
        git(tmp, "init", "-q", "-b", "main", ext.toString());
        for (String v : List.of("1.0.0", "1.1.0", "2.0.0")) {
            Fs.write(ext.resolve("src/hello/Main.java"), main.replace("VERSION", v));
            Fs.write(
                    ext.resolve("project.jsonc"),
                    "{ \"name\": \"jpm-hello\", \"version\": \"" + v
                            + "\", \"extension\": { \"id\": \"me/hello\", \"commands\": { \"hello\": { \"run\": "
                            + "[\"java:hello.Main\"], \"arguments\": [{ \"name\": \"words\", \"repeatable\": true }] } "
                            + "} } }"
            );
            git(ext, "add", "-A");
            git(ext, "commit", "-qm", v);
            git(ext, "tag", v);
            if (v.equals("1.0.0")) {
                s.env("JPM_GIT_BASE_GITHUB", tmp.resolve("git").toUri().toString());
                s.jpm("add", "-g", "github:me/jpm-hello@^1.0.0");
                s.jpm("update", "-g", "--check");
            }
        }
        s.jpm("update", "-g", "--check");
        s.jpm("x", "hello");
        s.jpm("update", "-g", "--check", "--latest");
        s.jpm("update", "--check");
        s.jpm("update", "-g");
        s.jpm("update", "-g", "--check", "hello");
        s.verify("global-extension-updates");
    }

    @Test
    void projectExtensions(@TempDir Path tmp) {
        Session s = new Session(tmp);
        Path ext = tmp.resolve("git/me/jpm-hello");
        String main = "package hello; public class Main { public static void main(String[] a) {"
                + " System.out.println(\"hello %s from VERSION, manifest: \" + "
                + "String.valueOf(System.getenv(\"JPM_CONFIG\")).contains(\"\\\"app\\\"\")"
                + " + \", own classpath and java: \" + "
                + "(String.valueOf(System.getenv(\"JPM_EXTENSION_CLASSPATH\")).contains(\"jpm-hello\")"
                + " && new java.io.File(String.valueOf(System.getenv(\"JPM_EXTENSION_JAVA\"))).canExecute())); } }";
        Fs.write(
                ext.resolve("src/hello/Main.java"),
                main.replace("%s", "\" + String.join(\" \", a) + \"").replace("VERSION", "1.0.0")
        );
        Fs.write(
                ext.resolve("project.jsonc"),
                "{ \"name\": \"jpm-hello\", \"version\": \"1.0.0\", \"extension\": { \"id\": \"me/hello\", "
                        + "\"commands\": { \"hello\": { \"run\": [\"java:hello.Main\"], \"arguments\": [{ \"name\": "
                        + "\"words\", \"repeatable\": true }] } } } }"
        );
        git(ext, "init", "-q", "-b", "main");
        git(ext, "add", "-A");
        git(ext, "commit", "-qm", "1.0.0");
        git(ext, "tag", "1.0.0");
        Fs.write(
                ext.resolve("src/hello/Main.java"),
                main.replace("%s", "\" + String.join(\" \", a) + \"").replace("VERSION", "1.1.0")
        );
        Fs.write(
                ext.resolve("project.jsonc"),
                "{ \"name\": \"jpm-hello\", \"version\": \"1.1.0\", \"extension\": { \"id\": \"me/hello\", "
                        + "\"commands\": { \"hello\": { \"run\": [\"java:hello.Main\"], \"arguments\": [{ \"name\": "
                        + "\"words\", \"repeatable\": true }] } } } }"
        );
        git(ext, "commit", "-qam", "1.1.0");
        git(ext, "tag", "1.1.0");
        s.env("JPM_GIT_BASE_GITHUB", tmp.resolve("git").toUri().toString());
        Fs.write(
                s.project.resolve("project.jsonc"),
                "{\n  \"name\": \"app\",\n  \"version\": \"1.0.0\",\n  \"java\": \"21\"\n}\n"
        );
        s.jpm("maven-publish");
        s.jpmIn("..", "maven-publish");
        s.jpm("install");
        s.jpm("add", "-g", "github:me/jpm-hello@1.0.0");
        s.jpm("hello", "world");
        s.jpm("x", "hello", "world");
        s.jpm("add", "github:me/jpm-hello");
        s.show("project.jsonc");
        s.jpm("hello", "world");
        s.jpmIn("..", "hello", "outside");
        s.jpmIn("..", "x", "hello", "outside");
        Fs.deleteTree(s.project.resolve(".cache"));
        s.jpm("install", "--frozen");
        s.jpm("hello", "again");
        s.jpm("remove", "hello");
        s.show("project.jsonc");
        Fs.write(
                s.project.resolve("project.jsonc"),
                "{\n  \"name\": \"app\",\n  \"version\": \"1.0.0\",\n  \"java\": \"21\",\n"
                        + "  \"extensions\": { \"hello\": { \"loud\": true } }\n}\n"
        );
        s.jpm("install");
        s.verify("project-extensions");
    }

    /**
     * One extension installed globally and declared by the project too (ADR 0030): `jpm` runs the project's version,
     * for its command, its alias, its after-run and completion, and knows nothing of the global ones, which
     * `jpm x` runs, in the project and outside it.
     */
    @Test
    void anExtensionInBothScopes(@TempDir Path tmp) {
        Session s = new Session(tmp);
        Path ext = tmp.resolve("git/me/twice");
        for (String v : List.of("1.0.0", "1.1.0")) {
            Fs.write(
                    ext.resolve("src/twice/Main.java"),
                    "package twice; public class Main { public static void main(String[] a) {"
                            + " System.out.println(\"twice " + v + " got [\" + String.join(\" \", a) + \"]\"); } }"
            );
            Fs.write(
                    ext.resolve("src/twice/After.java"),
                    "package twice; public class After { public static void main(String[] a) {"
                            + " System.out.println(\"twice " + v + " after the build\"); } }"
            );
            Fs.write(
                    ext.resolve("project.jsonc"),
                    "{ \"name\": \"twice\", \"version\": \"" + v + "\", \"extension\": { \"id\": \"me/twice\","
                            + " \"commands\": { \"twice\": { \"run\": [\"java:twice.Main\"], \"aliases\": "
                            + "[\"publish\"],"
                            + " \"arguments\": [{ \"name\": \"words\", \"repeatable\": true }], \"options\": { "
                            + "\"--dry-run\": {} } } },"
                            + " \"after\": { \"build\": [\"java:twice.After\"] } } }"
            );
            if (v.equals("1.0.0")) git(ext, "init", "-q", "-b", "main");
            git(ext, "add", "-A");
            git(ext, "commit", "-qm", v);
            git(ext, "tag", v);
        }
        extension(tmp, "other", """
                { "id": "me/other", "commands": { "other": { "run": ["java:other.Main"], "aliases": ["publish"], "options": { "--dry-run": {} } } } }""");
        s.env("JPM_GIT_BASE_GITHUB", tmp.resolve("git").toUri().toString());
        Fs.write(
                s.project.resolve("project.jsonc"),
                "{\n  \"name\": \"app\",\n  \"version\": \"1.0.0\",\n  \"java\": \"21\"\n}\n"
        );
        Fs.write(s.project.resolve("src/app/App.java"), "package app; public class App { }");
        s.jpm("add", "-g", "github:me/twice@1.0.0");
        s.jpm("add", "github:me/twice@1.1.0");
        s.jpm("add", "-g", "github:me/other");
        s.jpm("update", "-g", "other");
        s.jpm("install");
        s.jpm("twice", "here");
        s.jpm("x", "twice", "here");
        s.jpmIn("..", "x", "twice", "outside");
        s.jpm("other");
        s.jpm("publish", "--help");
        s.jpm("publish", "--dry-run");
        s.jpm("build");
        s.jpm("x", "publish", "--help");
        s.jpm("x", "publish", "--dry-run");
        s.jpm("x", "twice", "--help");
        s.jpm("__complete", "jpm", "0", "tw");
        s.jpm("__complete", "jpm", "0", "oth");
        s.jpm("__complete", "jpm", "1", "x", "oth");
        s.jpm("__complete", "jpmx", "1", "other", "--");
        s.verify("extension-scopes");
    }

    /**
     * `jpm x` with extensions that are not installed (ADR 0030): by dependency, with and without a version, the
     * command named or left out, in a project and outside one, leaving the project and the global extensions alone;
     * and "scope": `jpm add -g` and `jpm x` refuse "project", a project refuses "global".
     */
    @Test
    void runsAnExtensionOnce(@TempDir Path tmp) {
        Session s = new Session(tmp);
        extension(tmp, "hello", """
                { "id": "me/jpm-hello", "commands": {
                  "hello": { "description": "Say hello", "run": ["java:hello.Main"], "arguments": [{ "name": "words", "repeatable": true }], "options": { "--loud": {} } },
                  "hello twice": { "run": ["java:hello.Main", "twice"] },
                  "bye": { "run": ["java:hello.Main", "bye"] } } }""");
        extension(tmp, "pair", """
                { "id": "me/pair", "commands": { "left": { "run": ["java:pair.Main"] }, "right": { "run": ["java:pair.Main"] } } }""");
        extension(tmp, "shop", """
                { "id": "me/shop", "scope": "project", "commands": { "shop": { "run": ["java:shop.Main"], "requires": ["build"] } } }""");
        extension(tmp, "machine", """
                { "id": "me/machine", "scope": "global", "commands": { "machine": { "run": ["java:machine.Main"] } } }""");
        extension(tmp, "silent", """
                { "id": "me/silent", "after": { "build": ["java:silent.After"] } }""");
        s.env("JPM_GIT_BASE_GITHUB", tmp.resolve("git").toUri().toString());
        String manifest = "{\n  \"name\": \"app\",\n  \"version\": \"1.0.0\",\n  \"java\": \"21\"\n}\n";
        Fs.write(s.project.resolve("project.jsonc"), manifest);
        Fs.write(s.project.resolve("src/app/App.java"), "package app; public class App { }");
        s.jpm("x", "github:me/hello", "big", "world", "--loud");
        s.jpm("x", "github:me/hello@1.0.0", "twice");
        s.jpmIn("..", "x", "github:me/hello", "bye");
        s.jpm("--offline", "x", "github:me/hello", "again");
        s.jpm("x", "github:me/hello", "--help");
        s.jpm("x", "github:me/hello", "--nope");
        s.jpm("x", "github:me/pair");
        s.jpm("x", "github:me/pair", "right");
        s.jpm("x", "github:me/silent");
        s.jpm("x", "github:me/shop");
        s.jpm("add", "-g", "github:me/shop");
        s.jpm("add", "github:me/shop");
        s.jpm("shop");
        s.jpm("x", "github:me/machine");
        s.jpm("add", "github:me/machine");
        s.show("project.jsonc");
        s.jpm("x", "hello");
        s.jpm("x", "nothing@1.0.0");
        s.jpm("x", "org.example:lib");
        s.jpm("x");
        s.jpm("x", "--nope", "hello");
        s.jpm("x", "--help");
        assertTrue(Files.notExists(s.home.resolve("global/me")), "nothing was installed globally");
        assertTrue(Fs.read(s.project.resolve("project.jsonc")).contains("github:me/shop"));
        s.verify("extension-once");
    }

    /**
     * A Git extension in {@code tmp/git/me/<name>}, tagged 1.0.0: a class {@code <name>.Main} that prints what it got
     * (and fails when it got --fail), a class {@code <name>.After}, and {@code extension} as its manifest.
     */
    static void extension(Path tmp, String name, String extension) {
        extension(tmp, name, "1.0.0", extension);
    }

    static void extension(Path tmp, String name, String version, String extension) {
        Path dir = tmp.resolve("git/me/" + name);
        Fs.write(
                dir.resolve("src/" + name + "/Main.java"),
                "package " + name + "; public class Main { public static void main(String[] a) {"
                        + " if (java.util.List.of(a).contains(\"--silent\")) return;"
                        + " System.out.println(\"" + name + " got [\" + String.join(\" \", a) + \"]\");"
                        + " if (java.util.List.of(a).contains(\"--fail\")) System.exit(4); } }"
        );
        Fs.write(
                dir.resolve("src/" + name + "/After.java"),
                "package " + name + "; public class After { public static void main(String[] a) {"
                        + " System.out.println(\"" + name + " after the build\"); } }"
        );
        Fs.write(
                dir.resolve("project.jsonc"),
                "{ \"name\": \"" + name + "\", \"version\": \"" + version + "\", \"extension\": " + extension + " }"
        );
        git(dir, "init", "-q", "-b", "main");
        git(dir, "add", "-A");
        git(dir, "commit", "-qm", version);
        git(dir, "tag", version);
    }

    /**
     * Four extensions on the alias publish (ADR 0023): each gets only the options it declares, the requires run once
     * before them, the one that declares --dry-run with a value is left out with one warning, failures and --fail-fast, calls checked before anything runs, after-runs, and unknown commands. Short
     * forms (ADR 0025) reach each extension as their long forms, and the one whose -n means another option is
     * left out too.
     */
    @Test
    void extensionAliases(@TempDir Path tmp) {
        Session s = new Session(tmp);
        extension(tmp, "beta", """
                { "id": "me/beta", "commands": { "beta": { "run": ["java:beta.Main", "--from-beta"], "requires": ["build"], "aliases": ["publish"],
                  "options": { "--dry-run": { "short": "-n" }, "--fail": {}, "--silent": {}, "--target": { "argument": "name", "short": "-t" } } } } }""");
        extension(tmp, "alpha", """
                { "id": "me/alpha", "description": "Alpha",
                  "commands": { "alpha": { "description": "Publish with alpha", "run": ["java:alpha.Main"], "requires": ["build --release"],
                    "aliases": ["publish"], "arguments": [{ "name": "target", "argument": "name" }],
                    "options": { "--dry-run": { "description": "Show only", "short": "-n" }, "--module": { "argument": "module", "repeatable": true, "short": "-m" },
                      "--silent": {} } } },
                  "after": { "build": ["java:alpha.After"] } }""");
        extension(tmp, "gamma", """
                { "id": "me/gamma", "commands": { "gamma": { "run": ["java:gamma.Main"], "aliases": ["publish"],
                  "options": { "--dry-run": { "argument": "level" } } } } }""");
        extension(tmp, "delta", """
                { "id": "me/delta", "commands": { "delta": { "run": ["java:delta.Main"], "aliases": ["publish"],
                  "options": { "--draft": { "short": "-n" } } } } }""");
        extension(tmp, "copy", """
                { "id": "you/alpha", "commands": { "alpha": { "run": ["java:copy.Main"] } } }""");
        s.env("JPM_GIT_BASE_GITHUB", tmp.resolve("git").toUri().toString());
        Fs.write(
                s.project.resolve("project.jsonc"),
                "{\n  \"name\": \"app\",\n  \"version\": \"1.0.0\",\n  \"java\": \"21\"\n}\n"
        );
        Fs.write(s.project.resolve("src/app/App.java"), "package app; public class App { }");
        s.jpm("add", "github:me/beta", "github:me/alpha");
        s.jpm("add", "github:me/gamma");
        s.jpm("add", "github:me/delta");
        s.jpm("add", "github:me/copy");
        s.jpm("publish", "--help");
        s.jpm("publish", "--dry-run", "--module", "app", "--target", "central");
        s.jpm("publish", "-n", "-m=app", "-t", "central");
        s.jpm("publish", "--silent");
        s.jpm("publish", "--fail");
        s.jpm("publish", "--fail", "--fail-fast");
        s.jpm("publish", "--parallel");
        s.jpm("publish", "central");
        s.jpm("publish", "--nope");
        s.jpm("alpha", "central", "--module", "app");
        s.jpm("alpha", "-m", "app", "central");
        s.jpm("alpha", "--help");
        s.jpm("alpha", "-mn");
        s.jpm("alpha", "one", "two");
        s.jpm("gamma", "--dry-run", "full");
        s.jpm("gamma", "--help");
        s.jpm("delta", "-n");
        s.jpm("nothing");
        s.jpm("nothing", "--help");
        s.jpm("mc-publish");
        s.jpm("__complete", "jpm", "0", "al");
        s.jpm("__complete", "jpm", "1", "publish", "--");
        s.jpm("__complete", "jpm", "2", "alpha", "--module", "");
        s.jpm("__complete", "jpm", "1", "alpha", "-");
        s.jpm("__complete", "jpm", "2", "alpha", "-m", "");
        s.verify("extension-aliases");
    }

    /**
     * A native extension whose release has a binary for the platform runs that binary, downloaded and checked against
     * the release's SHA256SUMS; one that does not match fails the install, and a release without one is built from
     * source. The extension's "nativeArgs" make native-image fail at once, so that no machine builds it for minutes.
     */
    @Test
    @DisabledOnOs(value = OS.WINDOWS, disabledReason = "the released binary is a shell script")
    void nativeExtensionsFromTheirRelease(@TempDir Path tmp) {
        Session s = new Session(tmp);
        Path ext = tmp.resolve("git/me/jpm-hello");
        Fs.write(
                ext.resolve("src/hello/Main.java"),
                "package hello; public class Main { public static void main(String[] a) {"
                        + " System.out.println(\"hello from the JVM: \" + String.join(\" \", a)); } }"
        );
        git(ext, "init", "-q", "-b", "main");
        String asset = "jpm-hello-" + InstalledExtension.os() + "-" + InstalledExtension.arch();
        String binary = "#!/bin/sh\necho \"hello from the release binary: $*\"\necho \"JPM_JAVA_HOME=$JPM_JAVA_HOME\"\n"
                + "[ -n \"$JPM_EXTENSION_CLASSPATH\" ] && echo \"with the extension's classpath\"\n";
        for (String tag : List.of("1.0.0", "1.1.0", "1.2.0")) {
            Fs.write(
                    ext.resolve("project.jsonc"),
                    "{ \"name\": \"jpm-hello\", \"version\": \"" + tag
                            + "\", \"nativeArgs\": [\"--jpm-e2e-no-native-build\"],"
                            + " \"extension\": { \"id\": \"me/jpm-hello\", \"native\": true, \"commands\": { "
                            + "\"hello\": { \"run\": [\"java:hello.Main\"],"
                            + " \"arguments\": [{ \"name\": \"words\", \"repeatable\": true }] } } } }"
            );
            git(ext, "add", "-A");
            git(ext, "commit", "-qm", tag);
            git(ext, "tag", tag);
            Path release = tmp.resolve("releases/me/jpm-hello/releases/download/" + tag);
            Fs.write(release.resolve(asset), binary);
            String sha = Hash.sha256(release.resolve(asset));
            if (tag.equals("1.1.0"))
                Fs.write(release.resolve(asset), binary.replace("release binary", "tampered binary"));
            Fs.write(
                    release.resolve("SHA256SUMS"),
                    (tag.equals("1.2.0") ? sha + "  jpm-hello-plan9-x64\n" : sha + "  " + asset + "\n")
            );
        }
        s.env("JPM_GIT_BASE_GITHUB", tmp.resolve("git").toUri().toString());
        s.env("JPM_RELEASE_BASE_GITHUB", tmp.resolve("releases").toUri().toString());
        Fs.write(
                s.project.resolve("project.jsonc"),
                "{ \"name\": \"app\", \"version\": \"1.0.0\", \"extensions\": { \"github:me/jpm-hello\": \"1.0.0\" } "
                        + "}"
        );
        s.jpm("install");
        s.jpm("hello", "world");
        s.jpm("x", "github:me/jpm-hello@1.0.0", "once");
        s.env("JPM_EXTENSION_BINARIES", "0");
        s.jpm("hello", "world");
        s.env("JPM_EXTENSION_BINARIES", null);
        Fs.write(
                s.project.resolve("project.jsonc"),
                "{ \"name\": \"app\", \"version\": \"1.0.0\", \"extensions\": { \"github:me/jpm-hello\": \"1.1.0\" } "
                        + "}"
        );
        s.jpm("install");
        Fs.write(
                s.project.resolve("project.jsonc"),
                "{ \"name\": \"app\", \"version\": \"1.0.0\", \"extensions\": { \"github:me/jpm-hello\": \"1.2.0\" } "
                        + "}"
        );
        s.jpmUnrecorded("install");
        s.jpm("hello", "world");
        s.jpm("x", "github:me/jpm-hello@1.2.0", "never built natively");
        s.verify("native-extension-release");
    }

    /**
     * An extension in another language than Java has no sources: jpm runs the program its release has for the platform,
     * and downloads it on the call when it is gone. A program that does not match SHA256SUMS fails the install; one the
     * release does not have fails only the call.
     */
    @Test
    @DisabledOnOs(value = OS.WINDOWS, disabledReason = "the released program is a shell script")
    void programsFromAnExtensionsRelease(@TempDir Path tmp) {
        Session s = new Session(tmp);
        Path ext = tmp.resolve("git/me/tool");
        String asset = InstalledExtension.programAsset("tool-{os}-{arch}");
        String program = "#!/bin/sh\necho \"tool: $*\"\n";
        for (String tag : List.of("1.0.0", "1.1.0", "1.2.0")) {
            Fs.write(
                    ext.resolve("project.jsonc"),
                    "{ \"name\": \"tool\", \"version\": \"" + tag + "\", \"extension\": { \"id\": \"me/tool\","
                            + " \"commands\": { \"tool\": { \"run\": [\"release:tool-{os}-{arch}\", \"lint\"],"
                            + " \"arguments\": [{ \"name\": \"words\", \"repeatable\": true }] } } } }"
            );
            if (tag.equals("1.0.0")) git(ext, "init", "-q", "-b", "main");
            git(ext, "add", "-A");
            git(ext, "commit", "-qm", tag);
            git(ext, "tag", tag);
            Path release = tmp.resolve("releases/me/tool/releases/download/" + tag);
            Fs.write(release.resolve(asset), program);
            String sha = Hash.sha256(release.resolve(asset));
            if (tag.equals("1.1.0")) Fs.write(release.resolve(asset), program.replace("tool:", "tampered:"));
            Fs.write(release.resolve("SHA256SUMS"), sha + "  " + (tag.equals("1.2.0") ? "tool-plan9" : asset) + "\n");
        }
        s.env("JPM_GIT_BASE_GITHUB", tmp.resolve("git").toUri().toString());
        s.env("JPM_RELEASE_BASE_GITHUB", tmp.resolve("releases").toUri().toString());
        Fs.write(s.project.resolve("project.jsonc"), "{ \"name\": \"app\", \"version\": \"1.0.0\" }");
        s.jpm("add", "github:me/tool@1.0.0");
        s.jpm("tool", "a", "b");
        Fs.deleteTree(s.home.resolve("native"));
        s.jpm("tool", "again");
        s.jpm("x", "github:me/tool@1.0.0", "once");
        for (String tag : List.of("1.1.0", "1.2.0")) {
            Fs.write(
                    s.project.resolve("project.jsonc"),
                    "{ \"name\": \"app\", \"version\": \"1.0.0\", \"extensions\": { \"github:me/tool\": \"" + tag
                            + "\" } }"
            );
            if (tag.equals("1.1.0")) s.jpm("install");
            else s.jpmUnrecorded("install");
        }
        s.jpmUnrecorded("tool", "nothing");
        s.verify("programs-from-a-release");
    }

    /**
     * An extension runs on the JDK its "java" names, not on the machine's or the project's: here a "JDK 99" whose
     * programs say so before they start the real ones.
     */
    @Test
    @DisabledOnOs(value = OS.WINDOWS, disabledReason = "the JDK's programs are shell scripts")
    void anExtensionRunsOnItsOwnJdk(@TempDir Path tmp) {
        Session s = new Session(tmp);
        ownJdk(tmp, s);
        Path jdk = s.home.resolve("jdks/temurin-99.0.1");
        for (String tool : List.of("java", "javac")) {
            Path file = jdk.resolve("bin").resolve(tool);
            Fs.write(
                    file,
                    "#!/bin/sh\n" + (tool.equals("java") ? "echo \"started by JDK 99\"\n" : "")
                            + "exec \"" + Path.of(System.getProperty("java.home"), "bin", tool) + "\" \"$@\"\n"
            );
            assertTrue(file.toFile().setExecutable(true));
        }
        Fs.write(jdk.resolve("release"), "IMPLEMENTOR=\"Eclipse Adoptium\"\nJAVA_VERSION=\"99.0.1\"\n");
        Fs.write(jdk.resolve(".jpm-jdk"), "temurin\n99.0.1\n");
        Fs.write(
                s.project.resolve("project.jsonc"),
                "{ \"name\": \"app\", \"version\": \"1.0.0\", \"java\": \"21\","
                        + " \"extensions\": { \"github:me/own\": \"1.0.0\" } }"
        );
        String out = s.jpm("own", "command");
        String home = "JPM_JAVA_HOME ends with temurin-99.0.1: true, has JPM_EXTENSION_JAVA: true";
        assertTrue(out.contains("started by JDK 99\nown got command, " + home), out);
        out = s.jpm("build");
        assertTrue(out.contains("started by JDK 99\nown got after, " + home), out);
        out = s.jpm("check", "--no-test");
        assertTrue(out.contains("started by JDK 99\nown got check, " + home), out);
    }

    @Test
    void anExtensionWhoseJdkIsMissingSaysSo(@TempDir Path tmp) {
        Session s = new Session(tmp);
        ownJdk(tmp, s);
        String out = s.jpm("add", "-g", "github:me/own");
        assertTrue(out.contains("me/own needs the JDK its \"java\" names: 99 is not installed. Installed: "), out);
        assertTrue(out.contains("run `jpm jvm install 99`"), out);
    }

    private static void ownJdk(Path tmp, Session s) {
        Path ext = tmp.resolve("git/me/own");
        Fs.write(ext.resolve("src/own/Main.java"), """
                package own;
                public class Main {
                    public static void main(String[] a) {
                        String home = String.valueOf(System.getenv("JPM_JAVA_HOME"));
                        System.out.println("own got " + String.join(" ", a) + ", JPM_JAVA_HOME ends with temurin-99.0.1: "
                                + home.endsWith("temurin-99.0.1") + ", has JPM_EXTENSION_JAVA: "
                                + String.valueOf(System.getenv("JPM_EXTENSION_JAVA")).startsWith(home));
                    }
                }
                """);
        Fs.write(ext.resolve("project.jsonc"), """
                { "name": "own", "version": "1.0.0", "java": "99", "target": "21", "extension": { "id": "me/own",
                  "commands": { "own": { "run": ["java:own.Main"], "arguments": [{ "name": "words", "repeatable": true }] } },
                  "after": { "build": ["java:own.Main", "after"] },
                  "checks": { "own": { "run": ["java:own.Main", "check"] } } } }
                """);
        git(ext, "init", "-q", "-b", "main");
        git(ext, "add", "-A");
        git(ext, "commit", "-qm", "1.0.0");
        git(ext, "tag", "1.0.0");
        s.env("JPM_GIT_BASE_GITHUB", tmp.resolve("git").toUri().toString());
    }

    /**
     * A global extension whose "run" is a file of its own picked by {os} and {arch}, and whose "resolve" provides an
     * ext: dependency (a jar it makes, and a Maven dependency).
     */
    @Test
    @DisabledOnOs(value = OS.WINDOWS, disabledReason = "the extension's tool is a shell script")
    void extensionFilesAndDependencies(@TempDir Path tmp) {
        Session s = new Session(tmp);
        money(s.repo);
        Path ext = tmp.resolve("git/me/fakeserver");
        Fs.write(ext.resolve("src/fake/Resolve.java"), """
                package fake;
                public class Resolve {
                    public static void main(String[] a) throws Exception {
                        java.nio.file.Path jar = java.nio.file.Path.of(System.getenv("JPM_EXTENSION_CACHE"), a[0] + ".jar");
                        java.nio.file.Files.createDirectories(jar.getParent());
                        try (var out = new java.util.jar.JarOutputStream(java.nio.file.Files.newOutputStream(jar))) {
                            out.putNextEntry(new java.util.jar.JarEntry("fake/server.txt"));
                        }
                        System.err.println("resolving " + a[0] + " " + a[1]);
                        String v = a[1].equals("latest") ? "2.0" : a[1];
                        System.out.println("{\\"version\\": \\"" + v + "\\", \\"jars\\": [\\"" + jar + "\\"],"
                                + " \\"dependencies\\": { \\"org.example:money\\": \\"1.0.0\\" }}");
                    }
                }
                """);
        String os = InstalledExtension.os(), arch = InstalledExtension.arch();
        Path tool = ext.resolve("bin/tool-" + os + "-" + arch);
        Fs.write(tool, "#!/bin/sh\necho \"tool on " + os + " got $*\"\necho \"caches in $JPM_EXTENSION_CACHE\"\n");
        assertTrue(tool.toFile().setExecutable(true));
        Fs.write(ext.resolve("project.jsonc"), """
                { "name": "fakeserver", "version": "1.0.0", "extension": { "id": "me/fakeserver",
                  "commands": { "fake-tool": { "run": ["bin/tool-{os}-{arch}", "--first"], "options": { "--x": {} } } },
                  "resolve": ["java:fake.Resolve"] } }
                """);
        git(ext, "init", "-q", "-b", "main");
        git(ext, "add", "-A");
        git(ext, "commit", "-qm", "1.0.0");
        git(ext, "tag", "1.0.0");
        s.env("JPM_GIT_BASE_GITHUB", tmp.resolve("git").toUri().toString());
        s.jpm("add", "-g", "github:me/fakeserver");
        String out = s.jpm("x", "fake-tool", "--x");
        assertTrue(out.contains("tool on " + os + " got --first --x"), out);
        Fs.write(
                s.project.resolve("project.jsonc"),
                "{ \"name\": \"plugin\", \"version\": \"1.0.0\", \"java\": \"21\","
                        + " \"dev\": { \"ext:fakeserver/server\": \"latest\" } }"
        );
        Fs.write(
                s.project.resolve("src/plugin/P.java"),
                "package plugin; public class P { org.example.money.Money m; }"
        );
        String build = s.jpm("build");
        assertTrue(
                build.contains("resolving server latest")
                        && build.contains("Compiled plugin")
                        && !build.contains("error"),
                build
        );
        String lock = Fs.read(s.project.resolve("project.lock"));
        assertTrue(lock.contains("\"ext:fakeserver/server\": { \"version\": \"2.0\""), lock);
        Path cached = s.home.resolve("extension-cache/me/fakeserver/server.jar");
        assertTrue(Files.isRegularFile(cached), "the extension caches in a folder of its own");
        assertTrue(out.contains("caches in " + cached.getParent()), "commands get the same folder: " + out);
        s.jpmUnrecorded("cache", "clean", "extension-cache");
        assertTrue(Files.notExists(cached));
    }

    /**
     * ext: dependencies come from the extension the project declares, in its locked version, whatever is installed
     * globally, so a clone builds without one. Each of the two waits for the other to be asked for.
     */
    @Test
    void projectExtensionsProvideDependenciesAtTheSameTime(@TempDir Path tmp) {
        Session s = new Session(tmp);
        Path ext = tmp.resolve("git/me/fakegame");
        Path running = tmp.resolve("running");
        providesGames(ext, running, "1.0.0");
        git(ext, "init", "-q", "-b", "main");
        git(ext, "add", "-A");
        git(ext, "commit", "-qm", "1.0.0");
        git(ext, "tag", "1.0.0");
        s.env("JPM_GIT_BASE_GITHUB", tmp.resolve("git").toUri().toString());
        Fs.write(
                s.project.resolve("project.jsonc"),
                "{ \"name\": \"ws\", \"version\": \"1.0.0\", \"java\": \"21\", \"workspace\": [\"a\", \"b\"] }"
        );
        for (String m : List.of("a", "b")) {
            Fs.write(
                    s.project.resolve(m + "/project.jsonc"),
                    "{ \"name\": \"" + m + "\", \"dev\": { \"ext:fakegame/" + m + "\": \"latest\" } }"
            );
            Fs.write(s.project.resolve(m + "/src/" + m + "/M.java"), "package " + m + "; public class M {}");
        }
        String missing = s.jpm("install");
        assertTrue(missing.contains("which is not installed") && missing.contains("`jpm add <"), missing);
        Fs.write(
                s.project.resolve("project.jsonc"),
                "{ \"name\": \"ws\", \"version\": \"1.0.0\", \"java\": \"21\", \"workspace\": [\"a\", \"b\"],"
                        + " \"extensions\": { \"github:me/fakegame\": \"1.0.0\" } }"
        );
        s.jpm("install");
        Path lockFile = s.project.resolve("project.lock");
        String lock = Fs.read(lockFile);
        assertTrue(lock.contains("\"ext:fakegame/a\": { \"version\": \"1.0.0\""), lock);
        assertTrue(lock.contains("\"ext:fakegame/b\": { \"version\": \"1.0.0\""), lock);

        providesGames(ext, running, "2.0.0");
        git(ext, "commit", "-qam", "2.0.0");
        git(ext, "tag", "2.0.0");
        Fs.deleteTree(s.home);
        Fs.deleteTree(s.project.resolve(".cache"));
        Fs.deleteTree(running);
        s.jpm("add", "-g", "github:me/fakegame");
        String build = s.jpm("build", "--frozen");
        assertTrue(build.contains("fakegame 1.0.0 makes a 1.0.0"), build);
        assertFalse(build.contains("fakegame 2.0.0"), build);
        assertEquals(lock, Fs.read(lockFile));

        Fs.deleteTree(running);
        s.jpm("update", "--latest");
        String updated = Fs.read(lockFile);
        assertTrue(updated.contains("\"ext:fakegame/a\": { \"version\": \"2.0.0\""), updated);
    }

    private static void providesGames(Path ext, Path running, String version) {
        Fs.write(
                ext.resolve("src/fake/Resolve.java"),
                """
                        package fake;
                        import java.nio.file.*;
                        public class Resolve {
                            public static void main(String[] a) throws Exception {
                                Path running = Files.createDirectories(Path.of("%s"));
                                Files.writeString(running.resolve(a[0]), "");
                                Path other = running.resolve(a[0].equals("a") ? "b" : "a");
                                for (int i = 0; !Files.exists(other); i++) {
                                    if (i == 600) throw new IllegalStateException(other + " is not made at the same time");
                                    Thread.sleep(50);
                                }
                                System.err.println("fakegame %s makes " + a[0] + " " + a[1]);
                                Path jar = Path.of(System.getenv("JPM_EXTENSION_CACHE"), a[0] + ".jar");
                                Files.createDirectories(jar.getParent());
                                try (var out = new java.util.jar.JarOutputStream(Files.newOutputStream(jar))) {
                                    var entry = new java.util.jar.JarEntry(a[0] + ".txt");
                                    entry.setTime(0);
                                    out.putNextEntry(entry);
                                }
                                String v = a[1].equals("latest") ? "%s" : a[1];
                                System.out.println("{\\"version\\": \\"" + v + "\\", \\"jars\\": [\\""
                                        + jar.toString().replace("\\\\", "/") + "\\"]}");
                            }
                        }
                        """.formatted(
                        running.toString().replace('\\', '/'),
                        version,
                        version
                )
        );
        Fs.write(
                ext.resolve("project.jsonc"),
                """
                        { "name": "fakegame", "version": "%s", "extension": { "id": "me/fakegame",
                          "resolve": ["java:fake.Resolve"] } }
                        """.formatted(
                        version
                )
        );
    }

    @Test
    void addsAnExtensionInAWorkspaceRoot(@TempDir Path tmp) {
        Session s = new Session(tmp);
        money(s.repo);
        Path ext = tmp.resolve("git/me/jpm-hello");
        Fs.write(
                ext.resolve("src/hello/Main.java"),
                "package hello; public class Main { public static void main(String[] a) {} }"
        );
        Fs.write(
                ext.resolve("project.jsonc"),
                "{ \"name\": \"jpm-hello\", \"version\": \"1.0.0\", \"extension\": { \"id\": \"me/hello\", "
                        + "\"commands\": { \"hello\": { \"run\": [\"java:hello.Main\"], \"arguments\": [{ \"name\": "
                        + "\"words\", \"repeatable\": true }] } } } }"
        );
        git(ext, "init", "-q", "-b", "main");
        git(ext, "add", "-A");
        git(ext, "commit", "-qm", "1.0.0");
        git(ext, "tag", "1.0.0");
        s.env("JPM_GIT_BASE_GITHUB", tmp.resolve("git").toUri().toString());
        Fs.write(
                s.project.resolve("project.jsonc"),
                "{\n  \"name\": \"ws\",\n  \"version\": \"1.0.0\",\n  \"workspace\": [\"a\", \"b\"]\n}\n"
        );
        Fs.write(s.project.resolve("a/project.jsonc"), "{ \"name\": \"a\" }\n");
        Fs.write(s.project.resolve("b/project.jsonc"), "{ \"name\": \"b\" }\n");
        s.jpm("add", "github:me/jpm-hello");
        s.show("project.jsonc");
        s.jpm("add", "org.example:money");
        s.verify("add-extension-in-workspace");
    }

    @Test
    void audit(@TempDir Path tmp) throws Exception {
        Session s = new Session(tmp);
        money(s.repo);
        s.repo.artifact("org.example:shop:1.0.0").dependsOn("org.example:money:1.0.0").publish();
        HttpServer osv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        osv.createContext("/v1/querybatch", ex -> {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            StringBuilder out = new StringBuilder("{\"results\": [");
            Matcher m =
                    Pattern.compile("\"name\":\\s*\"([^\"]+)\"\\s*\\},\\s*\"version\":\\s*\"([^\"]+)\"").matcher(body);
            boolean first = true;
            while (m.find()) {
                out.append(first ? "" : ", ").append(
                        m.group(1).equals("org.example:money") && m.group(2).equals("1.0.0")
                                ? "{\"vulns\": [{\"id\": \"GHSA-0000-1111-2222\"}, {\"id\": \"GHSA-3333-4444-5555\"}]}"
                                : "{}"
                );
                first = false;
            }
            byte[] b = out.append("]}").toString().getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        osv.createContext("/v1/vulns/", ex -> {
            String id = ex.getRequestURI().getPath().substring("/v1/vulns/".length());
            String body = id.equals("GHSA-0000-1111-2222")
                    ? "{\"id\": \"GHSA-0000-1111-2222\", \"aliases\": [\"CVE-2026-0001\"], \"summary\": \"Rounding "
                            + "leaks cents\","
                            + " \"database_specific\": {\"severity\": \"HIGH\"}, \"affected\": [{\"package\": "
                            + "{\"ecosystem\": \"Maven\","
                            + " \"name\": \"org.example:money\"}, \"ranges\": [{\"type\": \"ECOSYSTEM\", \"events\": "
                            + "[{\"introduced\": \"0\"},"
                            + " {\"fixed\": \"0.9.0\"}, {\"introduced\": \"1.0.0\"}, {\"fixed\": \"1.2.0\"}]}]}]}"
                    : "{\"id\": \"GHSA-3333-4444-5555\", \"aliases\": [], \"summary\": \"Money is not a number\", "
                            + "\"affected\": []}";
            byte[] b = body.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        osv.start();
        try {
            s.env("JPM_OSV_URL", "http://127.0.0.1:" + osv.getAddress().getPort()).env("COLUMNS", "80");
            Fs.write(
                    s.project.resolve("project.jsonc"),
                    "{ \"name\": \"app\", \"version\": \"1.0.0\", \"runtime\": { \"org.example:shop\": \"1.0.0\" } }"
            );
            s.jpm("audit");
            s.jpm("audit", "--ignore", "CVE-2026-0001", "--ignore", "GHSA-3333-4444-5555");
            s.jpm("audit", "--json", "--ignore", "GHSA-3333-4444-5555");
            Fs.write(
                    s.project.resolve("project.jsonc"),
                    "{ \"name\": \"app\", \"version\": \"1.0.0\", \"test\": { \"org.example:money\": \"1.0.0\" } }"
            );
            s.jpm("audit", "--ignore", "GHSA-3333-4444-5555");
            Fs.write(
                    s.project.resolve("project.jsonc"),
                    "{ \"name\": \"app\", \"version\": \"1.0.0\", \"runtime\": { \"org.example:money\": \"2.0.0\" } }"
            );
            s.jpm("audit");
        } finally {
            osv.stop(0);
        }
        s.verify("audit");
    }

    @Test
    void minimumReleaseAge(@TempDir Path tmp) throws Exception {
        Session s = new Session(tmp);
        money(s.repo);
        int[] days = {60, 20, 2};
        String[] versions = {"1.0.0", "1.2.0", "2.0.0"};
        for (int i = 0; i < versions.length; i++) {
            Files.setLastModifiedTime(
                    s.repo.root().resolve("org/example/money/" + versions[i] + "/money-" + versions[i] + ".pom"),
                    FileTime.from(Instant.now().minus(Duration.ofDays(days[i])))
            );
        }
        Fs.write(
                s.project.resolve("project.jsonc"),
                "{\n  \"name\": \"app\",\n  \"version\": \"1.0.0\",\n  \"minimumReleaseAge\": \"7 days\"\n}\n"
        );
        s.jpm("add", "org.example:money");
        s.show("project.jsonc");
        s.jpm("check", "release-age");
        Fs.write(
                s.project.resolve("project.jsonc"),
                Fs.read(s.project.resolve("project.jsonc")).replace("\"1.2.0\"", "\"2.0.0\"")
        );
        s.jpm("install");
        s.jpm("check", "release-age");
        Fs.write(
                s.project.resolve("project.jsonc"),
                Fs.read(s.project.resolve("project.jsonc")).replace(
                        "\"7 days\",",
                        "\"7 days\",\n  \"releaseAgeExceptions\": { \"org.example:money\": \"2.0.0\" },"
                )
        );
        s.jpm("check", "release-age");
        Fs.write(
                s.project.resolve("project.jsonc"),
                Fs.read(s.project.resolve("project.jsonc")).replace("\"2.0.0\" }", "\"1.0.0\" }")
        );
        s.jpm("check", "release-age");
        s.verify("minimum-release-age");
    }

    @Test
    void minimumReleaseAgeOfGitTags(@TempDir Path tmp) {
        Session s = new Session(tmp);
        Path lib = tmp.resolve("git/me/lib");
        Fs.mkdirs(lib);
        git(lib, "init", "-q", "-b", "main");
        for (String[] release : new String[][]{{"1.0.0", "30"}, {"1.1.0", "1"}}) {
            Fs.write(
                    lib.resolve("src/lib/Lib.java"),
                    "package lib; public class Lib { public static String v() { return \"" + release[0] + "\"; } }"
            );
            Fs.write(lib.resolve("project.jsonc"), "{ \"name\": \"lib\", \"version\": \"" + release[0] + "\" }");
            String date = Instant.now().minus(Duration.ofDays(Long.parseLong(release[1]))).getEpochSecond() + " +0000";
            Map<String, String> env = Map.of("GIT_COMMITTER_DATE", date, "GIT_AUTHOR_DATE", date);
            List<String> git = List.of(
                    "git",
                    "-c",
                    "user.name=e2e",
                    "-c",
                    "user.email=e2e@example.com",
                    "-c",
                    "commit.gpgsign=false"
            );
            Exec.capture(lib, Stream.concat(git.stream(), Stream.of("add", "-A")).toList(), env);
            Exec.capture(lib, Stream.concat(git.stream(), Stream.of("commit", "-qm", release[0])).toList(), env);
            Exec.capture(lib, Stream.concat(git.stream(), Stream.of("tag", release[0])).toList(), env);
        }
        s.env("JPM_GIT_BASE_GITHUB", tmp.resolve("git").toUri().toString());
        Fs.write(
                s.project.resolve("project.jsonc"),
                "{\n  \"name\": \"app\",\n  \"version\": \"1.0.0\",\n  \"minimumReleaseAge\": \"7 days\",\n"
                        + "  \"runtime\": { \"github:me/lib\": \"^1.0.0\" }\n}\n"
        );
        s.jpm("install");
        s.jpm("check", "release-age");
        Fs.write(
                s.project.resolve("project.jsonc"),
                Fs.read(s.project.resolve("project.jsonc")).replace("^1.0.0", "1.1.0")
        );
        s.jpm("install");
        s.jpm("check", "release-age");
        s.verify("minimum-release-age-git");
    }

    @Test
    void lockfileMergeConflicts(@TempDir Path tmp) {
        Session s = new Session(tmp);
        money(s.repo);
        s.repo.artifact("org.example:tax:1.0.0").publish();
        s.repo.artifact("org.example:tax:1.1.0").publish();
        Fs.write(
                s.project.resolve("project.jsonc"),
                "{ \"name\": \"app\", \"version\": \"1.0.0\","
                        + " \"runtime\": { \"org.example:money\": \"^1.0.0\", \"org.example:tax\": \"^1.0.0\" } }"
        );
        Fs.write(
                s.project.resolve("project.lock"),
                "{ \"lockfileVersion\": 1, \"inputs\": \"\", \"packages\": {"
                        + " \"org.example:money\": { \"version\": \"1.0.0\" }, \"org.example:tax\": { \"version\": "
                        + "\"1.0.0\" } } }"
        );
        s.jpmUnrecorded("install");
        String base = Fs.read(s.project.resolve("project.lock"));
        s.jpmUnrecorded("update");
        String updated = Fs.read(s.project.resolve("project.lock"));
        String money = line(base, "org.example:money"), tax = line(base, "org.example:tax");
        String theirsMoney = line(updated, "org.example:money");
        Fs.write(
                s.project.resolve("project.lock"),
                base.replace(
                        money + ",\n" + tax,
                        "<<<<<<< HEAD\n" + money + ",\n" + line(updated, "org.example:tax")
                                + "\n=======\n" + theirsMoney + "\n>>>>>>> feature"
                )
        );
        s.show("project.lock");
        s.jpm("install", "--frozen");
        s.jpm("install");
        s.show("project.lock");
        s.jpm("install", "--frozen");
        s.verify("lockfile-conflicts");
    }

    @Test
    void privateRepositories(@TempDir Path tmp) throws Exception {
        Session s = new Session(tmp);
        TestRepo secret = new TestRepo(tmp.resolve("private"));
        secret.artifact("com.acme:internal:1.0.0").publish();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        List<String> cdnAuth = new ArrayList<>();
        server.createContext("/releases/", ex -> {
            String auth = ex.getRequestHeaders().getFirst("Authorization");
            if (!("Basic " + Base64.getEncoder().encodeToString("me:secret".getBytes(StandardCharsets.UTF_8)))
                    .equals(auth)) {
                ex.sendResponseHeaders(401, -1);
                ex.close();
                return;
            }
            ex.getResponseHeaders().add(
                    "Location",
                    "http://localhost:" + server.getAddress().getPort()
                            + "/cdn/" + ex.getRequestURI().getPath().substring("/releases/".length())
            );
            ex.sendResponseHeaders(302, -1);
            ex.close();
        });
        server.createContext("/cdn/", ex -> {
            String auth = ex.getRequestHeaders().getFirst("Authorization");
            if (auth != null) cdnAuth.add(auth);
            Path f = secret.root().resolve(ex.getRequestURI().getPath().substring("/cdn/".length()));
            if (!Files.isRegularFile(f)) {
                ex.sendResponseHeaders(404, -1);
                ex.close();
                return;
            }
            byte[] b = Files.readAllBytes(f);
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/releases";
            Fs.write(
                    s.project.resolve("project.jsonc"),
                    "{ \"name\": \"app\", \"version\": \"1.0.0\", \"repositories\": [\"" + url
                            + "\"], \"runtime\": { \"com.acme:internal\": \"1.0.0\" } }"
            );
            String out = s.jpmUnrecorded("install");
            Assertions.assertTrue(out.contains("set JPM_REPO_127_0_0_1_USERNAME and JPM_REPO_127_0_0_1_PASSWORD"), out);
            s.env("JPM_REPO_127_0_0_1_USERNAME", "me").env("JPM_REPO_127_0_0_1_PASSWORD", "secret");
            s.jpm("install");
        } finally {
            server.stop(0);
        }
        assertEquals(List.of(), cdnAuth, "credentials do not follow a redirect to another host");
        s.verify("private-repositories");
    }

    @Test
    void cacheSizeAndClean(@TempDir Path tmp) {
        Session s = new Session(tmp);
        money(s.repo);
        Fs.write(
                s.project.resolve("project.jsonc"),
                "{ \"name\": \"app\", \"version\": \"1.0.0\", \"runtime\": { \"org.example:money\": \"1.0.0\" } }"
        );
        s.jpm("install");
        Fs.write(s.home.resolve("global").resolve("keep.txt"), "an installed extension");
        String size = s.jpmUnrecorded("cache", "size").replace("\r\n", "\n");
        Assertions.assertTrue(
                size.matches("(?s).*\\d+(\\.\\d)? (B|KB|MB)  repository +Maven packages\n.*total.*"),
                size
        );
        String clean = s.jpmUnrecorded("cache", "clean", "repository");
        Assertions.assertTrue(clean.contains("Cleaned repository: "), clean);
        Assertions.assertTrue(Files.notExists(s.home.resolve("repository")));
        s.jpm("cache", "clean", "nothing");
        s.jpm("cache", "frobnicate");
        s.jpm("install", "--frozen");
        s.jpmUnrecorded("cache", "clean");
        Assertions.assertTrue(Files.exists(s.home.resolve("global").resolve("keep.txt")));
        s.verify("cache");
    }

    @Test
    void workspaceFilters(@TempDir Path tmp) {
        Session s = new Session(tmp).fixture("workspace-demo");
        money(s.repo);
        Fs.write(
                s.project.resolve("core/project.jsonc"),
                "{ \"name\": \"core\", \"runtime\": { \"org.example:money\": \"^1.0.0\" }, \"test\": { "
                        + "\"org.junit.jupiter:junit-jupiter\": \"*\" },"
                        + " \"scripts\": { \"where\": \"echo core in $PWD\", \"fail\": \"exit 2\" } }"
        );
        Fs.write(
                s.project.resolve("app/project.jsonc"),
                "{ \"name\": \"app\", \"main\": \"shop.app.Main\", \"define\": { \"GREETING\": \"Welcome\" },"
                        + " \"defineClass\": \"shop.app.Config\", \"runtime\": { \"workspace:core\": \"*\" },"
                        + " \"scripts\": { \"where\": \"echo app in $PWD\", \"fail\": \"exit 3\" } }"
        );
        s.jpmUnrecorded("install");
        s.jpm("run", "-r", "where");
        s.jpm("run", "--filter", "app", "where");
        s.jpm("run", "--filter", "app...", "where");
        s.jpm("run", "--filter", "...core", "where");
        s.jpm("run", "-r", "--filter", "!core", "where");
        s.jpm("run", "--filter", "./a*", "where");
        s.jpm("run", "-r", "fail");
        s.jpm("run", "-r", "nothing");
        s.jpm("run", "--filter", "nope", "where");
        s.jpm("build", "--filter", "core");
        s.verify("workspace-filters");
    }

    @Test
    void testReports(@TempDir Path tmp) {
        Session s = new Session(tmp).fixture("workspace-demo");
        money(s.repo);
        s.jpmUnrecorded("test", "--reports", "reports");
        s.tree("reports");
        String xml = Fs.read(s.project.resolve("reports/core/TEST-junit-jupiter.xml"));
        Assertions.assertTrue(xml.contains("<testsuite") && xml.contains("CartTest"), xml);
        s.jpmUnrecorded("test", "--filter", "core", "--reports", "core-reports");
        s.tree("core-reports");
        s.verify("test-reports");
    }

    @Test
    void testWatch(@TempDir Path tmp) throws Exception {
        Session s = new Session(tmp).fixture("workspace-demo");
        money(s.repo);
        s.jpmUnrecorded("install");
        List<String> cmd = new ArrayList<>(Session.binary());
        cmd.addAll(List.of("test", "--watch"));
        ProcessBuilder pb =
                new ProcessBuilder(cmd).directory(s.project.resolve("core").toFile()).redirectErrorStream(true);
        pb.environment()
                .keySet()
                .removeIf(k -> k.startsWith("JPM_") || k.equals("NO_COLOR") || k.equals("FORCE_COLOR"));
        pb.environment().putAll(s.env());
        Process p = pb.start();
        StringBuffer out = new StringBuffer();
        Thread reader = new Thread(() -> {
            try (var in = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                for (String l; (l = in.readLine()) != null; ) out.append(l).append('\n');
            } catch (IOException ignored) {
            }
        });
        reader.start();
        try {
            waitFor(out, "tests passed; watching for changes", 1);
            Path test = s.project.resolve("core/test/shop/core/CartTest.java");
            Fs.write(test, cartTest("EUR 4.00"));
            waitFor(out, "tests failed; watching for changes", 1);
            Assertions.assertTrue(out.toString().contains("Rerunning files changed"), out.toString());
            Fs.write(test, cartTest("EUR 3.50"));
            waitFor(out, "tests passed; watching for changes", 2);
        } finally {
            Session.stop(p);
            reader.join(10_000);
        }
    }

    @Test
    void devReloadsCode(@TempDir Path tmp) throws Exception {
        Session s = new Session(tmp);
        Fs.write(
                s.project.resolve("project.jsonc"),
                "{ \"name\": \"hr\", \"version\": \"1.0.0\", \"main\": \"hr.App\" }"
        );
        Fs.write(
                s.project.resolve("src/hr/App.java"),
                "package hr;\n\npublic class App {\n    public static void main(String[] args) throws Exception {\n"
                        + "        Greeter g = new Greeter();\n        for (int i = 0; i < 2400; i++) {\n            "
                        + "System.out.println(\"tick \" + g.greet());\n"
                        + "            Thread.sleep(50);\n        }\n    }\n}\n"
        );
        Path greeter = s.project.resolve("src/hr/Greeter.java");
        Fs.write(greeter, greeter("v1", ""));
        List<String> cmd = new ArrayList<>(Session.binary());
        cmd.add("dev");
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(s.project.toFile()).redirectErrorStream(true);
        pb.environment()
                .keySet()
                .removeIf(k -> k.startsWith("JPM_") || k.equals("NO_COLOR") || k.equals("FORCE_COLOR"));
        pb.environment().putAll(s.env());
        Process p = pb.start();
        StringBuffer out = new StringBuffer();
        Thread reader = new Thread(() -> {
            try (var in = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                for (String l; (l = in.readLine()) != null; ) out.append(l).append('\n');
            } catch (IOException ignored) {
            }
        });
        reader.start();
        try {
            waitFor(out, "tick v1", 1);
            Fs.write(greeter, greeter("v2", ""));
            waitFor(out, "tick v2", 1);
            waitFor(out, "Reloaded 1 class", 1);
            Assertions.assertFalse(out.toString().contains("Restarting"), out.toString());
            Fs.write(greeter, greeter("v3", "    public int added() {\n        return 1;\n    }\n"));
            waitFor(out, "tick v3", 1);
            Assertions.assertTrue(out.toString().contains("Restarting the change cannot be reloaded"), out.toString());
        } finally {
            Session.stop(p);
            reader.join(10_000);
        }
    }

    private static String greeter(String text, String more) {
        return "package hr;\n\npublic class Greeter {\n    public String greet() {\n        return \"" + text
                + "\";\n    }\n" + more + "}\n";
    }

    private static String cartTest(String total) {
        return "package shop.core;\n\nimport org.junit.jupiter.api.Test;\n\nimport static org.junit.jupiter.api.Assertions.assertEquals;\n\n"
                + "class CartTest {\n    @Test\n    void addsPrices() {\n        assertEquals(\"" + total
                + "\", new Cart().add(150).add(200).total());\n    }\n}\n";
    }

    @SuppressWarnings("BusyWait")
    private static void waitFor(StringBuffer out, String text, int times) throws InterruptedException {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(120);
        while (System.nanoTime() < until) {
            String now = out.toString();
            int n = 0;
            for (int i = now.indexOf(text); i >= 0; i = now.indexOf(text, i + 1)) n++;
            if (n >= times) return;
            Thread.sleep(100);
        }
        throw new AssertionError("no \"" + text + "\" (x" + times + ") in:\n" + out);
    }

    @Test
    @DisabledOnOs(value = OS.WINDOWS, disabledReason = "jvm setup changes no shell startup files on Windows")
    void shellCompletions(@TempDir Path tmp) {
        Session s = new Session(tmp);
        Path user = tmp.resolve("user");
        Path launcher = tmp.resolve("bin/jpm");
        StringBuilder exec = new StringBuilder("#!/bin/sh\nexec");
        for (String a : Session.binary()) exec.append(" '").append(a.replace("'", "'\\''")).append('\'');
        Fs.write(launcher, exec.append(" \"$@\"\n").toString());
        Assertions.assertTrue(launcher.toFile().setExecutable(true));
        Fs.write(launcher.resolveSibling("jvm"), Fs.read(launcher));
        Assertions.assertTrue(launcher.resolveSibling("jvm").toFile().setExecutable(true));
        s.unsetEnv("JPM_NO_MODIFY_PATH")
                .env("HOME", user.toString())
                .env("ZDOTDIR", user.toString())
                .env("SHELL", "/bin/zsh")
                .env(
                        "PATH",
                        launcher.getParent() + File.pathSeparator + s.home.resolve("bin") + File.pathSeparator
                                + "/usr/bin" + File.pathSeparator + "/bin"
                );
        s.jpm("jvm", "setup", "--no-shims");
        s.show("../user/.zshrc").tree("../home/completions");
        Fs.write(s.project.resolve("project.jsonc"), """
                {
                  "name": "app",
                  "version": "1.0.0",
                  "runtime": { "org.example:money": "1.0.0" },
                  "scripts": { "format": "scripts/format.sh", "deploy": "scripts/deploy.sh" }
                }
                """);
        String bash = ". \"$JPM_HOME/completions/jpm.bash\"; COMP_WORDS=(%s); COMP_CWORD=%d; _jpm; printf '%%s\\n' "
                + "\"${COMPREPLY[@]}\"";
        s.exec("bash", "-c", bash.formatted("jpm bu", 1));
        s.exec("bash", "-c", bash.formatted("jpm add --d", 2));
        s.exec("bash", "-c", bash.formatted("jpm run ''", 2));
        s.exec("bash", "-c", bash.formatted("jpm remove org", 2));
        s.exec("bash", "-c", bash.formatted("jvm ins", 1));
        s.jpm("jvm", "setup", "--no-shims");
        s.env("JPM_NO_COMPLETIONS", "1").jpm("jvm", "setup", "--no-shims");
        s.tree("../home/completions");
        s.verify("shell-completions");
    }

    @Test
    void doctor(@TempDir Path tmp) {
        Session s = new Session(tmp);
        String healthy = s.jpmUnrecorded("doctor");
        Assertions.assertTrue(
                healthy.contains("ok    " + s.repo.uri()) || healthy.contains("ok    " + s.repo.uri() + "/"),
                healthy
        );
        Assertions.assertFalse(healthy.contains("  error "), healthy);
        Fs.write(s.home.resolve("jdks/temurin-21-broken/release"), "not a JDK\n");
        Fs.write(s.home.resolve("repository/org/example/x/1.0/x-1.0.jar12345.part"), "half");
        Fs.write(s.home.resolve("default-java"), "zulu-11\n");
        String sick = s.jpmUnrecorded("doctor");
        Assertions.assertTrue(sick.contains("temurin-21-broken is not a working JDK"), sick);
        Assertions.assertTrue(sick.contains("1 unfinished downloads in"), sick);
        Assertions.assertTrue(
                sick.contains("the default java \"zulu-11\" (from `jpm jvm use`) is not installed"),
                sick
        );
        Assertions.assertTrue(sick.contains("fix: run `jpm cache clean repository`"), sick);
        Assertions.assertTrue(sick.contains("problems to fix"), sick);
        s.verify("doctor");
    }

    @Test
    void jdkDebugSymbols(@TempDir Path tmp) throws Exception {
        Session s = new Session(tmp);
        String javac = OS.WINDOWS.isCurrentOs() ? "bin/javac.exe" : "bin/javac";
        Map<String, byte[]> files = new HashMap<>();
        files.put(
                "/dl/OpenJDK21U-jdk_x64_linux_hotspot_21.0.99_1.zip",
                zip(Map.of(
                        "jdk-21.0.99+1/" + javac,
                        "",
                        "jdk-21.0.99+1/release",
                        "IMPLEMENTOR=\"Eclipse Adoptium\"\nJAVA_VERSION=\"21.0.99\"\n"
                ))
        );
        files.put(
                "/dl/OpenJDK21U-debugimage_x64_linux_hotspot_21.0.99_1.zip",
                zip(Map.of(
                        "jdk-21.0.99+1-debug-image/jdk-21.0.99+1/lib/server/libjvm.debuginfo",
                        "symbols",
                        "jdk-21.0.99+1-debug-image/jdk-21.0.99+1/bin/java.debuginfo",
                        "symbols"
                ))
        );
        files.put(
                "/dl/zulu21.99-ca-jdk21.0.99-linux_x64.zip",
                zip(Map.of(
                        "zulu21/" + javac,
                        "",
                        "zulu21/release",
                        "IMPLEMENTOR=\"Azul Systems, Inc.\"\nJAVA_VERSION=\"21.0.99\"\n"
                ))
        );
        for (String f : List.copyOf(files.keySet())) {
            files.put(
                    f + ".sha256.txt",
                    (HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(files.get(f)))
                            + "  " + f.substring(4) + "\n")
                            .getBytes(StandardCharsets.UTF_8)
            );
        }
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String base = "http://127.0.0.1:" + server.getAddress().getPort();
        server.createContext("/", ex -> {
            String path = ex.getRequestURI().getPath();
            String query = String.valueOf(ex.getRequestURI().getQuery());
            byte[] body = files.get(path);
            if (path.equals("/packages")) {
                String dist = query.contains("distribution=zulu") ? "zulu" : "temurin";
                String file = dist.equals("zulu")
                        ? "zulu21.99-ca-jdk21.0.99-linux_x64.zip"
                        : "OpenJDK21U-jdk_x64_linux_hotspot_21.0.99_1.zip";
                body =
                        ("{\"result\": [{\"id\": \"" + dist + "\", \"distribution\": \"" + dist
                                + "\", \"java_version\": \"21.0.99\","
                                + " \"jdk_version\": 21, \"filename\": \"" + file
                                + "\", \"archive_type\": \"zip\", \"lib_c_type\": \"glibc\","
                                + " \"links\": {\"pkg_info_uri\": \"" + base + "/ids/" + file + "\"}}]}")
                                .getBytes(StandardCharsets.UTF_8);
            } else if (path.startsWith("/ids/")) {
                String file = path.substring(5);
                body =
                        ("{\"result\": [{\"direct_download_uri\": \"" + base + "/dl/" + file + "\", \"checksum\": \"\","
                                + " \"checksum_type\": \"sha256\", \"checksum_uri\": \"" + base + "/dl/" + file
                                + ".sha256.txt\"}]}")
                                .getBytes(StandardCharsets.UTF_8);
            }
            boolean head = ex.getRequestMethod().equals("HEAD");
            ex.sendResponseHeaders(body == null ? 404 : 200, body == null || head ? -1 : body.length);
            if (body != null && !head) ex.getResponseBody().write(body);
            ex.close();
        });
        server.start();
        try {
            s.env("JPM_FOOJAY_URL", base);
            s.jpm("java", "install", "temurin-21.0.99");
            s.jpm("jvm", "install", "temurin-21.0.99", "--debug-symbols");
            s.jpm("jvm", "install", "--debug-symbols", "temurin-21.0.99");
            s.jpm("jvm", "install", "zulu-21.0.99", "--debug-symbols");
        } finally {
            server.stop(0);
        }
        s.tree("../home/jdks/temurin-21.0.99");
        s.verify("jdk-debug-symbols");
    }

    private static byte[] zip(Map<String, String> entries) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream z = new ZipOutputStream(out)) {
            for (Map.Entry<String, String> e : new TreeMap<>(entries).entrySet()) {
                z.putNextEntry(new ZipEntry(e.getKey()));
                z.write(e.getValue().getBytes(StandardCharsets.UTF_8));
                z.closeEntry();
            }
        }
        return out.toByteArray();
    }

    @Test
    void pomProfiles(@TempDir Path tmp) {
        Session s = new Session(tmp);
        money(s.repo);
        s.repo.artifact("org.example:compat:1.0.0").publish();
        s.repo.artifact("org.example:modern:1.0.0").publish();
        s.repo.artifact("org.example:lib:1.0.0")
                .pom("<profiles>"
                        + "<profile><id>old-jdk</id><activation><jdk>(,17)</jdk></activation><dependencies><dependency><groupId>org.example</groupId>"
                        + "<artifactId>compat</artifactId><version>1.0.0</version></dependency></dependencies></profile>"
                        + "<profile><id>new-jdk</id><activation><jdk>[17,)</jdk></activation><properties><money.version>1.2.0</money.version></properties>"
                        + "<dependencies><dependency><groupId>org.example</groupId><artifactId>modern</artifactId><version>1.0.0</version></dependency>"
                        + "<dependency><groupId>org.example</groupId><artifactId>money</artifactId><version>${money.version}</version></dependency>"
                        + "</dependencies></profile></profiles>")
                .publish();
        Fs.write(
                s.project.resolve("project.jsonc"),
                "{ \"name\": \"app\", \"version\": \"1.0.0\", \"java\": \"21\", \"runtime\": { \"org.example:lib\": "
                        + "\"1.0.0\" } }"
        );
        s.jpm("install");
        Fs.write(
                s.project.resolve("project.jsonc"),
                "{ \"name\": \"app\", \"version\": \"1.0.0\", \"java\": \"11\", \"runtime\": { \"org.example:lib\": "
                        + "\"1.0.0\" } }"
        );
        s.jpm("install");
        s.verify("pom-profiles");
    }

    @Test
    void codeGenerators(@TempDir Path tmp) {
        Session s = new Session(tmp);
        Fs.write(s.project.resolve("project.jsonc"), """
                { "name": "app", "version": "1.0.0", "main": "app.Main",
                  "scripts": {
                    "codename": { "run": "mkdir -p $JPM_GENERATED/app && printf 'package app; public class Codename { public static final String NAME = \\"%s\\"; }' \\"$(cat codename.txt)\\" > $JPM_GENERATED/app/Codename.java",
                                  "generates": "sources", "inputs": ["codename.txt"] },
                    "banner": { "run": "printf 'generated banner' > $JPM_GENERATED/banner.txt", "generates": "resources" }
                  } }
                """);
        Fs.write(s.project.resolve("codename.txt"), "falcon");
        Fs.write(
                s.project.resolve("src/app/Main.java"),
                "package app;\n\npublic class Main {\n    public static void main(String[] args) throws Exception {\n"
                        + "        System.out.println(Codename.NAME + \" / \" + new "
                        + "String(Main.class.getResourceAsStream(\"/banner.txt\").readAllBytes()));\n    }\n}\n"
        );
        s.jpm("start");
        s.jpm("start");
        Fs.write(s.project.resolve("codename.txt"), "osprey");
        s.jpm("start");
        s.verify("code-generators");
    }

    private static String line(String lock, String id) {
        return lock.lines()
                .filter(l -> l.contains("\"" + id + "\""))
                .findFirst()
                .orElseThrow()
                .replaceAll(",$", "");
    }

    @Test
    void sbom(@TempDir Path tmp) {
        Session s = new Session(tmp);
        s.repo.artifact("org.example:money:1.0.0")
                .javaClass("org.example.money.Money", MONEY_V1)
                .pom("<licenses><license><name>The Apache Software License, Version 2.0</name></license></licenses>")
                .publish();
        s.repo.artifact("org.example:shop:1.0.0")
                .dependsOn("org.example:money:1.0.0")
                .pom("<licenses><license><name>Shop Proprietary "
                        + "License</name><url>https://shop.example/license</url></license></licenses>")
                .publish();
        s.repo.artifact("org.example:checks:1.0.0").publish();
        Fs.write(
                s.project.resolve("project.jsonc"),
                "{ \"name\": \"app\", \"version\": \"1.0.0\", \"group\": \"org.example\","
                        + " \"license\": \"MIT\", \"main\": \"app.Main\", \"runtime\": { \"org.example:shop\": "
                        + "\"1.0.0\" },"
                        + " \"test\": { \"org.example:checks\": \"1.0.0\" } }"
        );
        s.jpm("sbom");
        s.jpm("sbom", "-o", "bom.json");
        String first = Fs.read(s.project.resolve("bom.json"));
        s.jpmUnrecorded("sbom", "-o", "bom.json");
        assertEquals(first, Fs.read(s.project.resolve("bom.json")), "the same lock gives the same SBOM");
        s.jpm("sbom", "extra");
        s.verify("sbom");
    }

    @Test
    void licenses(@TempDir Path tmp) {
        Session s = new Session(tmp);
        Path spdx = tmp.resolve("spdx");
        Fs.write(
                spdx.resolve("MIT.json"),
                "{ \"licenseId\": \"MIT\", \"licenseText\": \"MIT License\\n\\nCopyright (c) <copyright holders>\\n\\n"
                        + "Permission is hereby granted, free of charge, to any person obtaining a copy of this "
                        + "software.\\n\\n"
                        + "The above copyright notice and this permission notice shall be included in all copies.\\n\" "
                        + "}"
        );
        s.env("JPM_SPDX_BASE", spdx.toUri().toString());
        Fs.write(s.project.resolve("project.jsonc"), "{\n  \"name\": \"app\",\n  \"version\": \"1.0.0\"\n}\n");
        s.jpm("license");
        s.jpm("license", "Apach-2.0");
        s.jpm("license", "MIT", "--author", "Ann Smith");
        s.show("project.jsonc").show("LICENSE");
        s.jpm("license", "MIT", "--author", "Ann Smith");
        s.jpm("license");
        s.jpm("check", "--no-test", "license");
        Fs.write(
                s.project.resolve("project.jsonc"),
                "{\n  \"name\": \"app\",\n  \"version\": \"1.0.0\",\n  \"license\": \"Apache-2.0\"\n}\n"
        );
        s.jpm("check", "--no-test", "license");
        Fs.write(s.project.resolve("project.jsonc"), "{\n  \"name\": \"app\",\n  \"version\": \"1.0.0\"\n}\n");
        s.jpm("check", "--no-test", "license");
        Fs.deleteTree(s.project.resolve("LICENSE"));
        Fs.write(
                s.project.resolve("project.jsonc"),
                "{\n  \"name\": \"app\",\n  \"version\": \"1.0.0\",\n  \"license\": \"MIT\"\n}\n"
        );
        s.jpm("check", "--no-test", "license");
        Fs.write(s.project.resolve("new/.keep"), "");
        s.jpmIn("new", "init", "--license", "MIT", "--author", "Ann Smith");
        s.show("new/project.jsonc");
        Fs.write(s.project.resolve("lib/pom.xml"), """
                <project><modelVersion>4.0.0</modelVersion><groupId>org.example</groupId><artifactId>lib</artifactId><version>1.0.0</version>
                  <licenses><license><name>The Apache Software License, Version 2.0</name>
                    <url>https://www.apache.org/licenses/LICENSE-2.0.txt</url></license></licenses></project>
                """);
        s.jpmIn("lib", "import");
        s.show("lib/project.jsonc");
        s.verify("licenses");
    }

    @Test
    void placeholdersInLicenses(@TempDir Path tmp) {
        Session s = new Session(tmp);
        Path spdx = tmp.resolve("spdx");
        Fs.write(
                spdx.resolve("Hippocratic-2.1.json"),
                "{ \"licenseId\": \"Hippocratic-2.1\", \"licenseText\": \"[SOFTWARE NAME]\\n\\nCopyright <copyright "
                        + "holder>\\n\" }"
        );
        Fs.write(
                spdx.resolve("Apache-2.0.json"),
                "{ \"licenseId\": \"Apache-2.0\", \"licenseText\": \"Apache License\\nVersion 2.0, January 2004\\n\\n"
                        + "END OF TERMS AND CONDITIONS\\n\\nAPPENDIX: How to apply the Apache License to your "
                        + "work.\\n\\nLicensed by [name of project]\\n\" }"
        );
        s.env("JPM_SPDX_BASE", spdx.toUri().toString());
        Fs.write(s.project.resolve("project.jsonc"), "{\n  \"name\": \"app\",\n  \"version\": \"1.0.0\"\n}\n");
        s.jpm("license", "Hippocratic-2.1", "--author", "Ann Smith");
        s.jpm("check", "--no-test", "license");
        s.jpm("license", "Apache-2.0", "--author", "Ann Smith", "--force");
        s.jpm("check", "--no-test", "license");
        Fs.write(
                s.project.resolve("project.jsonc"),
                "{\n  \"name\": \"app\",\n  \"version\": \"1.0.0\",\n  \"license\": \"MIT\"\n}\n"
        );
        Fs.write(s.project.resolve("LICENSE"), "MIT License\n\nCopyright (c) <year> <copyright holders>\n");
        s.jpm("check", "--no-test", "license");
        s.verify("license-placeholders");
    }

    @Test
    void checkReportsEveryProblem(@TempDir Path tmp) {
        Session s = new Session(tmp);
        money(s.repo);
        s.repo.artifact("org.example:money-copy:1.0.0")
                .javaClass("org.example.money.Money", MONEY_V1)
                .publish();
        s.repo.artifact("org.example:unused:1.0.0")
                .javaClass("org.example.unused.Unused", "package org.example.unused; public class Unused {}")
                .publish();
        Path lint = tmp.resolve("git/me/jpm-lint");
        Fs.write(
                lint.resolve("src/lint/Main.java"),
                "package lint; public class Main { public static void main(String[] a) throws Exception {"
                        + " java.nio.file.Files.writeString(java.nio.file.Path.of(System.getenv(\"JPM_CHECK_PROBLEMS\")),"
                        + " \"[{\\\"severity\\\": \\\"warning\\\", \\\"message\\\": \\\"Main is too long\\\", "
                        + "\\\"file\\\": \\\"src/app/Main.java\\\", \\\"line\\\": 1}]\");"
                        + " System.out.println(\"jpm-lint ran with \" + String.join(\" \", a)); } }"
        );
        Fs.write(
                lint.resolve("project.jsonc"),
                "{ \"name\": \"jpm-lint\", \"version\": \"1.0.0\", \"extension\": { \"id\": \"me/lint\","
                        + " \"checks\": { \"style\": { \"description\": \"the code has style\", \"run\": "
                        + "[\"java:lint.Main\", \"--style\"] } } } }"
        );
        git(lint, "init", "-q", "-b", "main");
        git(lint, "add", "-A");
        git(lint, "commit", "-qm", "1.0.0");
        git(lint, "tag", "1.0.0");
        s.env("JPM_GIT_BASE_GITHUB", tmp.resolve("git").toUri().toString());
        Fs.write(s.project.resolve("project.jsonc"), """
                {
                  "name": "app",
                  "group": "org.example",
                  "version": "1.0.0",
                  "java": "21",
                  "main": "app.Main",
                  "sources": ["src", "generated"],
                  "filter": ["*.yml"],
                  "scripts": { "gen": "gen.java" },
                  "runtime": {
                    "org.example:money": "1.0.0",
                    "org.example:money-copy": "1.0.0",
                    "org.example:unused": "1.0.0"
                  },
                  "test": { "org.junit.jupiter:junit-jupiter": "*" },
                  "extensions": { "github:me/jpm-lint": "1.0.0" }
                }
                """);
        Fs.write(
                s.project.resolve("src/app/Main.java"),
                "package app; public class Main { public static void main(String[] a) {"
                        + " System.out.println(org.example.money.Money.format(1234)); } }"
        );
        Fs.write(s.project.resolve("test/app/MainTest.java"), """
                package app;

                import org.junit.jupiter.api.Test;
                import static org.junit.jupiter.api.Assertions.assertEquals;

                class MainTest {
                    @Test
                    void adds() {
                        assertEquals(3, 1 + 1);
                    }
                }
                """);
        s.jpm("check", "--sarif", "check.sarif", "--junit", "check.xml");
        s.show("check.xml");
        s.jpm("check", "--no-test", "paths", "license");
        s.jpm("check", "--no-test", "pahts");
        Fs.write(
                s.project.resolve("project.jsonc"),
                Fs.read(s.project.resolve("project.jsonc"))
                        .replace("\"sources\": [\"src\", \"generated\"],", "")
                        .replace("\"scripts\": { \"gen\": \"gen.java\" },", "\"license\": \"MIT\",")
        );
        Fs.write(
                s.project.resolve("test/app/MainTest.java"),
                "package app; class MainTest { @org.junit.jupiter.api.Test void adds() {"
                        + " org.junit.jupiter.api.Assertions.assertEquals(2, 1 + 1); } }"
        );
        s.jpm("check", "--fail-on-warning", "--no-test");
        s.jpm("check", "--no-test");
        s.verify("check");
        String sarif = Fs.read(s.project.resolve("check.sarif"));
        if (!sarif.contains("\"ruleId\": \"paths\"")
                || !sarif.contains("\"uri\": \"src/app/Main.java\"")
                || !sarif.contains("\"startLine\": 9")) {
            throw new AssertionError("the SARIF report misses results:\n" + sarif);
        }
    }

    @Test
    void modulesRequireWhatTheyUse(@TempDir Path tmp) {
        Session s = new Session(tmp);
        money(s.repo);
        s.repo.artifact("org.example:text-marks:1.0.0")
                .javaClass("org.example.marks.Mark", "package org.example.marks; public @interface Mark {}")
                .publish();
        Fs.write(s.project.resolve("project.jsonc"), """
                {
                  "name": "app",
                  "version": "1.0.0",
                  "java": "21",
                  "main": "app.Main",
                  "runtime": { "org.example:money": "1.0.0" },
                  "dev": { "org.example:text-marks": "1.0.0" }
                }
                """);
        Fs.write(s.project.resolve("src/module-info.java"), "module app {\n}\n");
        Fs.write(
                s.project.resolve("src/app/Main.java"),
                "package app; @org.example.marks.Mark public class Main { public static void main(String[] a) {"
                        + " System.out.println(org.example.money.Money.format(1234)); } }"
        );
        s.jpm("check", "--no-test", "compile", "module-requires");
        Fs.write(
                s.project.resolve("src/module-info.java"),
                "module app {\n    requires money;\n    requires static text.marks;\n}\n"
        );
        s.jpm("check", "--no-test", "compile", "module-requires");
        s.jpm("start");
        s.verify("module-requires");
    }

    @Test
    void patchADependency(@TempDir Path tmp) {
        Session s = new Session(tmp);
        s.repo.artifact("org.example:money:1.0.0")
                .javaClass("org.example.money.Money", MONEY_V1)
                .source("org/example/money/Money.java", MONEY_V1)
                .publish();
        Fs.write(
                s.project.resolve("project.jsonc"),
                "{ \"name\": \"app\", \"version\": \"1.0.0\", \"java\": \"21\","
                        + " \"main\": \"app.Main\", \"runtime\": { \"org.example:money\": \"1.0.0\" } }"
        );
        Fs.write(
                s.project.resolve("src/app/Main.java"),
                "package app; public class Main { public static void main(String[] a) {"
                        + " System.out.println(org.example.money.Money.format(1234)); } }"
        );
        s.jpm("start");
        s.jpm("patch", "org.example:money");
        Path source;
        try (var files = Files.walk(s.project.resolve(".cache"))) {
            source = files.filter(f -> f.endsWith("org/example/money/Money.java"))
                    .findFirst()
                    .orElseThrow();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        try {
            Fs.write(source, Files.readString(source).replace("EUR", "USD"));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        s.jpm("patch", "--commit", "org.example:money");
        s.tree("patches").show("project.jsonc");
        s.jpm("start");
        s.verify("patch");
    }

    @Test
    void outputOptions(@TempDir Path tmp) {
        Session s = new Session(tmp).fixture("workspace-demo");
        money(s.repo);
        s.jpm("--quiet", "install");
        s.jpm("build", "--quiet");
        s.jpm("-q", "why", "org.example:money");
        s.jpm("--color=sometimes", "build");
        s.jpm("--color", "never", "update", "--check");
        s.jpm("install", "-v");
        Fs.write(s.project.resolve("project.jsonc"), "{ \"name\": \"shop\", \"versoin\": \"1.0.0\" }");
        s.jpm("build");
        s.verify("output");
    }

    /**
     * Git repositories on other hosts than GitHub, by shorthand, by address and on a server of one's own, with tags of four
     * numbers.
     */
    @Test
    void gitDependenciesOnOtherHosts(@TempDir Path tmp) {
        Session s = new Session(tmp);
        for (String host : List.of("gitlab", "own")) {
            Path lib = tmp.resolve(host + "/me/" + host + "lib");
            Fs.write(lib.resolve("src/" + host + "/Lib.java"), "package " + host + "; public class Lib {}");
            git(tmp.resolve(host), "init", "-q", "-b", "main", "me/" + host + "lib");
            for (String version : List.of("0.103.3", "0.103.3.1", "0.103.3.2", "0.104.0")) {
                Fs.write(
                        lib.resolve("project.jsonc"),
                        "{ \"name\": \"" + host + "lib\", \"version\": \"" + version + "\" }"
                );
                git(lib, "add", "-A");
                git(lib, "commit", "-qm", version);
                git(lib, "tag", "v" + version);
            }
        }
        Fs.write(s.project.resolve("project.jsonc"), "{ \"name\": \"app\", \"version\": \"1.0.0\", \"java\": \"21\" }");
        Fs.write(s.project.resolve("src/app/App.java"), "package app; public class App { gitlab.Lib a; own.Lib b; }");
        s.env("JPM_GIT_BASE_GITLAB", tmp.resolve("gitlab").toUri().toString());
        s.env("JPM_GIT_BASE_GIT_EXAMPLE_COM", tmp.resolve("own").toUri().toString());
        s.jpm("add", "https://gitlab.com/me/gitlablib.git@^0.103.3.1");
        s.jpm("add", "git:git.example.com/me/ownlib@0.103.3.1");
        s.show("project.jsonc");
        s.jpm("build");
        s.jpm("update", "--check");
        s.jpm("update", "--latest");
        s.jpm("update", "--check");
        Fs.write(
                s.project.resolve("project.jsonc"),
                Fs.read(s.project.resolve("project.jsonc"))
                        .replace("gitlab:me/gitlablib", "git:gitlab.com/me/gitlablib")
        );
        s.jpm("install");
        s.verify("git-hosts");
    }

    /**
     * An IDE that ends jpm must not leave the jpm behind it running that the project pins.
     */
    @Test
    @DisabledOnOs(value = OS.WINDOWS, disabledReason = "the pinned jpm of this test is a shell script")
    void thePinnedJpmEndsWithTheOneThatStartedIt(@TempDir Path tmp) throws Exception {
        Session s = new Session(tmp);
        Path pid = tmp.resolve("pid");
        executable(s.home.resolve("versions/9.9.9/jpm"), "#!/bin/sh\necho $$ > " + pid + "\nexec sleep 120\n");
        Fs.write(
                s.project.resolve("project.jsonc"),
                "{ \"name\": \"app\", \"version\": \"1.0.0\", \"jpm\": \"9.9.9\" }\n"
        );
        List<String> cmd = new ArrayList<>(Session.binary());
        cmd.add("api");
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(s.project.toFile()).redirectErrorStream(true);
        pb.environment().putAll(s.env());
        Process jpm = pb.start();
        try {
            for (int i = 0; i < 300 && (!Files.exists(pid) || Files.size(pid) == 0); i++) Thread.sleep(100);
            ProcessHandle pinned = ProcessHandle.of(Long.parseLong(Fs.read(pid).strip())).orElseThrow();
            jpm.destroy();
            pinned.onExit().get(10, TimeUnit.SECONDS);
            assertTrue(jpm.waitFor(10, TimeUnit.SECONDS));
        } finally {
            jpm.descendants().forEach(ProcessHandle::destroyForcibly);
            jpm.destroyForcibly();
        }
    }

    @Test
    void gitMirrorsFollowTheirUrl(@TempDir Path tmp) {
        Session s = new Session(tmp);
        for (String base : List.of("old", "new")) {
            Path lib = tmp.resolve(base + "/me/lib");
            Fs.write(lib.resolve("src/lib/Lib.java"), "package lib; public class Lib {}");
            Fs.write(lib.resolve("project.jsonc"), "{ \"name\": \"lib\", \"version\": \"1.0.0\" }");
            git(lib, "init", "-q", "-b", "main");
            git(lib, "add", "-A");
            git(lib, "commit", "-qm", "1.0.0");
            git(lib, "tag", "1.0.0");
        }
        Path moved = tmp.resolve("new/me/lib");
        Fs.write(moved.resolve("project.jsonc"), "{ \"name\": \"lib\", \"version\": \"1.1.0\" }");
        git(moved, "commit", "-qam", "1.1.0");
        git(moved, "tag", "1.1.0");
        Fs.write(
                s.project.resolve("project.jsonc"),
                "{ \"name\": \"app\", \"version\": \"1.0.0\", \"runtime\": { \"github:me/lib\": \"^1.0.0\" } }"
        );
        s.env("JPM_GIT_BASE_GITHUB", tmp.resolve("old").toUri().toString());
        s.jpm("install");
        s.env("JPM_GIT_BASE_GITHUB", tmp.resolve("new").toUri().toString());
        s.jpm("update");
        s.verify("git-mirror-moved");
    }

    @Test
    void whatABuildAndATestRunDid(@TempDir Path tmp) {
        Session s = new Session(tmp);
        Fs.write(s.project.resolve("project.jsonc"), "{ \"name\": \"ws\", \"workspace\": [\"a\", \"b\", \"c\"] }");
        for (String m : List.of("a", "b", "c")) {
            Fs.write(
                    s.project.resolve(m + "/project.jsonc"),
                    "{ \"name\": \"" + m + "\", \"version\": \"1.0.0\", \"java\": \"21\" }"
            );
            Fs.write(s.project.resolve(m + "/src/" + m + "/Lib.java"), "package " + m + "; public class Lib {}");
            Fs.write(
                    s.project.resolve(m + "/test/" + m + "/LibTest.java"),
                    "package " + m + "; import org.junit.jupiter.api.*;"
                            + " class LibTest { @Test void works() { Assertions.assertEquals(\"a\", \"" + m + "\"); } }"
            );
        }
        s.jpm("build");
        s.jpm("build");
        s.jpm("build", "a");
        s.jpm("test", "--filter", "a", "--filter", "b");
        s.jpm("test");
        s.verify("summaries");
    }

    @Test
    void aModulesSlowTestsRunInSeveralJvms(@TempDir Path tmp) {
        Session s = new Session(tmp);
        String manifest = "{\n  \"name\": \"app\",\n  \"testJobs\": 2%s\n}\n";
        Fs.write(s.project.resolve("project.jsonc"), manifest.formatted(""));
        for (String name : List.of("A", "B", "New"))
            Fs.write(
                    s.project.resolve("test/app/" + name + "Test.java"),
                    """
                            package app;
                            import java.nio.file.*;
                            import org.junit.jupiter.api.*;
                            class %sTest {
                                @Test void works() throws Exception {
                                    Files.writeString(Path.of("%s.pid"), "" + ProcessHandle.current().pid());
                                    Assertions.assertNotEquals("B", "%s");
                                }
                            }
                            """.formatted(
                            name,
                            name,
                            name
                    )
            );
        Path times = s.project.resolve(".cache/test-times/app.txt");
        Fs.write(times, "5000\tapp.ATest\n5000\tapp.BTest\n5000\tapp.GoneTest\n");
        String out = s.jpmUnrecorded("test", "--reports", "reports");
        Assertions.assertTrue(out.contains("Testing app (in 2 JVMs)"), out);
        Assertions.assertTrue(out.contains("[         3 tests found           ]"), out);
        Assertions.assertTrue(out.contains("[         1 tests failed          ]"), out);
        Assertions.assertEquals(2, out.split("Test run finished after", -1).length, out);
        String a = Fs.read(s.project.resolve("A.pid")), b = Fs.read(s.project.resolve("B.pid"));
        Assertions.assertNotEquals(a, b);
        Assertions.assertEquals(a, Fs.read(s.project.resolve("New.pid")));
        String report = Fs.read(s.project.resolve("reports/TEST-junit-jupiter.xml"));
        Assertions.assertTrue(report.contains("tests=\"3\"") && report.contains("failures=\"1\""), report);
        Assertions.assertEquals(4, report.split("<testcase ", -1).length, report);
        String learned = Fs.read(times);
        Assertions.assertTrue(learned.contains("app.NewTest") && !learned.contains("GoneTest"), learned);

        Fs.write(times, "5000\tapp.ATest\n5000\tapp.BTest\n");
        Fs.write(s.project.resolve("project.jsonc"), manifest.formatted(",\n  \"splitTests\": false"));
        s.jpmUnrecorded("test");
        Assertions.assertEquals(Fs.read(s.project.resolve("A.pid")), Fs.read(s.project.resolve("B.pid")));
    }

    @Test
    void errorsSayWhereAndWhatToDoNext(@TempDir Path tmp) {
        Session s = new Session(tmp);
        s.jpm("build");
        Fs.write(s.project.resolve("pom.xml"), "<project/>");
        s.jpm("build");
        s.jpm("install", "--frozn");
        s.jpm("clean", "--all");
        String app = "{\n  \"name\": \"app\",\n  \"version\": \"1.0.0\",\n  \"java\": \"21\"%s\n}\n";
        Path manifest = s.project.resolve("project.jsonc");
        Fs.write(s.project.resolve("src/app/Main.java"), "package app; public class Main {}");
        Fs.write(manifest, app.formatted(",\n  \"scripts\": { \"hello\": \"echo hello\" }"));
        s.jpm("start");
        s.jpm("-q", "start");
        s.jpm("run", "helo");
        Fs.write(manifest, app.formatted(",\n  \"main\": \"app.Main\""));
        s.jpm("start", "server");
        Fs.write(manifest, app.formatted(",\n  \"runtime\": {\n    \"org.example:money\": \"1.0[\"\n  }"));
        s.jpm("install");
        Fs.write(manifest, app.formatted(",\n  \"runtime\": {\n    \"org.example:money\": \"^1.0.0\"\n  }"));
        s.jpm("--offline", "install");
        money(s.repo);
        s.jpm("install");
        s.jpm("remove", "org.example:mony");
        Fs.write(s.project.resolve("project.lock"), "{\n  \"lockfileVersion\": 1,\n  \"packages\": {\n");
        s.jpm("install");
        Fs.write(s.project.resolve("project.lock"), "{ \"lockfileVersion\": 99 }");
        s.jpm("install");
        Fs.deleteTree(s.project.resolve("project.lock"));
        Fs.write(manifest, "{\n  \"name\": \"ws\",\n  \"workspace\": [\"a\", \"b\"]\n}\n");
        s.jpm("build");
        Fs.write(
                s.project.resolve("a/project.jsonc"),
                "{\n  \"name\": \"a\",\n  \"runtime\": { \"workspace:b\": \"*\" }\n}\n"
        );
        Fs.write(
                s.project.resolve("b/project.jsonc"),
                "{\n  \"name\": \"b\",\n  \"runtime\": { \"workspace:a\": \"*\" }\n}\n"
        );
        s.jpm("build");
        Fs.write(s.project.resolve("b/project.jsonc"), "{\n  \"name\": \"b\"\n}\n");
        s.jpm("test", "--module", "c");
        s.jpm("test", "x.ATest#a()", "x.*");
        s.verify("errors");
    }

    @Test
    void lockedGitDependenciesAreNotFetched(@TempDir Path tmp) {
        Session s = new Session(tmp);
        for (String name : List.of("tagged", "branch", "moving")) {
            Path lib = tmp.resolve("git/me/" + name);
            Fs.write(lib.resolve("project.jsonc"), "{ \"name\": \"" + name + "\", \"version\": \"1.0.0\" }");
            git(lib, "init", "-q", "-b", "main");
            git(lib, "add", "-A");
            git(lib, "commit", "-qm", "1.0.0");
            if (!name.equals("branch")) git(lib, "tag", "1.0.0");
        }
        s.env("JPM_GIT_BASE_GITHUB", tmp.resolve("git").toUri().toString());
        Fs.write(
                s.project.resolve("project.jsonc"),
                "{ \"name\": \"app\", \"version\": \"1.0.0\", \"java\": \"21\", \"runtime\": {"
                        + " \"github:me/tagged\": \"^1.0.0\", \"github:me/branch\": \"#main\","
                        + " \"github:me/moving\": \"^1.0.0\" } }"
        );
        s.jpm("install");
        for (String name : List.of("tagged", "moving")) {
            Path lib = tmp.resolve("git/me/" + name);
            Fs.write(lib.resolve("project.jsonc"), "{ \"name\": \"" + name + "\", \"version\": \"1.1.0\" }");
            git(lib, "commit", "-qam", "1.1.0");
            git(lib, "tag", "1.1.0");
        }
        money(s.repo);
        s.jpm("add", "org.example:money@1.2.0");
        s.jpm("update", "org.example:money");
        s.jpm("remove", "org.example:money");
        s.jpm("update", "github:me/moving");
        s.jpm("update");
        s.verify("git-locked-not-fetched");
    }

    @Test
    void anotherBranchOfALockedGitDependencyIsFollowed(@TempDir Path tmp) {
        Session s = new Session(tmp);
        Path lib = tmp.resolve("git/me/lib");
        Fs.write(lib.resolve("project.jsonc"), "{ \"name\": \"lib\", \"version\": \"1.0.0\" }");
        git(lib, "init", "-q", "-b", "main");
        git(lib, "add", "-A");
        git(lib, "commit", "-qm", "1.0.0");
        String first = Exec.capture(lib, List.of("git", "rev-parse", "HEAD")).out().strip();
        git(lib, "switch", "-q", "-c", "dev");
        Fs.write(lib.resolve("project.jsonc"), "{ \"name\": \"lib\", \"version\": \"2.0.0\" }");
        git(lib, "commit", "-qam", "2.0.0");
        s.env("JPM_GIT_BASE_GITHUB", tmp.resolve("git").toUri().toString());
        for (String spec : List.of("#main", "#dev", "main", first, "#dev")) {
            Fs.write(
                    s.project.resolve("project.jsonc"),
                    "{ \"name\": \"app\", \"version\": \"1.0.0\", \"java\": \"21\","
                            + " \"runtime\": { \"github:me/lib\": \"" + spec + "\" } }"
            );
            s.jpm("install");
        }
        Fs.write(lib.resolve("project.jsonc"), "{ \"name\": \"lib\", \"version\": \"2.1.0\" }");
        git(lib, "commit", "-qam", "2.1.0");
        money(s.repo);
        s.jpm("add", "org.example:money@1.2.0");
        s.jpm("update");
        s.verify("git-another-branch");
    }

    /**
     * What a Git dependency needs only to be built stays at the versions it was built with, although its open range
     * now allows a newer one, until a kept version is gone.
     */
    @Test
    void devDependenciesOfAGitDependencyAreKept(@TempDir Path tmp) {
        Session s = new Session(tmp);
        s.repo.artifact("org.example:marks:1.0.0")
                .javaClass("marks.Mark", "package marks; public @interface Mark { }")
                .publish();
        Path lib = tmp.resolve("git/me/lib");
        Fs.write(lib.resolve("src/lib/Lib.java"), "package lib; @marks.Mark public class Lib { }");
        Fs.write(
                lib.resolve("project.jsonc"),
                "{ \"name\": \"lib\", \"version\": \"1.0.0\", \"dev\": { \"org.example:marks\": \"[1.0,)\" } }"
        );
        git(lib, "init", "-q", "-b", "main");
        git(lib, "add", "-A");
        git(lib, "commit", "-qm", "1.0.0");
        git(lib, "tag", "1.0.0");
        s.env("JPM_GIT_BASE_GITHUB", tmp.resolve("git").toUri().toString());
        Fs.write(
                s.project.resolve("project.jsonc"),
                "{ \"name\": \"app\", \"version\": \"1.0.0\", \"java\": \"21\","
                        + " \"runtime\": { \"github:me/lib\": \"1.0.0\" } }"
        );
        Fs.write(s.project.resolve("src/app/App.java"), "package app; public class App { lib.Lib l; }");
        assertTrue(s.jpm("build").contains("Building github:me/lib"));

        s.repo.artifact("org.example:marks:1.1.0")
                .javaClass("marks.Mark", "package marks; public @interface Mark { }")
                .publish();
        for (Path listed : Fs.files(s.home.resolve("repository/org/example/marks"), ".xml")) Fs.deleteTree(listed);
        String again = s.jpm("-vv", "build");
        assertTrue(again.contains("Unchanged"), again);
        assertFalse(again.contains("maven-metadata.xml"), again);
        assertFalse(Files.exists(s.home.resolve("repository/org/example/marks/1.1.0")), again);

        Fs.deleteTree(s.home.resolve("repository/org/example/marks"));
        Fs.deleteTree(s.repo.root().resolve("org/example/marks/1.0.0"));
        Path lock = s.project.resolve("project.lock");
        String locked = Fs.read(lock);
        String gone = s.jpm("build");
        assertTrue(gone.contains("Could not find org.example:marks:1.0.0"), gone);
        assertEquals(locked, Fs.read(lock));

        s.jpm("update");
        assertTrue(Fs.read(lock).contains("\"org.example:marks\": { \"version\": \"1.1.0\""), Fs.read(lock));
        assertFalse(Fs.read(lock).contains("\"version\": \"1.0.0\", \"sha256\""), Fs.read(lock));
        String moved = s.jpm("build");
        assertFalse(moved.contains("error:"), moved);
    }

    /**
     * Several Git dependencies are cloned and get their dev dependencies at the same time, from an empty cache.
     */
    @Test
    void theFirstBuildOfSeveralGitDependencies(@TempDir Path tmp) {
        Session s = new Session(tmp);
        s.repo.artifact("org.example:marks:1.0.0")
                .javaClass("marks.Mark", "package marks; public @interface Mark { }")
                .publish();
        for (String name : List.of("one", "two")) {
            Path lib = tmp.resolve("git/me/" + name);
            Fs.write(
                    lib.resolve("src/" + name + "/Lib.java"),
                    "package " + name + "; @marks.Mark public class Lib { }"
            );
            Fs.write(
                    lib.resolve("project.jsonc"),
                    "{ \"name\": \"" + name + "\", \"version\": \"1.0.0\","
                            + " \"dev\": { \"org.example:marks\": \"1.0.0\" } }"
            );
            git(lib, "init", "-q", "-b", "main");
            git(lib, "add", "-A");
            git(lib, "commit", "-qm", "1.0.0");
            git(lib, "tag", "1.0.0");
        }
        s.env("JPM_GIT_BASE_GITHUB", tmp.resolve("git").toUri().toString());
        Fs.write(
                s.project.resolve("project.jsonc"),
                "{ \"name\": \"app\", \"version\": \"1.0.0\", \"java\": \"21\","
                        + " \"runtime\": { \"github:me/one\": \"1.0.0\", \"github:me/two\": \"1.0.0\" } }"
        );
        Fs.write(s.project.resolve("src/app/App.java"), "package app; public class App { one.Lib a; two.Lib b; }");
        s.jpm("install");
        for (String cached : List.of("git-commits", "git-src", "repository", "builds"))
            Fs.deleteTree(s.home.resolve(cached));
        String out = s.jpm("-vv", "build", "--frozen");
        for (String name : List.of("one", "two")) {
            assertTrue(out.contains("Building github:me/" + name), out);
            assertEquals(2, out.split("fetch --quiet --depth=1 [^\n]*/me/" + name + "\\b", -1).length, out);
        }
        assertFalse(Files.exists(s.home.resolve("git")), out);
        assertFalse(out.contains("ahead failed") || out.contains("error:"), out);
    }

    /**
     * What a Git dependency is built with is locked with the server it is on, install and build only read that, and a
     * version nothing uses any more leaves the lock.
     */
    @Test
    void buildToolsOfAGitDependencyAreLocked(@TempDir Path tmp) {
        Session s = new Session(tmp);
        Path other = tmp.resolve("other");
        for (String v : List.of("1.0.0", "2.0.0"))
            new TestRepo(other)
                    .artifact("org.example:marks:" + v)
                    .javaClass("marks.Mark", "package marks; public @interface Mark { }")
                    .publish();
        Path lib = tmp.resolve("git/me/lib");
        Fs.write(lib.resolve("src/lib/Lib.java"), "package lib; @marks.Mark public class Lib { }");
        git(tmp, "init", "-q", "-b", "main", lib.toString());
        for (String v : List.of("1.0.0", "2.0.0")) {
            Fs.write(
                    lib.resolve("project.jsonc"),
                    "{ \"name\": \"lib\", \"version\": \"" + v + "\", \"repositories\": [\"" + other.toUri() + "\"],"
                            + " \"dev\": { \"org.example:marks\": \"" + v + "\" } }"
            );
            git(lib, "add", "-A");
            git(lib, "commit", "-qm", v);
            git(lib, "tag", v);
        }
        s.env("JPM_GIT_BASE_GITHUB", tmp.resolve("git").toUri().toString());
        Fs.write(s.project.resolve("project.jsonc"), "{ \"name\": \"app\", \"version\": \"1.0.0\", \"java\": \"21\" }");
        Fs.write(s.project.resolve("src/app/App.java"), "package app; public class App { lib.Lib l; }");
        Path lock = s.project.resolve("project.lock");

        s.jpm("add", "github:me/lib@1.0.0");
        String first = Fs.read(lock);
        String marks = first.lines()
                .filter(l -> l.contains("\"org.example:marks\": { \"version\""))
                .findFirst()
                .orElse("");
        assertTrue(marks.contains("\"1.0.0\"") && marks.contains("\"repository\": \"" + other.toUri()), first);

        for (String cached : List.of("git-commits", "git-src", "repository", "builds"))
            Fs.deleteTree(s.home.resolve(cached));
        s.jpm("install");
        assertEquals(first, Fs.read(lock));
        String built = s.jpm("-vv", "build");
        assertFalse(built.contains("error:"), built);
        assertEquals(first, Fs.read(lock));

        s.jpm("add", "github:me/lib@2.0.0");
        String second = Fs.read(lock);
        assertTrue(second.contains("\"org.example:marks\": { \"version\": \"2.0.0\""), second);
        assertFalse(second.contains("1.0.0\", \"sha256"), second);

        s.jpm("remove", "github:me/lib");
        assertFalse(Fs.read(lock).contains("marks"), Fs.read(lock));
    }

    /**
     * The lock has everything a build needs or is not written.
     */
    @Test
    void addAndUpdateFailWhenBuildToolsCannotBeLocked(@TempDir Path tmp) {
        Session s = new Session(tmp);
        Path lib = tmp.resolve("git/me/lib");
        Fs.write(lib.resolve("src/lib/Lib.java"), "package lib; public class Lib { }");
        git(tmp, "init", "-q", "-b", "main", lib.toString());
        for (String v : List.of("1.0.0", "1.1.0")) {
            Fs.write(
                    lib.resolve("project.jsonc"),
                    "{ \"name\": \"lib\", \"version\": \"" + v
                            + "\"" + (v.equals("1.1.0") ? ", \"dev\": { \"org.example:nowhere\": \"1.0.0\" }" : "")
                            + " }"
            );
            git(lib, "add", "-A");
            git(lib, "commit", "-qm", v);
            if (v.equals("1.0.0")) git(lib, "tag", v);
        }
        s.env("JPM_GIT_BASE_GITHUB", tmp.resolve("git").toUri().toString());
        Path manifest = s.project.resolve("project.jsonc"), lock = s.project.resolve("project.lock");
        Fs.write(manifest, "{ \"name\": \"app\", \"version\": \"1.0.0\", \"java\": \"21\" }");
        s.jpm("add", "github:me/lib@^1.0.0");
        String locked = Fs.read(lock), before = Fs.read(manifest);

        git(lib, "tag", "1.1.0");
        String updated = s.jpm("update");
        assertTrue(updated.contains("Cannot lock what github:me/lib needs to be built"), updated);
        assertTrue(updated.contains("org.example:nowhere"), updated);
        assertEquals(locked, Fs.read(lock));

        String added = s.jpm("add", "github:me/lib@1.1.0");
        assertTrue(added.contains("Cannot lock what github:me/lib needs to be built"), added);
        assertEquals(locked, Fs.read(lock));
        assertEquals(before, Fs.read(manifest));
    }

    /**
     * Git dependencies are built at the same time, but those that need another wait for it, and what is said about them
     * comes in the order in which they are needed, up to the one that fails.
     */
    @Test
    void gitDependenciesThatNeedEachOther(@TempDir Path tmp) {
        Session s = new Session(tmp);
        Map<String, String> sources = Map.of(
                "base",
                "package base; public class Lib { public static String v() { return \"base\"; } }",
                "left",
                "package left; public class Lib { public static String v() { return base.Lib.v() + \"-left\"; } }",
                "right",
                "package right; public class Lib { public static String v() { return base.Lib.v() + \"-right\"; } }",
                "alone",
                "package alone; public class Lib { public static String v() { return \"alone\"; } }"
        );
        sources.forEach((name, source) -> {
            Path lib = tmp.resolve("git/me/" + name);
            Fs.write(lib.resolve("src/" + name + "/Lib.java"), source);
            boolean needs = name.equals("left") || name.equals("right");
            Fs.write(
                    lib.resolve("project.jsonc"),
                    "{ \"name\": \"" + name + "\", \"version\": \"1.0.0\""
                            + (needs ? ", \"runtime\": { \"github:me/base\": \"1.0.0\" }" : "") + " }"
            );
            git(lib, "init", "-q", "-b", "main");
            git(lib, "add", "-A");
            git(lib, "commit", "-qm", "1.0.0");
            git(lib, "tag", "1.0.0");
        });
        Path broken = tmp.resolve("git/me/alone");
        Fs.write(broken.resolve("src/alone/Lib.java"), "package alone; public class Lib { missing.Type t; }");
        Fs.write(broken.resolve("project.jsonc"), "{ \"name\": \"alone\", \"version\": \"1.1.0\" }");
        git(broken, "commit", "-qam", "1.1.0");
        git(broken, "tag", "1.1.0");
        s.env("JPM_GIT_BASE_GITHUB", tmp.resolve("git").toUri().toString());
        String manifest = "{ \"name\": \"app\", \"version\": \"1.0.0\", \"java\": \"21\", \"main\": \"app.Main\","
                + " \"runtime\": { \"github:me/left\": \"1.0.0\", \"github:me/right\": \"1.0.0\","
                + " \"github:me/alone\": \"%s\" } }";
        Fs.write(s.project.resolve("project.jsonc"), manifest.formatted("1.0.0"));
        Fs.write(
                s.project.resolve("src/app/Main.java"),
                "package app; public class Main { public static void main(String[] a) {"
                        + " System.out.println(left.Lib.v() + right.Lib.v() + alone.Lib.v()); } }"
        );
        s.jpm("install");
        s.jpm("build");
        s.jpm("start");
        s.jpm("build");
        Fs.write(s.project.resolve("project.jsonc"), manifest.formatted("1.1.0"));
        s.jpm("install");
        s.jpm("build");
        s.verify("git-several");
    }

    /**
     * A caller that runs an extension's command several times has what it requires run only once.
     */
    @Test
    void skipsWhatACommandRequires(@TempDir Path tmp) {
        Session s = new Session(tmp);
        extension(tmp, "shop", """
                { "id": "me/shop", "commands": { "shop": { "run": ["java:shop.Main"], "requires": ["build"], "aliases": ["publish"] } } }""");
        s.env("JPM_GIT_BASE_GITHUB", tmp.resolve("git").toUri().toString());
        Fs.write(
                s.project.resolve("project.jsonc"),
                "{ \"name\": \"app\", \"version\": \"1.0.0\", \"java\": \"21\","
                        + " \"extensions\": { \"github:me/shop\": \"1.0.0\" } }"
        );
        Fs.write(s.project.resolve("src/app/App.java"), "package app; public class App { }");
        s.jpm("install");
        s.env("JPM_SKIP_REQUIRES", "1");
        for (String command : List.of("shop", "publish")) {
            s.jpm(command);
            assertFalse(Files.exists(s.project.resolve("dist")), command);
        }
        s.unsetEnv("JPM_SKIP_REQUIRES");
        s.jpm("publish");
        assertTrue(Files.exists(s.project.resolve("dist/app-1.0.0.jar")));
    }

    @Test
    void gitDependencyWithItsOwnRepository(@TempDir Path tmp) {
        Session s = new Session(tmp);
        Path other = tmp.resolve("other-repo");
        money(new TestRepo(other));
        Path lib = tmp.resolve("git/me/shop");
        Fs.write(
                lib.resolve("src/shop/Price.java"),
                "package shop; public class Price { public static String of(long c) {"
                        + " return org.example.money.Money.format(c); } }"
        );
        Fs.write(
                lib.resolve("project.jsonc"),
                "{ \"name\": \"shop\", \"version\": \"1.0.0\", \"repositories\": [\"" + other.toUri()
                        + "\"], \"runtime\": { \"org.example:money\": \"1.2.0\" } }"
        );
        git(lib, "init", "-q", "-b", "main");
        git(lib, "add", "-A");
        git(lib, "commit", "-qm", "1.0.0");
        git(lib, "tag", "1.0.0");
        s.env("JPM_GIT_BASE_GITHUB", tmp.resolve("git").toUri().toString());
        Fs.write(
                s.project.resolve("project.jsonc"),
                "{ \"name\": \"app\", \"version\": \"1.0.0\", \"java\": \"21\","
                        + " \"main\": \"app.Main\", \"runtime\": { \"github:me/shop\": \"1.0.0\" } }"
        );
        Fs.write(
                s.project.resolve("src/app/Main.java"),
                "package app; public class Main { public static void main(String[] a) { "
                        + "System.out.println(shop.Price.of(1234)); } }"
        );
        s.jpm("install");
        Fs.deleteTree(s.home.resolve("repository"));
        s.jpm("install", "--frozen");
        s.jpm("start");
        s.verify("git-own-repository");
    }

    @Test
    void gitDependencyWithAMavenBuild(@TempDir Path tmp) {
        Session s = new Session(tmp);
        Path lib = tmp.resolve("git/me/maven-lib");
        Fs.write(lib.resolve("pom.xml"), """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>me</groupId>
                  <artifactId>maven-lib</artifactId>
                  <version>2.0.0</version>
                  <properties><maven.compiler.release>21</maven.compiler.release></properties>
                </project>
                """);
        Fs.write(
                lib.resolve("src/main/java/lib/Lib.java"),
                "package lib; public class Lib { public static String v() { return \"from maven\"; } }"
        );
        git(lib, "init", "-q", "-b", "main");
        git(lib, "add", "-A");
        git(lib, "commit", "-qm", "2.0.0");
        git(lib, "tag", "2.0.0");
        s.env("JPM_GIT_BASE_GITHUB", tmp.resolve("git").toUri().toString());
        Fs.write(
                s.project.resolve("src/app/Main.java"),
                "package app; public class Main { public static void main(String[] a) { "
                        + "System.out.println(lib.Lib.v()); } }"
        );
        Fs.write(
                s.project.resolve("project.jsonc"),
                "{ \"name\": \"app\", \"version\": \"1.0.0\", \"java\": \"21\","
                        + " \"main\": \"app.Main\", \"runtime\": { \"github:me/maven-lib\": \"2.0.0\" } }"
        );
        s.jpm("install");
        try (Stream<Path> files = Files.walk(s.home.resolve("imported"))) {
            assertTrue(
                    files.anyMatch(f -> f.endsWith("jpm-" + BuildConfig.VERSION + "/modules.txt")),
                    "an import made by an earlier jpm is not reused"
            );
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        s.jpm("start");
        s.verify("git-maven");
    }
}
