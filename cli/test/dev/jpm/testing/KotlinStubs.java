package dev.jpm.testing;

import java.util.ArrayList;
import java.util.List;

/**
 * Stands in for Kotlin in a {@link TestRepo}, so that tests of Kotlin Multiplatform builds need no network: libraries
 * published like Kotlin's own, with a variant per target in their module metadata, and a compiler that reads the same
 * arguments as kotlinc. Its sources are not Kotlin: for the JVM, a {@code .kt} file holds the Java class
 * {@code <file name>Kt}, or nothing but comments; for JavaScript, a file's text goes into the klib and from there into
 * the linked program. A file with the word BROKEN does not compile.
 */
public final class KotlinStubs {
    public static final String VERSION = "2.5.0";

    private KotlinStubs() {
    }

    /**
     * Publishes the compiler and the standard library.
     */
    public static void publish(TestRepo repo) {
        repo.artifact("org.jetbrains.kotlin:kotlin-compiler-embeddable:" + VERSION)
                .javaClass("org.jetbrains.kotlin.cli.js.K2JSCompiler", JS)
                .javaClass("org.jetbrains.kotlin.cli.jvm.K2JVMCompiler", JVM)
                .publish();
        library(repo, "org.jetbrains.kotlin:kotlin-stdlib:" + VERSION).publish();
        library(repo, "org.jetbrains.kotlin:kotlin-test:" + VERSION).publish();
    }

    /**
     * Publishes a library for the JVM, JavaScript and WebAssembly: {@code <artifact>}, with the JVM's classes, whose
     * metadata says that the variant for JavaScript is {@code <artifact>-js}, a klib that depends on
     * {@code jsDependencies}, and the one for {@code wasmJs} {@code <artifact>-wasm-js}.
     *
     * @return the artifact of the klib, to add files to and publish again
     */
    public static TestRepo.Artifact library(TestRepo repo, String coordinates, String... jsDependencies) {
        String[] c = coordinates.split(":");
        repo.artifact(coordinates).module(redirect(c[0], c[1] + "-js", c[2])).publish();
        List<String> deps = new ArrayList<>();
        for (String d : jsDependencies) {
            String[] p = d.split(":");
            deps.add("{\"group\": \"" + p[0] + "\", \"module\": \"" + p[1] + "\", \"version\": {\"requires\": \"" + p[2]
                    + "\"}}");
        }
        String wasm = c[1] + "-wasm-js-" + c[2] + ".klib";
        repo.artifact(c[0] + ":" + c[1] + "-wasm-js:" + c[2])
                .klib()
                .module("{\"variants\": [{\"name\": \"wasmJsApiElements\", \"attributes\": " + WASM_JS
                        + ", \"files\": [{\"name\": \"" + wasm + "\", \"url\": \"" + wasm + "\"}]}]}")
                .publish();
        String klib = c[1] + "-js-" + c[2] + ".klib";
        return repo.artifact(c[0] + ":" + c[1] + "-js:" + c[2])
                .klib()
                .entry("default/manifest", "unique_name=" + c[1] + "\n")
                .module("{\"variants\": ["
                        + "{\"name\": \"jsRuntimeElements\", \"attributes\": " + attributes("js", "kotlin-runtime")
                        + ", \"dependencies\": [" + String.join(", ", deps) + "], \"files\": [{\"name\": \"" + klib
                        + "\", \"url\": \"" + klib + "\"}]}]}");
    }

    private static String redirect(String group, String js, String version) {
        return "{\"variants\": [{\"name\": \"jvmRuntimeElements\", \"attributes\": " + attributes("jvm", "java-runtime")
                + ", \"files\": [{\"name\": \"a.jar\", \"url\": \"a.jar\"}]}, {\"name\": \"jsRuntimeElements\", "
                + "\"attributes\": " + attributes("js", "kotlin-runtime")
                + ", \"available-at\": {\"url\": \"x\", \"group\": \"" + group + "\", \"module\": \"" + js
                + "\", \"version\": \"" + version
                + "\"}}, {\"name\": \"wasmJsRuntimeElements\", \"attributes\": " + WASM_JS
                + ", \"available-at\": {\"url\": \"x\", \"group\": \"" + group
                + "\", \"module\": \"" + js.replaceFirst("-js$", "-wasm-js") + "\", \"version\": \"" + version
                + "\"}}]}";
    }

    private static final String WASM_JS =
            attributes("wasm", "kotlin-api").replace("}", ", \"org.jetbrains.kotlin.wasm.target\": \"js\"}");

    private static String attributes(String platform, String usage) {
        return "{\"org.gradle.category\": \"library\", \"org.gradle.usage\": \"" + usage
                + "\", \"org.jetbrains.kotlin.platform.type\": \"" + platform + "\"}";
    }

