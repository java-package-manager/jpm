package dev.jpm.maven;

import dev.jpm.Manifest.KotlinTarget;
import dev.jpm.api.json.Jsonc;
import dev.jpm.util.Fs;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * What a Kotlin Multiplatform library is for one target other than the JVM, from its Gradle Module Metadata (the .module
 * file next to its POM), the only place that says so: the POM of such a library describes its JVM variant.
 *
 * @param klib         whether the library's own files have a klib for the target; false when another library is the
 *                     variant (kotlin-stdlib is kotlin-stdlib-js for JavaScript), which is then the only dependency, and
 *                     when a variant without files fits every target (kotlin-stdlib-common)
 * @param classifiers  the classifiers of its other {@code .klib} files: the bindings to C libraries that Kotlin/Native code
 *                     has, such as {@code cinterop-network}
 * @param dependencies what the variant needs
 */
public record KotlinVariant(boolean klib, List<String> classifiers, List<Dep> dependencies) {
    private static final String PLATFORM = "org.jetbrains.kotlin.platform.type";
    private static final String WASM = "org.jetbrains.kotlin.wasm.target";
    private static final String NATIVE = "org.jetbrains.kotlin.native.target";
    private static final String JS_COMPILER = "org.jetbrains.kotlin.js.compiler";
    private static final List<String> USAGES = List.of("kotlin-runtime", "kotlin-api");

    /**
     * A dependency of a variant.
     *
     * @param key        {@code group:artifact}
     * @param version    the version or range it asks for, or null when it names none
     * @param exclusions what it leaves out of the dependency, as {@code group:artifact}
     */
    public record Dep(String key, String version, Set<String> exclusions) {
    }

    /**
     * Reads a .module file.
     *
     * @param id     the library's {@code group:artifact}
     * @param target the Kotlin target, such as {@code js}
     * @return null when the file cannot be read or the library has no variant for the target
     */
    public static KotlinVariant read(Path file, String id, String target) {
        Object parsed;
        try {
            parsed = Jsonc.parse(Fs.read(file));
        } catch (RuntimeException e) {
            return null;
        }
        if (!(parsed instanceof Map<?, ?> root) || !(root.get("variants") instanceof List<?> variants)) return null;
        for (String usage : USAGES) {
            for (Object v : variants) {
                if (v instanceof Map<?, ?> variant && fits(variant, id, target, usage)) return of(variant, id);
            }
        }
        for (Object v : variants)
            if (v instanceof Map<?, ?> variant && fitsEveryTarget(variant)) return of(variant, id);
        return null;
    }

    /**
     * The name of the variant that a library has for a target; null when it has none.
     */
    static String name(Map<?, ?> root, String id, String target) {
        List<String> usages = target.equals(KotlinTarget.JVM) ? List.of("java-runtime", "java-api") : USAGES;
        for (String usage : usages)
            for (Map<?, ?> variant : maps(root.get("variants")))
                if (fits(variant, id, target, usage)) return text(variant.get("name"));
        return null;
    }

    /**
     * Whether a library holds only declarations for shared sources, which the target's own library repeats: it has nothing
     * to compile or link with. Kotlin published such libraries, without metadata, before 1.9.20; old libraries still name them.
     */
    public static boolean onlyShared(String id) {
        return id.startsWith("org.jetbrains.kotlin:") && id.endsWith("-common");
    }

    private static boolean fitsEveryTarget(Map<?, ?> variant) {
        return variant.get("attributes") instanceof Map<?, ?> attrs
                && "library".equals(attrs.get("org.gradle.category"))
                && !attrs.containsKey(PLATFORM)
                && !attrs.containsKey("org.gradle.usage")
                && maps(variant.get("files")).isEmpty();
    }

    private static boolean fits(Map<?, ?> variant, String id, String target, String usage) {
        if (!(variant.get("attributes") instanceof Map<?, ?> attrs)) return false;
        Object category = attrs.get("org.gradle.category"), compiler = attrs.get(JS_COMPILER);
        if (category != null && !"library".equals(category)) return false;
        if (!platform(attrs, target) || !usage.equals(attrs.get("org.gradle.usage"))) return false;
        if (compiler != null && !"ir".equals(compiler)) return false;
        if (!(variant.get("capabilities") instanceof List<?> caps) || caps.isEmpty()) return true;
        return caps.stream().anyMatch(c -> c instanceof Map<?, ?> m && id.equals(m.get("group") + ":" + m.get("name")));
    }

    private static boolean platform(Map<?, ?> attrs, String target) {
        Object platform = attrs.get(PLATFORM);
        if (KotlinTarget.isNative(target)) {
            Object of = attrs.get(NATIVE);
            return "native".equals(platform) && (of == null || KotlinTarget.konan(target).equals(of));
        }
        return switch (target) {
            case KotlinTarget.WASM_JS -> "wasm".equals(platform) && "js".equals(attrs.get(WASM));
            case KotlinTarget.WASM_WASI -> "wasm".equals(platform) && "wasi".equals(attrs.get(WASM));
            default -> target.equals(platform);
        };
    }

    private static KotlinVariant of(Map<?, ?> variant, String id) {
        if (variant.get("available-at") instanceof Map<?, ?> at) {
            return new KotlinVariant(
                    false,
                    List.of(),
                    List.of(new Dep(at.get("group") + ":" + at.get("module"), text(at.get("version")), Set.of()))
            );
        }
        Map<String, String> constraints = new HashMap<>();
        for (Map<?, ?> c : maps(variant.get("dependencyConstraints"))) constraints.put(key(c), version(c));
        List<Dep> deps = new ArrayList<>();
        for (Map<?, ?> d : maps(variant.get("dependencies"))) {
            if (d.get("attributes") instanceof Map<?, ?> attrs
                    && attrs.get("org.gradle.category") instanceof String category
                    && category.endsWith("platform"))
                continue;
            Set<String> exclusions = new TreeSet<>();
            for (Map<?, ?> e : maps(d.get("excludes"))) exclusions.add(key(e));
            String version = version(d);
            deps.add(new Dep(key(d), version != null ? version : constraints.get(key(d)), exclusions));
        }
        String artifact = id.substring(id.indexOf(':') + 1);
        List<String> files = maps(variant.get("files"))
                .stream()
                .map(f -> String.valueOf(f.get("url")))
                .filter(f -> f.endsWith(".klib"))
                .toList();
        List<String> classifiers = files.stream()
                .filter(f -> f.contains("-cinterop-") && f.startsWith(artifact + "-"))
                .map(f -> f.substring(f.indexOf("cinterop-", artifact.length()), f.length() - ".klib".length()))
                .toList();
        return new KotlinVariant(files.size() > classifiers.size(), classifiers, deps);
    }

    private static List<Map<?, ?>> maps(Object list) {
        List<Map<?, ?>> out = new ArrayList<>();
        if (list instanceof List<?> l)
            for (Object o : l)
                if (o instanceof Map<?, ?> m) out.add(m);
        return out;
    }

    private static String key(Map<?, ?> m) {
        return m.get("group") + ":" + m.get("module");
    }

    private static String version(Map<?, ?> dependency) {
        if (!(dependency.get("version") instanceof Map<?, ?> v)) return null;
        for (String kind : List.of("strictly", "requires", "prefers"))
            if (text(v.get(kind)) != null) return text(v.get(kind));
        return null;
    }

    private static String text(Object o) {
        return o instanceof String s && !s.isBlank() ? s : null;
    }
}
