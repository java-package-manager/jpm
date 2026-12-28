package dev.jpm.build;

import dev.jpm.testing.Logs;
import dev.jpm.toolchain.JavaSpec;
import dev.jpm.toolchain.Jdk;
import dev.jpm.toolchain.Toolchain;
import dev.jpm.util.Fs;
import dev.jpm.util.JpmException;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.ToolProvider;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What reaches javac from the manifest, what jpm refuses, and where files from annotation processors go. IncrementalTest
 * has what is compiled again.
 */
class CompilerTest {
    /**
     * "-J" entries in javacArgs reach the JVM that runs javac (ErrorProne needs --add-exports there); javac
     * refuses them inside an argfile. An annotation processor running inside javac checks the property.
     */
    @Test
    void jvmOptionsReachTheJavacProcess(@TempDir Path dir) throws Exception {
        Jdk jdk = Toolchain.require(JavaSpec.any());
        Path procSrc = dir.resolve("proc-src");
        Fs.write(procSrc.resolve("proc/Check.java"), """
                package proc;
                import java.util.Set;
                import javax.annotation.processing.*;
                import javax.lang.model.SourceVersion;
                import javax.lang.model.element.TypeElement;
                @SupportedAnnotationTypes("*")
                public class Check extends AbstractProcessor {
                    @Override public SourceVersion getSupportedSourceVersion() { return SourceVersion.latestSupported(); }
                    @Override public boolean process(Set<? extends TypeElement> a, RoundEnvironment env) {
                        if (!"yes".equals(System.getProperty("jpm.test.marker"))) {
                            processingEnv.getMessager().printMessage(javax.tools.Diagnostic.Kind.ERROR, "no -J option");
                        }
                        return false;
                    }
                }
                """);
        Fs.write(procSrc.resolve("META-INF/services/javax.annotation.processing.Processor"), "proc.Check\n");
        Path proc = dir.resolve("proc");
        assertEquals(
                0,
                ToolProvider.getSystemJavaCompiler()
                        .run(null, null, null, "-d", proc.toString(), procSrc.resolve("proc/Check.java").toString())
        );
        Fs.write(proc.resolve("META-INF/services/javax.annotation.processing.Processor"), "proc.Check\n");
        Fs.write(dir.resolve("src/p/A.java"), "package p; public class A { }");
        assertTrue(Compiler.compile(new Compiler.Request(
                "t",
                jdk,
                jdk.major(),
                List.of(dir.resolve("src")),
                List.of(),
                List.of(proc),
                dir.resolve("classes"),
                dir.resolve("state.json"),
                List.of("-J-Djpm.test.marker=yes", "-Xlint:all"),
                "k"
        )));
        assertTrue(Files.exists(dir.resolve("classes/p/A.class")));
        assertFalse(Fs.read(dir.resolve("classes.args")).contains("-J"), "javac refuses -J in an argfile");
    }

    @Test
    void javacsJvmStartsFastAndTheManifestsOptionsWin() {
        assertEquals(List.of("-XX:TieredStopAtLevel=1", "-XX:+UseSerialGC"), Compiler.jvmArgs(List.of("-Xlint:all")));
        assertEquals(
                List.of("-XX:TieredStopAtLevel=1", "-XX:+UseG1GC", "-Xmx1g"),
                Compiler.jvmArgs(List.of("-J-XX:+UseG1GC", "-J-Xmx1g")),
                "a JVM with two garbage collectors does not start"
        );
    }

    /**
     * Files that a processor writes to the class output (Velocity's velocity-plugin.json, AutoService's
     * META-INF/services) land in the classes folder; one it no longer writes is gone after the next build.
     */
    @Test
    void filesProcessorsWriteLandInTheClassesFolder(@TempDir Path dir) throws Exception {
        Jdk jdk = Toolchain.require(JavaSpec.any());
        Path proc = metaProcessor(dir);
        Fs.write(dir.resolve("src/p/Main.java"), "package p; public class Main { }");
        Fs.write(dir.resolve("src/p/Other.java"), "package p; public class Other { }");
        Compiler.Request req = new Compiler.Request(
                "t",
                jdk,
                jdk.major(),
                List.of(dir.resolve("src")),
                List.of(),
                List.of(proc),
                dir.resolve("classes"),
                dir.resolve("state.json"),
                List.of(),
                "k"
        );
        assertTrue(Compiler.compile(req));
        assertEquals("p.Main", Fs.read(dir.resolve("classes/META-INF/plugin.txt")));
        assertTrue(Files.exists(dir.resolve("classes/p/Other.class")));
        Files.delete(dir.resolve("src/p/Main.java"));
        assertTrue(Compiler.compile(req));
        assertFalse(
                Files.exists(dir.resolve("classes/META-INF/plugin.txt")),
                "a file the processor no longer writes is removed"
        );
        assertFalse(Files.exists(dir.resolve("classes.tmp")));
    }

