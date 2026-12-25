package dev.jpm.build.impl;

import dev.jpm.DepKey;
import dev.jpm.Manifest.KotlinTarget;
import dev.jpm.build.Builder;
import dev.jpm.build.Compiler;
import dev.jpm.resolve.Graph;
import dev.jpm.resolve.Resolver;
import dev.jpm.util.JpmException;
import dev.jpm.version.Version;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.zip.ZipFile;

interface KotlinBackend {
    String JS_MAIN = "org.jetbrains.kotlin.cli.js.K2JSCompiler";
    String WASM_MAIN = "org.jetbrains.kotlin.cli.js.KotlinWasmCompiler";
    Version PACKED_KLIBS = Version.of("2.4.20");

    List<String> command(String version);

    Map<String, String> environment();

    List<String> library(String version, String module, Path klib, Collection<Path> libs, Path friend);

    List<String> program(Path out, String name, Path included, Collection<Path> libs, String main, boolean tests);

    static KotlinBackend of(Builder b, String target, Function<String, List<Path>> compilers) {
        return KotlinTarget.isNative(target) ? new Native(b, target) : new Web(target, compilers);
    }

    static List<Path> compiler(Builder b, String version) {
        return b.resolveTool(
                List.of(new Resolver.Root(
                        "kotlinc " + version,
                        DepKey.maven("org.jetbrains.kotlin", "kotlin-compiler-embeddable"),
                        version
                )),
                null,
                Graph.Walk.RUNTIME
        );
    }

    static boolean has(List<Path> compiler, String main) {
        for (Path jar : compiler) {
            if (!jar.getFileName().toString().startsWith("kotlin-compiler-embeddable")) continue;
            try (ZipFile zip = new ZipFile(jar.toFile())) {
                return zip.getEntry(main.replace('.', '/') + ".class") != null;
            } catch (IOException e) {
                throw JpmException.archive("Could not read", jar, e);
            }
        }
        return false;
    }

    record Web(String target, Function<String, List<Path>> compilers) implements KotlinBackend {
        private boolean wasm() {
            return !target.equals(KotlinTarget.JS);
        }

        @Override
        public List<String> command(String version) {
            List<String> out = new ArrayList<>(List.of("-cp", Compiler.join(compilers.apply(version))));
            boolean own = wasm() && has(compilers.apply(version), WASM_MAIN);
            out.add(own ? WASM_MAIN : JS_MAIN);
            if (wasm() && !own) out.add("-Xwasm");
            if (wasm()) out.add("-Xwasm-target=" + (target.equals(KotlinTarget.WASM_JS) ? "wasm-js" : "wasm-wasi"));
            return out;
        }

        @Override
        public Map<String, String> environment() {
            return Map.of();
        }

        private static List<String> common(Collection<Path> libs, Path out, String name) {
            return new ArrayList<>(List.of(
                    "-libraries",
                    Compiler.join(List.copyOf(libs)),
                    "-ir-output-dir",
                    out.toString(),
                    "-ir-output-name",
                    name
            ));
        }

        @Override
        public List<String> library(String version, String module, Path klib, Collection<Path> libs, Path friend) {
            String file = klib.getFileName().toString();
            List<String> out = common(libs, klib.getParent(), file.substring(0, file.length() - ".klib".length()));
            if (Version.of(version).compareTo(PACKED_KLIBS) < 0) out.add("-Xir-produce-klib-file");
            out.add("-Xir-module-name=" + module);
            if (friend != null) out.add("-Xfriend-modules=" + friend);
            return out;
        }

        @Override
        public List<String> program(
                Path out,
                String name,
                Path included,
                Collection<Path> libs,
                String main,
                boolean tests
        ) {
            List<String> args = common(libs, out, name);
            args.addAll(List.of("-Xir-produce-js", "-Xinclude=" + included, "-Xir-dce", "-source-map"));
            return args;
        }
    }

    record Native(Builder b, String target) implements KotlinBackend {
        @Override
        public List<String> command(String version) {
            Path home = KotlinNative.install(b.repo, version);
            List<String> out = new ArrayList<>(KotlinNative.properties());
            out.addAll(List.of(
                    "-Dkonan.home=" + home,
                    "-Dfile.encoding=UTF-8",
                    "-cp",
                    Compiler.join(KotlinNative.classpath(home)),
                    "org.jetbrains.kotlin.cli.utilities.MainKt",
                    "konanc",
                    "-target",
                    KotlinTarget.konan(target)
            ));
            return out;
        }

        @Override
        public Map<String, String> environment() {
            return KotlinNative.environment();
        }

        private static List<String> common(Collection<Path> libs, Path out) {
            List<String> args = new ArrayList<>(List.of("-o", out.toString()));
            for (Path lib : libs) args.addAll(List.of("-library", lib.toString()));
            return args;
        }

        @Override
        public List<String> library(String version, String module, Path klib, Collection<Path> libs, Path friend) {
            List<String> args = common(libs, klib);
            args.addAll(List.of("-produce", "library", "-module-name", module));
            if (friend != null) args.addAll(List.of("-friend-modules", friend.toString()));
            return args;
        }

        @Override
        public List<String> program(
                Path out,
                String name,
                Path included,
                Collection<Path> libs,
                String main,
                boolean tests
        ) {
            List<String> args = common(libs, out.resolve(name));
            args.addAll(List.of("-produce", "program", "-library", included.toString(), "-Xinclude=" + included));
            if (tests) args.addAll(List.of("-generate-test-runner", "-g"));
            else args.addAll(List.of("-opt", "-entry", main));
            return args;
        }
    }
}