    private static final String READ = """
                static List<String> arguments(String file) throws Exception {
                    List<String> out = new ArrayList<>();
                    for (String l : Files.readAllLines(Paths.get(file.substring(1)))) {
                        out.add(l.startsWith("\\"") ? l.substring(1, l.length() - 1).replace("\\\\\\"", "\\"").replace("\\\\\\\\", "\\\\") : l);
                    }
                    return out;
                }

                static String after(List<String> args, String name) {
                    return args.get(args.indexOf(name) + 1);
                }

                static String value(List<String> args, String name) {
                    for (String a : args) if (a.startsWith(name + "=")) return a.substring(name.length() + 1);
                    return null;
                }

                static List<Path> sources(List<String> args) throws Exception {
                    String fragments = String.valueOf(value(args, "-Xfragment-sources"));
                    List<Path> out = new ArrayList<>();
                    for (String a : args) {
                        if (a.startsWith("-") || !a.endsWith(".kt")) continue;
                        if (args.contains("-Xmulti-platform") && !fragments.contains(":" + a)) {
                            System.err.println("error: source '" + a + "' does not belong to any module");
                            System.exit(1);
                        }
                        if (new String(Files.readAllBytes(Paths.get(a)), "UTF-8").contains("BROKEN")) {
                            System.err.println(a + ":1:1: error: unresolved reference 'BROKEN'.");
                            System.exit(1);
                        }
                        out.add(Paths.get(a));
                    }
                    return out;
                }
            """;

    private static final String JS = """
            package org.jetbrains.kotlin.cli.js;
            import java.nio.file.*;
            import java.util.*;
            import java.util.zip.*;
            public class K2JSCompiler {
            """
            + READ + """
                        public static void main(String[] a) throws Exception {
                            List<String> args = arguments(a[a.length - 1]);
                            args.addAll(Arrays.asList(a).subList(0, a.length - 1));
                            Path dir = Paths.get(after(args, "-ir-output-dir"));
                            String name = after(args, "-ir-output-name");
                            System.out.println("info: stub");
                            Files.createDirectories(dir);
                            if (args.contains("-Xir-produce-js")) {
                                StringBuilder out = new StringBuilder();
                                for (String lib : after(args, "-libraries").split(java.io.File.pathSeparator)) out.append("// uses " + Paths.get(lib).getFileName() + "\\n");
                                try (ZipFile zip = new ZipFile(value(args, "-Xinclude"))) {
                                    ZipEntry code = zip.getEntry("code");
                                    out.append(new String(zip.getInputStream(code).readAllBytes(), "UTF-8"));
                                }
                                boolean wasm = args.contains("-Xwasm-target=wasm-js") || args.contains("-Xwasm-target=wasm-wasi");
                                String ext = wasm || after(args, "-module-kind").equals("es") ? ".mjs" : ".js";
                                if (wasm) Files.write(dir.resolve(name + ".wasm"), new byte[] {0, 'a', 's', 'm'});
                                Files.write(dir.resolve(name + ext), out.toString().getBytes("UTF-8"));
                                Files.write(dir.resolve(name + ext + ".map"), "{}\\n".getBytes("UTF-8"));
                                return;
                            }
                            StringBuilder code = new StringBuilder("// module " + value(args, "-Xir-module-name") + "\\n");
                            String fragments = value(args, "-Xfragment-sources");
                            for (Path p : sources(args)) {
                                String fragment = fragments.substring(0, fragments.indexOf(":" + p));
                                code.append("// " + fragment.substring(fragment.lastIndexOf(',') + 1) + " " + p.getFileName() + "\\n");
                                code.append(new String(Files.readAllBytes(p), "UTF-8").replace("\\r\\n", "\\n"));
                            }
                            try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(dir.resolve(name + ".klib")))) {
                                ZipEntry e = new ZipEntry("code");
                                e.setTime(0);
                                zip.putNextEntry(e);
                                zip.write(code.toString().getBytes("UTF-8"));
                            }
                        }
                    }
                    """;

    private static final String JVM = """
            package org.jetbrains.kotlin.cli.jvm;
            import java.nio.file.*;
            import java.util.*;
            public class K2JVMCompiler {
            """
            + READ + """
                        public static void main(String[] a) throws Exception {
                            List<String> args = arguments(a[a.length - 1]);
                            Path tmp = Files.createTempDirectory("kotlin-stub");
                            List<String> javac = new ArrayList<>(Arrays.asList("-nowarn", "-d", after(args, "-d"), "-cp", after(args, "-classpath")));
                            for (Path p : sources(args)) {
                                Path java = tmp.resolve(p.getFileName().toString().replace(".kt", "Kt.java"));
                                Files.copy(p, java);
                                javac.add(java.toString());
                            }
                            for (String s : args) if (s.endsWith(".java")) javac.add(s);
                            int code = javax.tools.ToolProvider.getSystemJavaCompiler().run(null, null, null, javac.toArray(new String[0]));
                            if (code != 0) System.exit(1);
                        }
                    }
                    """;
}
