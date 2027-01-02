package dev.jpm.impl;

import dev.jpm.DepKey;
import dev.jpm.Manifest;
import dev.jpm.Manifest.KotlinTarget;
import dev.jpm.api.json.Jsonc;
import dev.jpm.util.JpmException;
import dev.jpm.util.Strings;
import dev.jpm.version.Version;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class TargetReader {
    private static final Set<String> JVM_FIELDS = Set.of("runtime", "dev", "test", "args");
    private static final Set<String> OTHER_FIELDS = Set.of("runtime", "test", "args");
    private static final Set<String> NATIVE_FIELDS = Set.of("runtime", "test", "args", "main");
    private static final List<String> ONLY_FOR_THE_JVM = List.of(
            "main",
            "package",
            "target",
            "javacArgs",
            "nativeArgs",
            "testJvmArgs",
            "splitTests",
            "groovy",
            "scala",
            "relocate",
            "minify",
            "patches",
            "extension"
    );
    private static final Version FIRST_KOTLIN = Version.of("2.0.0");

    private TargetReader() {
    }

    public static Map<String, KotlinTarget> read(
            ManifestReader reader,
            Jsonc.Node root,
            Set<String> exclude,
            boolean module
    ) {
        Jsonc.Node kotlin = root.get("kotlin");
        Jsonc.Node n = kotlin == null || !kotlin.isObject() ? null : kotlin.get("targets");
        if (n == null) return Map.of();
        if (!module && root.get("workspace") != null) {
            throw reader.err(n, "the workspace root builds nothing, so it has no targets").withHint(
                    "set \"targets\" in the \"kotlin\" of the" + " modules; they still take the version from the root"
            );
        }
        if (!n.isObject() || n.members.isEmpty()) {
            throw reader.err(
                    n,
                    "kotlin.targets must be an object of target to its settings, such as {\"jvm\": {}, \"js\": {}}"
            );
        }
        Map<String, KotlinTarget> out = new LinkedHashMap<>();
        for (Jsonc.Member t : n.members.values()) out.put(t.key, target(reader, t, exclude));
        return Collections.unmodifiableMap(out);
    }

    private static KotlinTarget target(ManifestReader reader, Jsonc.Member t, Set<String> exclude) {
        int line = reader.line(t.keyStart);
        String where = "kotlin.targets." + t.key;
        if (!KotlinTarget.KNOWN.contains(t.key)) {
            String near = KotlinTarget.KNOWN.stream()
                    .filter(k -> k.equalsIgnoreCase(t.key))
                    .findFirst()
                    .orElseGet(() -> Strings.closest(t.key, KotlinTarget.KNOWN));
            throw JpmException.at(
                    reader.file(),
                    line,
                    "unknown Kotlin target \"" + t.key
                            + "\"; jpm builds for jvm, js, wasmJs, wasmWasi and Kotlin/Native's, such as linuxX64"
            )
                    .withHint(near == null ? null : "did you mean \"" + near + "\"?");
        }
        boolean jvm = t.key.equals(KotlinTarget.JVM), nativeCode = KotlinTarget.isNative(t.key);
        if (!t.value.isObject())
            throw reader.err(t.value, where + " must be an object, such as {} or {\"runtime\": {...}}");
        for (Jsonc.Member f : t.value.members.values()) {
            if ((jvm ? JVM_FIELDS : nativeCode ? NATIVE_FIELDS : OTHER_FIELDS).contains(f.key)) continue;
            JpmException e = JpmException.at(
                    reader.file(),
                    reader.line(f.keyStart),
                    "unknown field \"" + f.key + "\" in " + where
            );
            if (f.key.equals("dev"))
                throw e.withHint("only the JVM has compile-only dependencies; everything a " + t.key
                        + " program uses is in \"runtime\"");
            throw e.withHint("it has \"runtime\", " + (jvm ? "\"dev\", " : "")
                    + (nativeCode ? "\"test\", \"args\" and \"main\"" : "\"test\" and \"args\""));
        }
        List<Manifest.Dependency> deps = new ArrayList<>();
        for (Manifest.Scope s : Manifest.Scope.values()) {
            Jsonc.Node section = t.value.get(s.key);
            if (section == null) continue;
            if (!section.isObject())
                throw reader.err(section, where + "." + s.key + " must be an object of dependency to version");
            for (Jsonc.Member d : section.members.values()) {
                DepKey key;
                try {
                    key = DepKey.declared(d.key);
                } catch (JpmException e) {
                    throw JpmException.at(reader.file(), reader.line(d.keyStart), e.getMessage());
                }
                deps.add(reader.dependency(key, d, s, exclude).forTarget(t.key));
            }
        }
        return new KotlinTarget(
                t.key,
                reader.strings(t.value.get("args"), where + ".args"),
                deps,
                mainFunction(reader, t),
                line
        );
    }

    private static String mainFunction(ManifestReader reader, Jsonc.Member t) {
        Jsonc.Node main = t.value.get("main");
        if (main == null || !KotlinTarget.isNative(t.key)) return null;
        if (!(main.value instanceof String s) || !s.matches("[\\w$]+(\\.[\\w$]+)*"))
            throw reader.err(
                    main,
                    "kotlin.targets." + t.key + ".main must be the name of a function, such as \"com.example.main\""
            );
        return s;
    }

    public static void check(ManifestReader reader, Manifest m) {
        if (m.targets.isEmpty()) return;
        for (Manifest.Dependency d : m.dependencies) {
            if (d.target() == null
                    || m.dependencies.stream()
                            .noneMatch(o -> o.target() == null && o.key().equals(d.key()) && o.scope() == d.scope()))
                continue;
            throw twice(m, d);
        }
        List<KotlinTarget> others = m.otherTargets();
        if (others.isEmpty()) return;
        String names = String.join(" and ", others.stream().map(KotlinTarget::name).toList());
        if (Version.of(m.kotlin.version()).compareTo(FIRST_KOTLIN) < 0) {
            throw JpmException.at(
                    m.file,
                    others.getFirst().line(),
                    "the target " + names + " needs Kotlin 2.0.0 or later, not " + m.kotlin.version()
            );
        }
        if (m.isolated)
            throw reader.err(
                    m.root.get("isolated"),
                    "an isolated module can only be built for the JVM, not for " + names
            );
        if (!m.jvm()) {
            for (String field : ONLY_FOR_THE_JVM) {
                Jsonc.Member f = m.root.members.get(field);
                if (f == null) continue;
                throw JpmException.at(
                        m.file,
                        reader.line(f.keyStart),
                        "\"" + field + "\" is for the JVM, which is not one of the module's"
                                + " targets (" + names + ")"
                )
                        .withHint("remove it, or add \"jvm\": {} to kotlin.targets");
            }
        }
        for (Manifest.Dependency d : m.dependencies) {
            if (d.target() == null && d.scope() == Manifest.Scope.DEV) {
                throw JpmException.at(
                        m.file,
                        d.line(),
                        "\"dev\" dependencies are for the JVM only, but the module is built for " + names + " too"
                )
                        .withHint(
                                m.jvm()
                                        ? "move them to kotlin.targets.jvm.dev"
                                        : "move what the code uses to \"runtime\""
                        );
            }
        }
        for (KotlinTarget t : others) {
            for (Manifest.Dependency d : t.dependencies()) {
                if (m.dependencies.stream().anyMatch(
                        o -> o.target() == null && o.scope() == Manifest.Scope.RUNTIME && o.key().equals(d.key())
                ))
                    throw twice(m, d);
            }
            for (Manifest.Dependency d : m.dependencies(t.name())) {
                if (d.scope() != Manifest.Scope.RUNTIME && d.target() == null || d.key().isWorkspace()) continue;
                if (d.key().isMaven() && d.key().classifier() == null) continue;
                String what = d.key().isGit()
                        ? "a Git dependency"
                        : d.key().isMaven() ? "a jar with a classifier" : "a dependency";
                throw JpmException.at(
                        m.file,
                        d.line(),
                        d.key() + " is " + what + " only the JVM can use, but the module is built for " + t.name()
                                + " too"
                )
                        .withHint(m.jvm() ? "move it to kotlin.targets.jvm.runtime" : null);
            }
        }
    }

    private static JpmException twice(Manifest m, Manifest.Dependency d) {
        return JpmException.at(
                m.file,
                d.line(),
                d.key() + " is declared for every target and again in " + String.join(".", d.section())
        )
                .withHint("keep one of them");
    }
}
