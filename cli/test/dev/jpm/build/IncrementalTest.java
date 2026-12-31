package dev.jpm.build;

import dev.jpm.Project;
import dev.jpm.maven.MavenRepo;
import dev.jpm.resolve.Graph;
import dev.jpm.resolve.Install;
import dev.jpm.testing.Logs;
import dev.jpm.toolchain.JavaSpec;
import dev.jpm.toolchain.Jdk;
import dev.jpm.toolchain.Toolchain;
import dev.jpm.util.Exec;
import dev.jpm.util.Fs;
import dev.jpm.util.Hash;
import dev.jpm.util.JpmException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Incremental compiles give the same output as a clean one and leave the classes of unaffected sources alone. Every
 * {@link Module#build} compares both, byte by byte.
 */
class IncrementalTest {
    /**
     * A module that is compiled again and again, and what its last compile did.
     */
    private static final class Module {
        private final Path dir;
        private Jdk jdk = Toolchain.require(JavaSpec.any());
        private List<Path> processors = List.of();
        private List<Path> others = List.of();
        private List<Path> upstream = List.of();
        private List<String> args = List.of();
        private String key = "k";
        private int clean;

        Module(Path dir) {
            this.dir = dir;
        }

        Module write(String file, String text) {
            Fs.write(dir.resolve("src").resolve(file), text);
            return this;
        }

        Module delete(String file) {
            Fs.deleteTree(dir.resolve("src").resolve(file));
            return this;
        }

        private Compiler.Request request(Path out) {
            List<Path> cp = new ArrayList<>(others);
            cp.addAll(processors);
            cp.addAll(upstream);
            return new Compiler.Request(
                    "t",
                    jdk,
                    jdk.major(),
                    List.of(dir.resolve("src")),
                    cp,
                    processors,
                    out.resolve("classes"),
                    out.resolve("state.json"),
                    args,
                    key,
                    List.of(),
                    out.resolve("files"),
                    others
            )
                    .seeing(Compiler.Visible.all(upstream.stream().map(Compiler.Visible::in).toList()));
        }

        /**
         * Compiles and returns the classes that were written, after checking that a clean compile gives the same.
         */
        Set<String> build() {
            Path out = dir.resolve("out");
            Fs.mkdirs(out);
            Set<String> written = new TreeSet<>();
            try {
                for (Path f : Fs.files(out.resolve("classes"), null))
                    Files.setLastModifiedTime(f, FileTime.fromMillis(0));
                Compiler.compile(request(out));
                for (Path f : Fs.files(out.resolve("classes"), ".class")) {
                    String name = Fs.slash(out.resolve("classes").relativize(f)).replace(".class", "");
                    if (Files.getLastModifiedTime(f).toMillis() != 0) written.add(name);
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            Path fresh = dir.resolve("clean" + clean++);
            Fs.mkdirs(fresh);
            Compiler.compile(request(fresh));
            for (String part : List.of("classes", "classes-generated", "files"))
                assertEquals(
                        contents(fresh.resolve(part)),
                        contents(out.resolve(part)),
                        part + " as after a clean compile"
                );
            Fs.deleteTree(fresh);
            assertFalse(Files.exists(out.resolve("classes.tmp")));
            assertFalse(Files.exists(out.resolve("classes.old")));
            return written;
        }

        void fails() {
            Path out = dir.resolve("out");
            Map<String, String> before = contents(out);
            Logs.quietly(() -> assertThrows(JpmException.class, () -> Compiler.compile(request(out))));
            Map<String, String> after = contents(out);
            before.remove("classes.args");
            after.remove("classes.args");
            assertEquals(before, after, "a failed compile leaves the last output and its state");
        }

        String run(String main) {
            List<String> cmd = new ArrayList<>(List.of(jdk.java(), "-cp", dir.resolve("out/classes").toString(), main));
            Exec.Result r = Exec.capture(dir, cmd);
            return (r.out() + r.err()).strip();
        }

        private static Map<String, String> contents(Path root) {
            Map<String, String> out = new TreeMap<>();
            for (Path f : Fs.files(root, null)) out.put(Fs.slash(root.relativize(f)), Hash.sha256(f));
            return out;
        }
    }

    @Test
    void plainJava(@TempDir Path dir) {
        Module m = new Module(dir)
                .write(
                        "p/A.java",
                        "package p; public class A { public static final int K = 1; public int f() { return 1; } "
                                + "static class N { } }"
                )
                .write("p/B.java", "package p; public class B extends A { int g() { return f(); } }")
                .write("p/C.java", "package p; public class C { long h() { return new B().f(); } }")
                .write(
                        "p/K.java",
                        "package p; public class K { int k() { switch (2) { case A.K: return 0; default: return A.K + "
                                + "1; } } }"
                )
                .write(
                        "p/L.java",
                        "package p; import java.util.*; public class L { List<String> l = new ArrayList<>(); }"
                )
                .write(
                        "p/Other.java",
                        "package p; public class Other { public static void main(String[] a) { System.out.println(new "
                                + "C().h() + \" \" + new K().k()); } }"
                )
                .write("p/package-info.java", "@Deprecated package p;");
        assertEquals(8, m.build().size());
        assertEquals("1 2", m.run("p.Other"));
        assertEquals(Set.of(), m.build(), "nothing changed");

        m.write(
                "p/A.java",
                "package p; public class A { public static final int K = 1; public int f() { return 3; } static class "
                        + "N { } }"
        );
        assertEquals(Set.of("p/A", "p/A$N", "p/package-info"), m.build(), "a method body");

        m.write(
                "p/A.java",
                "package p; public class A { public static final int K = 5; public int f() { return 3; } static class "
                        + "N { } }"
        );
        Set<String> constant = m.build();
        assertTrue(
                constant.contains("p/K") && !constant.contains("p/L"),
                "an inlined constant recompiles its users: " + constant
        );
        assertEquals("3 6", m.run("p.Other"));

        m.write(
                "p/A.java",
                "package p; public class A { public static final int K = 5; public int f() { return 3; }"
                        + " public long f(int... x) { return 4; } }"
        );
        Set<String> abi = m.build();
        assertTrue(abi.containsAll(Set.of("p/A", "p/B", "p/C")) && !abi.contains("p/L"), "an inherited method: " + abi);

        m.write("p/ArrayList.java", "package p; class ArrayList<T> extends java.util.ArrayList<T> { }");
        assertTrue(m.build().contains("p/L"), "a new class takes the place of an imported one");
        m.delete("p/ArrayList.java");
        assertTrue(m.build().contains("p/L"), "and back");
        assertFalse(Files.exists(dir.resolve("out/classes/p/ArrayList.class")));

        m.delete("p/L.java").write("p/Renamed.java", "package p; class Renamed { Object o = new Object() { }; }");
        assertEquals(Set.of("p/Renamed", "p/Renamed$1", "p/package-info"), m.build());
        m.key = "other flags or classpath";
        assertTrue(m.build().contains("p/Other"), "changed inputs compile everything");
    }

    /**
     * Changes that leave no trace in the erased signature or in the class files of the sources they affect.
     */
    @Test
    void changesThatAreHardToSee(@TempDir Path dir) {
        Module m = new Module(dir)
                .write(
                        "p/G.java",
                        "package p; import java.util.*; public class G { static List<String> l() { return null; } }"
                )
                .write(
                        "p/UseG.java",
                        "package p; public class UseG { static Object o(Object x) { return x; } Object u() { return "
                                + "o(G.l().get(0)); } }"
                )
                .write("p/Fn.java", "package p; interface Fn { void run(); }")
                .write("p/Fn2.java", "package p; interface Fn2 { int run(int x); }")
                .write("p/Over.java", "package p; class Over { static void on(Fn f) { } static void on(Fn2 f) { } }")
                .write("p/Lambda.java", "package p; class Lambda { void l() { Over.on(() -> { }); } }")
                .write(
                        "p/Chain1.java",
                        "package p; class Chain1 { static final int X = 1; static final int Z = Chain2.Y + 1; }"
                )
                .write("p/Chain2.java", "package p; class Chain2 { static final int Y = Chain1.X + 1; }")
                .write(
                        "p/Shape.java",
                        "package p; sealed interface Shape permits Circle { } record Circle(int r) implements Shape { "
                                + "}"
                )
                .write("p/Lone.java", "package p; class Lone { }");
        m.build();
        m.write(
                "p/G.java",
                "package p; import java.util.*; public class G { static List<Integer> l() { return null; } }"
        );
        assertTrue(m.build().contains("p/UseG"), "a type argument");
        m.write(
                "p/Chain1.java",
                "package p; class Chain1 { static final int X = 7; static final int Z = Chain2.Y + 1; }"
        );
        assertEquals(Set.of("p/Chain1", "p/Chain2"), m.build(), "constants that depend on each other");
        m.write("p/Fn2.java", "package p; interface Fn2 { void run(); }");
        m.fails();
        m.write("p/Fn2.java", "package p; interface Fn2 { int run(long x); }");
        assertEquals(Set.of("p/Fn2", "p/Over", "p/Lambda"), m.build(), "the parameter of another overload");
        m.write("p/B.java", "package p; class Lone { }");
        m.fails();
    }

    @Test
    void failedAndInterruptedBuilds(@TempDir Path dir) {
        Module m = new Module(dir)
                .write("p/A.java", "package p; public class A { int f() { return 1; } }")
                .write("p/B.java", "package p; public class B { int g() { return new A().f(); } }")
                .write("p/C.java", "package p; public class C { }");
        m.build();
        m.write("p/A.java", "package p; public class A { long f() { return 1; } }");
        m.fails();
        m.write("p/B.java", "package p; public class B { long g() { return new A().f(); } }");
        assertEquals(Set.of("p/A", "p/B"), m.build(), "the build after a failed one is incremental");
        m.delete("p/A.java");
        m.fails();
        m.write("p/A.java", "package p; public class A { long f() { return 1; } }");
        assertEquals(Set.of(), m.build(), "the deleted source is back");

        Fs.deleteTree(dir.resolve("out/state.json"));
        Fs.deleteTree(dir.resolve("out/classes/p/B.class"));
        assertEquals(Set.of("p/A", "p/B", "p/C"), m.build(), "an interrupted build leaves no state");

        m.delete("p/A.java");
        m.fails();
        m.fails();
        m.write("p/B.java", "package p; public class B { }");
        assertEquals(Set.of("p/B"), m.build(), "nothing uses the deleted class any more");
        assertFalse(Files.exists(dir.resolve("out/classes/p/A.class")));
    }

    @Test
    void namedModule(@TempDir Path dir) {
        Module m = new Module(dir)
                .write("module-info.java", "module m.x { exports p.api; provides Runnable with p.q.B; }")
                .write("p/api/A.java", "package p.api; public class A { public int a() { return p.q.B.b(); } }")
                .write(
                        "p/q/B.java",
                        "package p.q; public class B implements Runnable { public void run() { } public static int b() "
                                + "{ return 2; } }"
                )
                .write("p/q/C.java", "package p.q; class C { int c() { return new p.api.A().a(); } }")
                .write("p/q/D.java", "package p.q; class D { }");
        assertEquals(5, m.build().size());
        m.write(
                "p/q/B.java",
                "package p.q; public class B implements Runnable { public void run() { } public static int b() { "
                        + "return 3; } }"
        );
        assertEquals(Set.of("module-info", "p/q/B"), m.build(), "a method body");
        m.write(
                "p/q/B.java",
                "package p.q; public class B implements Runnable { public void run() { } public static short b() { "
                        + "return 3; } }"
        );
        assertEquals(Set.of("module-info", "p/api/A", "p/q/B"), m.build(), "a signature");
        m.delete("p/q/D.java");
        assertEquals(Set.of("module-info"), m.build());
        m.write("p/r/New.java", "package p.r; class New { }");
        assertTrue(m.build().contains("p/q/C"), "a new package compiles the module");
        m.write("module-info.java", "module m.x { exports p.api; exports p.q; provides Runnable with p.q.B; }");
        assertTrue(m.build().contains("p/q/C"), "a changed declaration compiles the module");
        m.delete("p/api/A.java").delete("p/q/C.java");
        m.fails();
        m.write("module-info.java", "module m.x { exports p.q; requires java.logging; }");
        m.build();
    }

    @Test
    void isolatingProcessor(@TempDir Path dir) {
        Module m = new Module(dir);
        m.processors = List.of(processors(dir, m.jdk, "proc.Make,isolating\nproc.Register,aggregating"));
        m.write("p/Base.java", "package p; class Base { private int hidden; void m() { } }")
                .write("p/A.java", "package p; @ann.Make class A extends Base { int x; }")
                .write("p/B.java", "package p; @ann.Make class B { int y; }")
                .write("p/User.java", "package p; class User { Object o = new AMaker().x; }")
                .write("p/Plain.java", "package p; class Plain { Base b; }");
        assertTrue(m.build().containsAll(Set.of("p/A", "p/AMaker", "p/B", "p/BMaker", "p/User")));
        assertEquals("p.A x hidden", Fs.read(dir.resolve("out/files/make/p.A.txt")));
        assertFalse(
                Files.exists(dir.resolve("out/classes/make/p.A.txt")),
                "with a files folder, not next to the classes"
        );

        m.write("p/Plain.java", "package p; class Plain { Base b; int i() { return 1; } }");
        assertEquals(Set.of("p/Plain"), m.build(), "a source without annotations");
        m.write("p/B.java", "package p; @ann.Make class B { int y; int z() { return 1; } }");
        assertEquals(Set.of("p/B", "p/BMaker"), m.build(), "an annotated source and what is generated from it");
        m.write("p/Base.java", "package p; class Base { private int hidden; void m() { hidden++; } }");
        assertEquals(Set.of("p/Base"), m.build(), "a method body, which processors do not see");
        m.write("p/Base.java", "package p; class Base { private int renamed; void m() { renamed++; } }");
        assertEquals(
                Set.of("p/A", "p/AMaker", "p/Base", "p/User"),
                m.build(),
                "a private field that the processor reads for A"
        );
        assertEquals("p.A x renamed", Fs.read(dir.resolve("out/files/make/p.A.txt")));
        m.write("p/A.java", "package p; @ann.Make class A extends Base { long x; }");
        assertEquals(Set.of("p/A", "p/AMaker", "p/User"), m.build(), "a generated class changed for its user");

        m.write("p/A.java", "package p; class A extends Base { long x; }");
        m.fails();
        m.write("p/User.java", "package p; class User { }");
        assertEquals(Set.of("p/A", "p/User"), m.build());
        m.delete("p/B.java");
        assertEquals(Set.of(), m.build());
        assertEquals(
                List.of(),
                Fs.files(dir.resolve("out/classes-generated"), null),
                "what was generated from B is gone"
        );
        assertEquals(List.of(), Fs.files(dir.resolve("out/files"), null));
    }

    @Test
    void aggregatingProcessor(@TempDir Path dir) {
        Module m = new Module(dir);
        m.processors = List.of(processors(dir, m.jdk, "proc.Make,isolating\nproc.Register,aggregating"));
        m.write("p/A.java", "package p; @ann.Register @ann.Make class A { int x; }")
                .write("p/B.java", "package p; @ann.Register class B { }")
                .write(
                        "p/User.java",
                        "package p; class User { public static void main(String[] a) { "
                                + "System.out.print(gen.Registry.NAMES); } }"
                )
                .write("p/Plain.java", "package p; class Plain { }")
                .write("p/Plain2.java", "package p; class Plain2 { }");
        m.build();
        assertEquals("p.A p.B", m.run("p.User"));
        m.write("p/Plain.java", "package p; class Plain { int i() { return 1; } }");
        assertEquals(
                Set.of("gen/Registry", "p/A", "p/AMaker", "p/B", "p/Plain"),
                m.build(),
                "with the sources the processor reads"
        );
        m.write("p/C.java", "package p; @ann.Register class C { }");
        assertFalse(m.build().contains("p/Plain2"));
        assertEquals("p.A p.B p.C", m.run("p.User"), "the user of the generated constant is compiled again");
        m.delete("p/B.java");
        assertFalse(m.build().contains("p/Plain2"));
        assertEquals("p.A p.C", m.run("p.User"));
        m.delete("p/A.java").delete("p/C.java");
        m.fails();
        m.delete("p/User.java");
        m.build();
        assertFalse(Files.exists(dir.resolve("out/classes/gen/Registry.class")));
    }

    @Test
    void processorInAProjectBehindALink(@TempDir Path dir) throws IOException {
        Path link = dir.resolve("link");
        try {
            Files.createSymbolicLink(link, Files.createDirectory(dir.resolve("real")));
        } catch (IOException | UnsupportedOperationException e) {
            assumeTrue(false, "links cannot be created here: " + e);
        }
        Module m = new Module(link);
        m.processors = List.of(processors(dir, m.jdk, "proc.Make,isolating\nproc.Register,aggregating"));
        m.write("p/A.java", "package p; @ann.Make class A { int x; }").write("p/B.java", "package p; class B { }");
        m.build();
        m.write("p/B.java", "package p; class B { int i; }");
        assertEquals(Set.of("p/B"), m.build());
        m.write("p/A.java", "package p; @ann.Make class A { int y; }");
        assertEquals(Set.of("p/A", "p/AMaker"), m.build());
    }

    @Test
    void processorsThatNeedEverySource(@TempDir Path dir) {
        Module m = new Module(dir)
                .write("p/A.java", "package p; @ann.Make class A { int x; }")
                .write("p/B.java", "package p; class B { }");
        m.processors = List.of(processors(dir, m.jdk, ""));
        m.build();
        m.write("p/B.java", "package p; class B { int i; }");
        assertEquals(Set.of("p/A", "p/AMaker", "p/B"), m.build(), "a processor that declares nothing");

        m.key = "2";
        m.processors = List.of(processors(dir, m.jdk, "proc.Make,dynamic\nproc.Register,isolating"));
        m.args = List.of("-Amake=isolating");
        m.build();
        m.write("p/B.java", "package p; class B { int j; }");
        assertEquals(Set.of("p/B"), m.build(), "a dynamic processor that is isolating");
        m.args = List.of("-Amake=no");
        m.build();
        m.write("p/B.java", "package p; class B { int k; }");
        assertEquals(Set.of("p/A", "p/AMaker", "p/B"), m.build(), "a dynamic processor that is not");

        m.args = List.of("-Amake=isolating");
        m.write("p/B.java", "package p; @ann.Register class B { int k; }")
                .write("p/C.java", "package p; @ann.Register class C { }");
        m.build();
        m.write("p/A.java", "package p; @ann.Make class A { int x; int f() { return 1; } }");
        assertTrue(
                m.build().contains("p/C"),
                "a processor that generates from two sources is not isolating, whatever it says"
        );
    }

    @Test
    void aProcessorThatIsNeverCalledLeavesTheModuleIncremental(@TempDir Path dir) {
        Module m =
                new Module(dir).write("p/A.java", "package p; class A { }").write("p/B.java", "package p; class B { }");
        m.processors = List.of(processors(dir, m.jdk, ""));
        m.build();
        m.write("p/B.java", "package p; class B { int i; }");
        assertEquals(Set.of("p/B"), m.build(), "nothing has an annotation of the processors");
        m.write("p/B.java", "package p; @ann.Make class B { int i; }");
        assertEquals(Set.of("p/A", "p/B", "p/BMaker"), m.build(), "now one has");
        m.write("p/A.java", "package p; class A { int i; }");
        assertEquals(Set.of("p/A", "p/B", "p/BMaker"), m.build(), "and still has");
    }

    /**
     * Changes in another module recompile the sources that see them, whether the module is one compiled by jpm or a
     * folder of classes.
     */
    @Test
    void changesInAnotherModule(@TempDir Path dir) {
        Module api = new Module(dir.resolve("api"))
                .write("api/Base.java", "package api; public class Base { public int f() { return 1; } }")
                .write("api/Sub.java", "package api; public class Sub extends Base { }")
                .write("api/K.java", "package api; public class K { public static final int N = 1; }");
        Module m = new Module(dir.resolve("m"))
                .write("p/UsesSub.java", "package p; class UsesSub { long x = new api.Sub().f(); }")
                .write("p/UsesK.java", "package p; class UsesK { int x = api.K.N; }")
                .write("p/Star.java", "package p; import api.*; class Star { Other o; }")
                .write("p/Other.java", "package p; class Other { }");
        m.upstream = List.of(dir.resolve("api/out/classes"));
        api.build();
        m.build();
        assertEquals(Set.of(), m.build());

        api.write("api/Base.java", "package api; public class Base { public int f() { return 2; } }").build();
        assertEquals(Set.of(), m.build(), "a method body");
        api.write("api/Base.java", "package api; public class Base { public long f() { return 2; } }").build();
        assertEquals(Set.of("p/UsesSub"), m.build(), "a signature, seen through a class that did not change");
        api.write("api/K.java", "package api; public class K { public static final int N = 2; }").build();
        assertEquals(Set.of("p/UsesK"), m.build(), "a constant");
        api.write("api/Extra.java", "package api; public class Extra { }").build();
        assertEquals(Set.of(), m.build(), "a class whose name nothing uses");

        m.delete("p/Other.java");
        m.fails();
        api.write("api/Other.java", "package api; public class Other { }").build();
        assertEquals(Set.of("p/Star"), m.build(), "a new class that a name now means");
        api.delete("api/Other.java").build();
        m.fails();
        m.fails();
        m.write("p/Other.java", "package p; class Other { }");
        assertTrue(m.build().contains("p/Other"));
    }

    @Test
    void aPackageOfAnotherModuleThatIsGone(@TempDir Path dir) {
        Module api = new Module(dir.resolve("api"))
                .write("a/A.java", "package a; public class A { }")
                .write("b/B.java", "package b; public class B { }");
        Module m = new Module(dir.resolve("m"))
                .write("p/P.java", "package p; import b.*; class P { }")
                .write("p/Q.java", "package p; class Q { }");
        m.upstream = List.of(dir.resolve("api/out/classes"));
        api.build();
        m.build();
        api.delete("b/B.java").build();
        m.fails();
    }

    /**
     * Dev dependencies without processors are on the processor path too.
     */
    @Test
    void processorPathWithoutProcessors(@TempDir Path dir) {
        Module m =
                new Module(dir).write("p/A.java", "package p; class A { }").write("p/B.java", "package p; class B { }");
        Fs.write(dir.resolve("lib/readme.txt"), "a library");
        m.processors = List.of(dir.resolve("lib"));
        m.build();
        m.write("p/B.java", "package p; class B { int i; }");
        assertEquals(Set.of("p/B"), m.build());
        Fs.write(dir.resolve("lombok.config"), "a = b\n");
        assertEquals(Set.of("p/A", "p/B"), m.build(), "Lombok reads its configuration from files above the sources");
    }

    /**
     * Classes that another compiler (kotlinc) made for the module recompile only the sources that use them.
     */
    @Test
    void classesOfOtherLanguages(@TempDir Path dir) {
        Module m = new Module(dir)
                .write("p/A.java", "package p; class A { int f() { return Kt.K + new Kt().k(); } }")
                .write("p/B.java", "package p; class B { }")
                .write("p/C.java", "package p; class C { }");
        Path kotlin = dir.resolve("kotlin-classes");
        m.others = List.of(kotlin);
        other(
                m.jdk,
                dir,
                kotlin,
                "package p; public class Kt { public static final int K = 1; public int k() { return 1; } }"
        );
        m.build();
        other(
                m.jdk,
                dir,
                kotlin,
                "package p; public class Kt { public static final int K = 1; public int k() { return 2; } }"
        );
        assertEquals(Set.of(), m.build(), "a function body");
        other(
                m.jdk,
                dir,
                kotlin,
                "package p; public class Kt { public static final int K = 3; public int k() { return 2; } }"
        );
        assertEquals(Set.of("p/A"), m.build(), "a constant");
        m.write("p/C.java", "package p; class C { int i; }");
        assertEquals(Set.of("p/C"), m.build());
        Fs.deleteTree(kotlin.resolve("p/Kt.class"));
        m.fails();
        m.write("p/Kt.java", "package p; class Kt { static final long K = 1; int k() { return 1; } }")
                .write("p/A.java", "package p; class A { long f() { return Kt.K; } }");
        assertEquals(Set.of("p/A", "p/Kt"), m.build(), "converted to Java");
    }

    @Test
    void declarationsAreEverythingButBodies(@TempDir Path dir) {
        Jdk jdk = Toolchain.require(JavaSpec.any());
        Path a = dir.resolve("A.java"), list = dir.resolve("list");
        String source =
                "class A { static final int K = 1; static { int i = 1; } int f(int x) { return 1; } class N { void g() "
                        + "{ } } }";
        Fs.write(a, source);
        List<String> before = Compiler.declarations(jdk, List.of(a), list);
        assertEquals(1, before.size());
        Fs.write(
                a,
                source.replace("int i = 1;", "int j = 2;")
                        .replace("return 1;", "return 2 + x;")
                        .replace("g() { }", "g() { f(1); }")
        );
        assertEquals(before, Compiler.declarations(jdk, List.of(a), list));
        for (String[] change : new String[][]{
            {"K = 1", "K = 2"}, {"int x", "int y"}, {"void g", "public void g"}, {"class N", "class M"}
        }) {
            Fs.write(a, source.replace(change[0], change[1]));
            assertFalse(before.equals(Compiler.declarations(jdk, List.of(a), list)), change[1]);
        }
    }

    /**
     * A workspace module compiled against a sibling's classes is recompiled when the sibling's constants or
     * signatures change (javac inlines constants, and a call links to the exact signature), and not when only a
     * method body or a private member does.
     */
    @Test
    void siblingModuleChangesRecompileDependents(@TempDir Path tmp) throws Exception {
        System.setProperty("jpm.home", tmp.resolve("home").toString());
        Path ws = tmp.resolve("ws");
        Fs.write(
                ws.resolve("project.jsonc"),
                "{ \"name\": \"ws\", \"version\": \"1.0.0\", \"workspace\": [\"a\", \"b\"] }"
        );
        Fs.write(ws.resolve("a/project.jsonc"), "{ \"name\": \"a\" }");
        Fs.write(ws.resolve("b/project.jsonc"), "{ \"name\": \"b\", \"runtime\": { \"workspace:a\": \"*\" } }");
        Path a = ws.resolve("a/src/a/A.java");
        String source = "package a; public class A { public static final String V = \"v1\";"
                + " public static int twice(int x) { return helper(x); } private static int helper(int x) { return 2 * "
                + "x; } }";
        Fs.write(a, source);
        Fs.write(
                ws.resolve("b/src/b/B.java"),
                "package b; public class B { public static String v() { return a.A.V + a.A.twice(2); } }"
        );
        Project p = Project.load(ws);
        Graph g = Install.run(p, new MavenRepo(p.root.repositories), new Install.Options(false, true, Set.of(), true));
        Path bClass = Builder.classesDir(p.module("b")).resolve("b/B.class");
        assertTrue(compileB(p, g));
        assertTrue(bytes(bClass).contains("v1"));
        assertFalse(compileB(p, g), "nothing changed");

        source = source.replace("\"v1\"", "\"v2\"");
        Fs.write(a, source);
        assertTrue(compileB(p, g), "a constant b inlines changed");
        assertTrue(bytes(bClass).contains("v2") && !bytes(bClass).contains("v1"), "b has the new constant");

        source = source.replace("2 * x", "x + x").replace("helper", "doubled");
        Fs.write(a, source);
        assertFalse(compileB(p, g), "only a method body and a private method of a changed");

        source = source.replace("int x", "long x").replace("return x + x", "return (int) (x + x)");
        Fs.write(a, source);
        assertTrue(compileB(p, g), "a signature b calls changed");
        assertTrue(bytes(bClass).contains("(J)I"), "b links to the new signature");
    }

    private static String bytes(Path classFile) throws IOException {
        return Files.readString(classFile, StandardCharsets.ISO_8859_1);
    }

    private static boolean compileB(Project p, Graph g) {
        boolean[] ran = new boolean[1];
        Logs.quietly(
                () ->
                        ran[0] =
                                new Builder(p, g, new MavenRepo(p.root.repositories), Env.Mode.DEVELOPMENT)
                                        .compileMain(p.module("b"))
        );
        return ran[0];
    }

    private static void other(Jdk jdk, Path dir, Path out, String source) {
        Path java = dir.resolve("kotlin/p/Kt.java");
        Fs.write(java, source);
        Exec.checked(dir, List.of(jdk.javac(), "-d", out.toString(), java.toString()));
    }

    /**
     * Two annotation processors with their annotations, which declare {@code incremental} in the file Gradle reads.
     * {@code Make} generates a class and a file for each annotated class, from its fields and those of its superclass;
     * {@code Register} one class that lists all annotated classes.
     */
    private static Path processors(Path dir, Jdk jdk, String incremental) {
        Path src = dir.resolve("processors-src"), out = dir.resolve("processors-" + incremental.hashCode());
        Fs.write(src.resolve("ann/Make.java"), """
                package ann;
                import java.lang.annotation.*;
                @Retention(RetentionPolicy.SOURCE) public @interface Make { }
                """);
        Fs.write(src.resolve("ann/Register.java"), "package ann; public @interface Register { }");
        Fs.write(src.resolve("proc/Make.java"), """
                package proc;
                import java.io.Writer;
                import java.util.*;
                import javax.annotation.processing.*;
                import javax.lang.model.SourceVersion;
                import javax.lang.model.element.*;
                import javax.lang.model.type.DeclaredType;
                import javax.tools.StandardLocation;
                @SupportedAnnotationTypes("ann.Make")
                public class Make extends AbstractProcessor {
                    @Override public Set<String> getSupportedOptions() {
                        String kind = processingEnv == null ? null : processingEnv.getOptions().get("make");
                        return "isolating".equals(kind) ? Set.of("make", "org.gradle.annotation.processing.isolating") : Set.of("make");
                    }
                    @Override public SourceVersion getSupportedSourceVersion() { return SourceVersion.latestSupported(); }
                    @Override public boolean process(Set<? extends TypeElement> a, RoundEnvironment env) {
                        for (TypeElement ann : a) for (Element e : env.getElementsAnnotatedWith(ann)) {
                            TypeElement t = (TypeElement) e;
                            StringBuilder names = new StringBuilder(t.toString()), fields = new StringBuilder();
                            for (TypeElement c = t; !c.toString().equals("java.lang.Object"); c = (TypeElement) ((DeclaredType) c.getSuperclass()).asElement()) {
                                for (Element f : c.getEnclosedElements()) if (f.getKind() == ElementKind.FIELD) {
                                    names.append(' ').append(f.getSimpleName());
                                    fields.append("public ").append(f.asType()).append(' ').append(f.getSimpleName()).append("; ");
                                }
                            }
                            String pkg = processingEnv.getElementUtils().getPackageOf(t).toString();
                            try (Writer w = processingEnv.getFiler().createSourceFile(t + "Maker", t).openWriter()) {
                                w.write("package " + pkg + "; class " + t.getSimpleName() + "Maker { " + fields + "}");
                            } catch (java.io.IOException x) { throw new java.io.UncheckedIOException(x); }
                            try (Writer w = processingEnv.getFiler().createResource(StandardLocation.CLASS_OUTPUT, "", "make/" + t + ".txt", t).openWriter()) {
                                w.write(names.toString());
                            } catch (java.io.IOException x) { throw new java.io.UncheckedIOException(x); }
                        }
                        return true;
                    }
                }
                """);
        Fs.write(src.resolve("proc/Register.java"), """
                package proc;
                import java.io.Writer;
                import java.util.*;
                import javax.annotation.processing.*;
                import javax.lang.model.SourceVersion;
                import javax.lang.model.element.*;
                @SupportedAnnotationTypes("ann.Register")
                public class Register extends AbstractProcessor {
                    @Override public SourceVersion getSupportedSourceVersion() { return SourceVersion.latestSupported(); }
                    @Override public boolean process(Set<? extends TypeElement> a, RoundEnvironment env) {
                        for (TypeElement ann : a) {
                            List<Element> all = new ArrayList<>(env.getElementsAnnotatedWith(ann));
                            StringJoiner names = new StringJoiner(" ");
                            for (Element e : all) names.add(e.toString());
                            try (Writer w = processingEnv.getFiler().createSourceFile("gen.Registry", all.toArray(new Element[0])).openWriter()) {
                                w.write("package gen; public class Registry { public static final String NAMES = \\"" + names + "\\"; }");
                            } catch (java.io.IOException x) { throw new java.io.UncheckedIOException(x); }
                        }
                        return true;
                    }
                }
                """);
        List<String> cmd = new ArrayList<>(List.of(jdk.javac(), "-proc:none", "-d", out.toString()));
        for (Path f : Fs.files(src, ".java")) cmd.add(f.toString());
        Exec.checked(dir, cmd);
        Fs.write(out.resolve("META-INF/services/javax.annotation.processing.Processor"), "proc.Make\nproc.Register\n");
        if (!incremental.isEmpty())
            Fs.write(out.resolve("META-INF/gradle/incremental.annotation.processors"), incremental + "\n");
        return out;
    }

    /**
     * On Windows and macOS the folder of the old name would stay, and the jar would have the class under it.
     */
    @Test
    void packageThatChangesItsCase(@TempDir Path dir) {
        Module m = new Module(dir)
                .write("p/A.java", "package pkg; class A { }")
                .write("q/B.java", "package q; class B { }");
        m.build();
        m.write("p/A.java", "package Pkg; class A { }");
        assertTrue(m.build().contains("Pkg/A"));
        m.write("p/A.java", "package Pkg; class a { }");
        assertTrue(m.build().contains("Pkg/a"));
    }

    @Test
    void sourceFolderOutsideTheModule(@TempDir Path dir) {
        Fs.mkdirs(dir.resolve("m"));
        Module m = new Module(dir.resolve("m").resolve(".."))
                .write("p/A.java", "package p; class A { }")
                .write("p/B.java", "package p; class B { }");
        m.build();
        m.write("p/A.java", "package p; class A { int a; }");
        assertEquals(Set.of("p/A"), m.build());
    }

    /**
     * The driver needs JDK 9. This runs the JDK at hand as if it were a JDK 8, since the tests have none.
     */
    @Test
    void jdk8CompilesEverything(@TempDir Path dir) {
        Module m = new Module(dir)
                .write("p/A.java", "package p; class A { int a() { return 1; } }")
                .write("p/B.java", "package p; class B { }");
        Jdk real = m.jdk;
        m.jdk = new Jdk(real.home(), 8, "1.8.0_512", false, real.distribution(), false);
        m.args = List.of("-Xlint:-options");
        assertEquals(Set.of("p/A", "p/B"), m.build());
        assertEquals(Set.of(), m.build(), "nothing changed");
        m.write("p/A.java", "package p; class A { int a() { return 2; } }");
        assertEquals(Set.of("p/A", "p/B"), m.build());
        m.write("p/A.java", "package p; class A { int a() { return x; } }");
        m.fails();
        m.delete("p/A.java");
        assertEquals(Set.of("p/B"), m.build());
    }
}
