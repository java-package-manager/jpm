package dev.jpm.maven;

import dev.jpm.api.json.Jsonc;
import dev.jpm.util.Fs;
import dev.jpm.util.Hash;
import dev.jpm.util.JpmException;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * What a Kotlin Multiplatform library has for sources that several targets share: a jar with one folder of declarations
 * for each of its source sets, and which of them each target has.
 *
 * @param jar        the library's metadata jar
 * @param sourceSets the names of the source sets behind each variant, such as {@code linuxX64ApiElements}
 * @param variants   the variant of each Kotlin target the library is for
 */
public record KotlinShared(Path jar, Map<String, Set<String>> sourceSets, Map<String, String> variants) {
    private static final String STRUCTURE = "META-INF/kotlin-project-structure-metadata.json";
    private static final String PUBLISHED = "-published";

    /**
     * Reads a library's metadata, downloading its jar when needed.
     *
     * @param id      the library's {@code group:artifact}
     * @param targets the Kotlin targets to look up
     * @return null when the library has none: it is not multiplatform, or it is the part of one for a single target
     */
    public static KotlinShared read(MavenRepo repo, String id, String version, Collection<String> targets) {
        String[] ga = id.split(":");
        if (ga.length != 2) return null;
        Path module = repo.fetch(ga[0], ga[1], version, null, "module");
        if (module == null || !(parse(Fs.read(module)) instanceof Map<?, ?> root)) return null;
        Map<?, ?> file = metadataFile(root);
        if (file == null) return null;
        Path jar = repo.fetch(ga[0], ga[1], version, classifier(file, ga[1] + "-" + version), "jar");
        if (jar == null) return null;
        if (file.get("sha256") instanceof String sent && !sent.equalsIgnoreCase(Hash.sha256(jar)))
            throw new JpmException(jar + " is not the file that " + module.getFileName() + " describes (SHA-256)");
        Map<String, String> variants = new HashMap<>();
        for (String target : targets) {
            String name = KotlinVariant.name(root, id, target);
            if (name != null) variants.put(target, name.replace(PUBLISHED, ""));
        }
        return new KotlinShared(jar, structure(jar), variants);
    }

    /**
     * The source sets that code shared by some targets can use: those that all of them have.
     */
    public Set<String> visible(Collection<String> targets) {
        Set<String> out = null;
        for (String target : targets) {
            Set<String> has = sourceSets.getOrDefault(String.valueOf(variants.get(target)), Set.of());
            if (out == null) out = new LinkedHashSet<>(has);
            else out.retainAll(has);
        }
        return out == null ? Set.of() : out;
    }

    private static Map<?, ?> metadataFile(Map<?, ?> root) {
        if (!(root.get("variants") instanceof List<?> variants)) return null;
        for (Object v : variants) {
            if (v instanceof Map<?, ?> variant
                    && variant.get("attributes") instanceof Map<?, ?> attrs
                    && "kotlin-metadata".equals(attrs.get("org.gradle.usage"))
                    && variant.get("files") instanceof List<?> files
                    && !files.isEmpty()
                    && files.getFirst() instanceof Map<?, ?> file)
                return file;
        }
        return null;
    }

    private static String classifier(Map<?, ?> file, String base) {
        String url = String.valueOf(file.get("url"));
        return url.startsWith(base + "-") && url.endsWith(".jar")
                ? url.substring(base.length() + 1, url.length() - ".jar".length())
                : null;
    }

    private static Map<String, Set<String>> structure(Path jar) {
        Map<String, Set<String>> out = new TreeMap<>();
        String text;
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            ZipEntry entry = zip.getEntry(STRUCTURE);
            if (entry == null) return out;
            try (InputStream in = zip.getInputStream(entry)) {
                text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
        } catch (IOException e) {
            throw JpmException.archive("Could not read", jar, e);
        }
        if (!(parse(text) instanceof Map<?, ?> root)
                || !(root.get("projectStructure") instanceof Map<?, ?> structure)
                || !(structure.get("variants") instanceof List<?> variants))
            return out;
        for (Object v : variants) {
            if (!(v instanceof Map<?, ?> variant) || !(variant.get("sourceSet") instanceof List<?> names)) continue;
            Set<String> sets = new LinkedHashSet<>();
            for (Object name : names) sets.add(String.valueOf(name));
            out.put(String.valueOf(variant.get("name")), sets);
        }
        return out;
    }

    private static Object parse(String json) {
        try {
            return Jsonc.parse(json);
        } catch (RuntimeException e) {
            return null;
        }
    }
}
