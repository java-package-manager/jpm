package dev.jpm.build;

import dev.jpm.Manifest;
import dev.jpm.build.impl.Minifier;
import dev.jpm.util.Fs;
import dev.jpm.util.JpmException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.ToolProvider;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MinifyTest {
    private static Map<String, byte[]> compile(Path dir, Map<String, String> sources) throws IOException {
        Path src = dir.resolve("src"), out = dir.resolve("classes");
        List<String> args = new ArrayList<>(List.of("-d", out.toString()));
        for (Map.Entry<String, String> e : sources.entrySet()) {
            Path f = src.resolve(e.getKey().replace('.', '/') + ".java");
            Fs.write(f, e.getValue());
            args.add(f.toString());
        }
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, args.toArray(String[]::new)));
        Map<String, byte[]> entries = new TreeMap<>();
        for (Path f : Fs.files(out, null)) entries.put(Fs.slash(out.relativize(f)), Files.readAllBytes(f));
        return entries;
    }

    @Test
    void keepsWhatIsReachedAndDropsTheRest(@TempDir Path dir) throws IOException {
        Map<String, byte[]> entries = compile(
                dir,
                Map.of(
                        "app.Main",
                        "package app; public class Main { public static void main(String[] a) { lib.A.run(); } }",
                        "lib.A",
                        "package lib; public class A { static B<C> b; public static void run() { "
                                + "java.util.ServiceLoader.load(Spi.class); } }",
                        "lib.B",
                        "package lib; public class B<T> {}",
                        "lib.C",
                        "package lib; public class C {}",
                        "lib.Spi",
                        "package lib; public interface Spi {}",
                        "lib.SpiImpl",
                        "package lib; public class SpiImpl implements Spi {}",
                        "lib.Other",
                        "package lib; public interface Other {}",
                        "lib.OtherImpl",
                        "package lib; public class OtherImpl implements Other {}",
                        "lib.Unused",
                        "package lib; public class Unused { Helper h; }",
                        "lib.Helper",
                        "package lib; public class Helper {}"
                )
        );
        entries.put("META-INF/services/lib.Spi", "lib.SpiImpl\n".getBytes(StandardCharsets.UTF_8));
        entries.put("META-INF/services/lib.Other", "lib.OtherImpl\n".getBytes(StandardCharsets.UTF_8));
        entries.put("lib/data.txt", "kept".getBytes(StandardCharsets.UTF_8));
        Map<String, Integer> origins = new HashMap<>();
        for (String name : entries.keySet()) origins.put(name, name.startsWith("app/") ? 0 : 1);
        Minifier minifier = new Minifier((index, cls) -> index > 0, List.of());
        minifier.apply(entries, origins, Map.of());
        assertEquals(
                List.of(
                        "META-INF/services/lib.Spi",
                        "app/Main.class",
                        "lib/A.class",
                        "lib/B.class",
                        "lib/C.class",
                        "lib/Spi.class",
                        "lib/SpiImpl.class",
                        "lib/data.txt"
                ),
                List.copyOf(entries.keySet())
        );
        assertEquals(4, minifier.removed());
    }

    @Test
    void rootsAndJdkServicesAreKept(@TempDir Path dir) throws IOException {
        Map<String, byte[]> entries = compile(
                dir,
                Map.of(
                        "lib.Entry",
                        "package lib; public class Entry {}",
                        "lib.Driver",
                        "package lib; public abstract class Driver implements java.sql.Driver {}"
                )
        );
        entries.put("META-INF/services/java.sql.Driver", "lib.Driver\n".getBytes(StandardCharsets.UTF_8));
        Map<String, Integer> origins = new HashMap<>();
        for (String name : entries.keySet()) origins.put(name, 1);
        new Minifier((index, cls) -> true, List.of("lib.Entry")).apply(entries, origins, Map.of());
        assertTrue(entries.containsKey("lib/Entry.class"));
        assertTrue(entries.containsKey("lib/Driver.class"));
    }

    @Test
    void includeAndExcludeRules() {
        Manifest.Minify all = new Manifest.Minify(List.of(), List.of());
        assertTrue(Builder.minifiable(all, "org.example:lib", "org/example/lib/A"));
        assertFalse(Builder.minifiable(all, "workspace:api", "org/example/api/A"));
        Manifest.Minify include = new Manifest.Minify(List.of("org.example:lib", "com.other"), List.of());
        assertTrue(Builder.minifiable(include, "org.example:lib", "x/A"));
        assertTrue(Builder.minifiable(include, "org.example:x", "com/other/deep/A"));
        assertFalse(Builder.minifiable(include, "org.example:x", "com/otherwise/A"));
        Manifest.Minify exclude = new Manifest.Minify(List.of("org.example:x"), List.of("org.example:*", "com.kept"));
        assertTrue(exclude.includeIgnored());
        assertFalse(Builder.minifiable(exclude, "org.example:lib", "x/A"));
        assertFalse(Builder.minifiable(exclude, "net.x:y", "com/kept/A"));
        assertTrue(Builder.minifiable(exclude, "net.x:y", "net/x/A"));
    }

    @Test
    void manifestField() {
        assertNull(parse("false").minify);
        assertNull(parse(null).minify);
        assertEquals(new Manifest.Minify(List.of(), List.of()), parse("true").minify);
        assertEquals(
                new Manifest.Minify(List.of("a.b"), List.of("g:a")),
                parse("{ \"include\": [\"a.b\"], \"exclude\": [\"g:a\"] }").minify
        );
        assertThrows(JpmException.class, () -> parse("{ \"keep\": [] }"));
        assertThrows(JpmException.class, () -> parse("{ \"include\": [\"not a package\"] }"));
        assertThrows(JpmException.class, () -> parse("\"yes\""));
    }

    private static Manifest parse(String minify) {
        return Manifest.parse(
                Path.of("project.jsonc"),
                "{ \"name\": \"a\"" + (minify == null ? "" : ", \"minify\": " + minify) + " }"
        );
    }
}