    private static Path metaProcessor(Path dir) {
        Path procSrc = dir.resolve("proc-src");
        Fs.write(procSrc.resolve("proc/Meta.java"), """
                package proc;
                import java.io.Writer;
                import java.util.Set;
                import java.util.TreeSet;
                import javax.annotation.processing.*;
                import javax.lang.model.SourceVersion;
                import javax.lang.model.element.Element;
                import javax.lang.model.element.TypeElement;
                import javax.tools.StandardLocation;
                @SupportedAnnotationTypes("*")
                public class Meta extends AbstractProcessor {
                    private final Set<String> mains = new TreeSet<>();
                    @Override public SourceVersion getSupportedSourceVersion() { return SourceVersion.latestSupported(); }
                    @Override public boolean process(Set<? extends TypeElement> a, RoundEnvironment env) {
                        for (Element e : env.getRootElements()) {
                            if (e.getSimpleName().toString().startsWith("Main")) mains.add(e.toString());
                        }
                        if (env.processingOver() && !mains.isEmpty()) {
                            try (Writer w = processingEnv.getFiler().createResource(StandardLocation.CLASS_OUTPUT, "",
                                    "META-INF/plugin.txt").openWriter()) {
                                w.write(String.join(",", mains));
                            } catch (java.io.IOException ex) {
                                throw new java.io.UncheckedIOException(ex);
                            }
                        }
                        return false;
                    }
                }
                """);
        Path proc = dir.resolve("proc");
        assertEquals(
                0,
                ToolProvider.getSystemJavaCompiler()
                        .run(null, null, null, "-d", proc.toString(), procSrc.resolve("proc/Meta.java").toString())
        );
        Fs.write(proc.resolve("META-INF/services/javax.annotation.processing.Processor"), "proc.Meta\n");
        return proc;
    }

    private static final List<String> EXPORT_JAVAC_TREE =
            List.of("--add-exports", "jdk.compiler/com.sun.tools.javac.tree=ALL-UNNAMED");

    @Test
    void exportsFromJdkModulesWorkWhenTheJdkIsTheTarget(@TempDir Path dir) {
        Jdk jdk = Toolchain.require(JavaSpec.any());
        Fs.write(dir.resolve("src/p/A.java"), "package p; public class A { com.sun.tools.javac.tree.JCTree t; }");
        assertTrue(Compiler.compile(new Compiler.Request(
                "t",
                jdk,
                jdk.major(),
                List.of(dir.resolve("src")),
                List.of(),
                List.of(),
                dir.resolve("classes"),
                dir.resolve("state.json"),
                EXPORT_JAVAC_TREE,
                "k"
        )));
        assertTrue(Files.exists(dir.resolve("classes/p/A.class")));
    }

    @Test
    void crossCompilingStillChecksTheTargetApi(@TempDir Path dir) {
        Jdk jdk = Toolchain.require(JavaSpec.any());
        Assumptions.assumeTrue(jdk.major() >= 21, "needs JDK 21+ to target 17");
        Fs.write(dir.resolve("src/p/A.java"), "package p; public class A { java.util.SequencedCollection<String> s; }");
        Compiler.Request req = new Compiler.Request(
                "t",
                jdk,
                17,
                List.of(dir.resolve("src")),
                List.of(),
                List.of(),
                dir.resolve("classes"),
                dir.resolve("state.json"),
                List.of(),
                "k"
        );
        quietly(() -> assertThrows(JpmException.class, () -> Compiler.compile(req)));
    }

    @Test
    void crossCompilingWithExportsFromJdkModulesExplainsWhy(@TempDir Path dir) {
        Jdk jdk = Toolchain.require(JavaSpec.any());
        Assumptions.assumeTrue(jdk.major() >= 18, "needs a JDK newer than the target 17");
        Fs.write(dir.resolve("src/p/A.java"), "package p; public class A { }");
        Compiler.Request req = new Compiler.Request(
                "t",
                jdk,
                17,
                List.of(dir.resolve("src")),
                List.of(),
                List.of(),
                dir.resolve("classes"),
                dir.resolve("state.json"),
                EXPORT_JAVAC_TREE,
                "k"
        );
        quietly(() -> {
            JpmException e = assertThrows(JpmException.class, () -> Compiler.compile(req));
            assertTrue(e.getMessage().contains("build with JDK 17"), e.getMessage());
        });
    }

    @Test
    void argumentsJavacRefusesWithRelease() {
        assertEquals(
                "--add-exports jdk.compiler/com.sun.tools.javac.api=ALL-UNNAMED",
                Compiler.refusedWithRelease(
                        List.of("--add-exports", "jdk.compiler/com.sun.tools.javac.api=ALL-UNNAMED")
                )
        );
        assertEquals(
                "--add-exports java.base/sun.nio.ch=ALL-UNNAMED",
                Compiler.refusedWithRelease(List.of("--add-exports=java.base/sun.nio.ch=ALL-UNNAMED"))
        );
        assertEquals("--system", Compiler.refusedWithRelease(List.of("--system", "/opt/jdk")));
        assertNull(Compiler.refusedWithRelease(List.of("--add-exports", "my.module/my.pkg=ALL-UNNAMED", "-Xlint:all")));
        assertNull(Compiler.refusedWithRelease(List.of("-parameters")));
    }

    private static void quietly(Runnable r) {
        Logs.quietly(r);
    }
}
