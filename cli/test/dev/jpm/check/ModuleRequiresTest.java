package dev.jpm.check;

import dev.jpm.build.Modules;
import dev.jpm.check.impl.ModuleRequires;
import dev.jpm.toolchain.JavaSpec;
import dev.jpm.toolchain.Jdk;
import dev.jpm.toolchain.Toolchain;
import dev.jpm.util.Fs;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.ToolProvider;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.Attributes;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ModuleRequiresTest {
    @TempDir
    Path dir;

    @Test
    void namesTheModuleOfAJarOnTheClassPath() throws Exception {
        Path money = jar(
                "money-lib-1.0",
                null,
                Map.of("money/Money.java", "package money; public class Money { public static int x() { return 1; } }")
        );
        Path unused = jar("unused-1.0", null, Map.of("unused/Unused.java", "package unused; public class Unused {}"));
        Path app = classes(
                "app",
                List.of(money),
                Map.of("app/App.java", "package app; class App { int x = money.Money.x(); }")
        );
        assertEquals(
                List.of(new ModuleRequires.Missing(money, "money.lib", "money.Money")),
                missing(Set.of(), app, money, unused)
        );
        assertEquals(List.of(), missing(Set.of("money.lib"), app, money, unused));
    }

    @Test
    void whatIsReadThroughAnotherModuleIsRequired() throws Exception {
        Path deep = jar(
                "deep-1.0",
                null,
                Map.of(
                        "module-info.java",
                        "module org.deep { exports deep; }",
                        "deep/Deep.java",
                        "package deep; public class Deep {}"
                )
        );
        Path wide = jar(
                "wide-1.0",
                null,
                Map.of(
                        "module-info.java",
                        "module org.wide { requires transitive org.deep; exports wide; }",
                        "wide/Wide.java",
                        "package wide; public class Wide {}"
                ),
                deep
        );
        Path closed = jar(
                "closed-1.0",
                null,
                Map.of(
                        "module-info.java",
                        "module org.closed { requires org.deep; exports closed; }",
                        "closed/Closed.java",
                        "package closed; public class Closed {}"
                ),
                deep
        );
        Path app = classes(
                "app",
                List.of(deep, wide, closed),
                Map.of("app/App.java", "package app; class App { deep.Deep d; wide.Wide w; closed.Closed c; }")
        );
        assertEquals(List.of(), missing(Set.of("org.wide", "org.closed"), app, deep, wide, closed));
        assertEquals(
                List.of("org.deep", "org.wide"),
                missing(Set.of("org.closed"), app, deep, wide, closed)
                        .stream()
                        .map(ModuleRequires.Missing::module)
                        .toList()
        );
    }

    @Test
    void anAutomaticModuleReadsTheOtherOnes() throws Exception {
        Path one = jar("one-1.0", "org.one", Map.of("one/One.java", "package one; public class One {}"));
        Path two = jar("two-1.0", "org.two", Map.of("two/Two.java", "package two; public class Two {}"));
        Path plain = jar("plain-1.0", null, Map.of("plain/Plain.java", "package plain; public class Plain {}"));
        Path app = classes(
                "app",
                List.of(one, two, plain),
                Map.of("app/App.java", "package app; class App { one.One o; two.Two t; plain.Plain p; }")
        );
        assertEquals(
                List.of("plain"),
                missing(Set.of("org.one"), app, one, two, plain)
                        .stream()
                        .map(ModuleRequires.Missing::module)
                        .toList()
        );
    }

    @Test
    void aTypeOnlyInTheSignatureOfACalledMethodIsNotUsed() throws Exception {
        Path result = jar("result-1.0", null, Map.of("result/Result.java", "package result; public class Result {}"));
        Path calls = jar(
                "calls-1.0",
                null,
                Map.of(
                        "calls/Calls.java",
                        "package calls; public class Calls { public static result.Result run() { return null; } }"
                ),
                result
        );
        Path ignores = classes(
                "ignores",
                List.of(calls, result),
                Map.of("app/App.java", "package app; class App { void a() { calls.Calls.run(); } }")
        );
        assertEquals(List.of(), missing(Set.of("calls"), ignores, calls, result));
        Path returns = classes(
                "returns",
                List.of(calls, result),
                Map.of("app/App.java", "package app; class App { result.Result a() { return calls.Calls.run(); } }")
        );
        assertEquals(
                List.of("result"),
                missing(Set.of("calls"), returns, calls, result)
                        .stream()
                        .map(ModuleRequires.Missing::module)
                        .toList()
        );
    }

    @Test
    void aJarThatCannotBeRequiredIsNotReported() throws Exception {
        Path xml = jar(
                "xml-apis-1.4",
                null,
                Map.of("other/Other.java", "package other; public class Other {}"),
                Map.of("org/w3c/dom/Node.class", "")
        );
        Path number = jar("scala_2.13-1.0", null, Map.of("scala/Scala.java", "package scala; public class Scala {}"));
        Path vault = jar("vault-1.0", "org.vault", Map.of("vault/Vault.java", "package vault; public class Vault {}"));
        Path fork = jar("fork-1.0", null, Map.of("vault/Fork.java", "package vault; public class Fork {}"));
        Path folder = classes("sibling", List.of(), Map.of("sib/Sib.java", "package sib; public class Sib {}"));
        List<Path> all = List.of(xml, number, vault, fork, folder);
        Path app = classes(
                "app",
                all,
                Map.of(
                        "app/App.java",
                        "package app; class App { org.w3c.dom.Node n; other.Other o; scala.Scala s; vault.Fork f; "
                                + "sib.Sib b; }"
                )
        );
        assertEquals(List.of(), missing(Set.of("org.vault"), app, all.toArray(Path[]::new)));
    }

    private static List<ModuleRequires.Missing> missing(Set<String> requires, Path classes, Path... classpath)
            throws IOException {
        Jdk jdk = Toolchain.require(JavaSpec.any());
        return ModuleRequires.missing(
                new Modules.Declaration("app", requires),
                classes,
                List.of(classpath),
                jdk,
                jdk.major()
        );
    }

    private Path classes(String name, List<Path> classpath, Map<String, String> sources) {
        Path src = dir.resolve(name + "-src"), out = dir.resolve(name);
        boolean module = sources.containsKey("module-info.java");
        List<String> args = new ArrayList<>(List.of(
                "-d",
                out.toString(),
                module ? "-p" : "-cp",
                String.join(File.pathSeparator, classpath.stream().map(Path::toString).toList())
        ));
        sources.forEach((path, text) -> {
            Fs.write(src.resolve(path), text);
            args.add(src.resolve(path).toString());
        });
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, args.toArray(String[]::new)));
        return out;
    }

    private Path jar(String name, String automaticName, Map<String, String> sources, Path... classpath)
            throws IOException {
        return jar(name, automaticName, sources, Map.of(), classpath);
    }

    private Path jar(
            String name,
            String automaticName,
            Map<String, String> sources,
            Map<String, String> entries,
            Path... classpath
    ) throws IOException {
        Path out = classes(name, List.of(classpath), sources), jar = dir.resolve(name + ".jar");
        entries.forEach((path, text) -> Fs.write(out.resolve(path), text));
        Manifest mf = new Manifest();
        mf.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        if (automaticName != null) mf.getMainAttributes().putValue("Automatic-Module-Name", automaticName);
        try (JarOutputStream jo = new JarOutputStream(Files.newOutputStream(jar), mf);
                Stream<Path> files = Files.walk(out)) {
            for (Path f : (Iterable<Path>) files.filter(Files::isRegularFile)::iterator) {
                jo.putNextEntry(new ZipEntry(out.relativize(f).toString().replace('\\', '/')));
                jo.write(Files.readAllBytes(f));
                jo.closeEntry();
            }
        }
        return jar;
    }
}
