package dev.jpm.e2e;

import dev.jpm.testing.TestRepo;
import dev.jpm.util.Fs;
import dev.jpm.util.Hash;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * The same sources and lockfile give byte-identical output, wherever and whenever they are built: in another
 * folder, time zone and language too.
 */
@Execution(ExecutionMode.CONCURRENT)
class ReproducibleBuildTest {
    @Test
    void twoBuildsAreByteIdentical(@TempDir Path tmp) throws Exception {
        Map<String, String> first = build(tmp.resolve("first"), "UTC", "en_US.UTF-8", "-Duser.language=en");
        Thread.sleep(2100);
        Map<String, String> second = build(
                tmp.resolve("somewhere/else/second"),
                "Pacific/Kiritimati",
                "de_DE.UTF-8",
                "-Duser.language=tr -Duser.country=TR -Duser.extensions=u-nu-arab"
        );
        assertFalse(first.isEmpty());
        assertEquals(first, second);
    }

    /**
     * The files in dist/ of two fixtures and of a module whose generated class is in a package made from its name.
     * {@code jvm} sets the locale of a jpm that runs on a JVM: Turkish writes a lower case I without its dot, and the
     * locale's number system other digits than 0 to 9.
     */
    private static Map<String, String> build(Path dir, String timeZone, String language, String jvm) {
        Map<String, String> out = new TreeMap<>();
        for (String fixture : new String[]{"workspace-demo", "bundle-demo", "generated"}) {
            Session s = new Session(dir.resolve(fixture))
                    .env("TZ", timeZone)
                    .env("LC_ALL", language)
                    .env("JAVA_TOOL_OPTIONS", jvm);
            if (fixture.equals("generated")) {
                Fs.write(
                        s.project.resolve("project.jsonc"),
                        "{ \"name\": \"demo-LIB\", \"version\": \"1.0.0\", \"java\": \"21\", \"define\": { \"N\": 1 } "
                                + "}"
                );
            } else {
                s.fixture(fixture);
            }
            new TestRepo(s.repo.root())
                    .artifact("org.example:money:1.0.0")
                    .javaClass(
                            "org.example.money.Money",
                            "package org.example.money; public final class Money { public static String format(long c) "
                                    + "{ return \"\" + c; } }"
                    )
                    .publish();
            new TestRepo(s.repo.root())
                    .artifact("org.apache.commons:commons-text:1.12.0")
                    .javaClass(
                            "org.apache.commons.text.WordUtils",
                            "package org.apache.commons.text; public final class WordUtils { public static String "
                                    + "capitalizeFully(String s) { return s; } }"
                    )
                    .publish();
            s.jpm("build", "--bundle");
            try (Stream<Path> files = Files.walk(s.project)) {
                for (Path f : files.filter(
                        p -> Files.isRegularFile(p) && p.toString().replace('\\', '/').contains("/dist/")
                )
                        .toList()) {
                    out.put(fixture + "/" + s.project.relativize(f), Hash.sha256(f));
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        return out;
    }
}
