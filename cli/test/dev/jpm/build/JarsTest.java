package dev.jpm.build;

import dev.jpm.util.Fs;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Jars are the same bytes in every time zone, and unpack into any folder.
 */
@Isolated
class JarsTest {
    @Test
    void jarsDoNotDependOnTheTimeZone(@TempDir Path tmp) throws Exception {
        Path classes = tmp.resolve("classes");
        Fs.write(classes.resolve("a/A.class"), "a");
        Fs.write(classes.resolve("META-INF/services/x.Y"), "a.A\n");
        TimeZone before = TimeZone.getDefault();
        try {
            for (String zone : List.of("UTC", "Pacific/Kiritimati", "America/Los_Angeles")) {
                TimeZone.setDefault(TimeZone.getTimeZone(zone));
                Path dir = tmp.resolve(zone.replace('/', '-'));
                Jars.write(dir.resolve("app.jar"), List.of(classes), Map.of("Main-Class", "a.A"));
                Jars.merge(dir.resolve("flat.jar"), List.of(dir.resolve("app.jar"), classes), Map.of());
                Jars.rewrite(dir.resolve("app.jar"), dir.resolve("rewritten.jar"), name -> false, classes);
            }
        } finally {
            TimeZone.setDefault(before);
        }
        for (String jar : List.of("app.jar", "flat.jar", "rewritten.jar")) {
            byte[] utc = Files.readAllBytes(tmp.resolve("UTC").resolve(jar));
            assertEquals(
                    -1,
                    Files.mismatch(tmp.resolve("UTC").resolve(jar), tmp.resolve("Pacific-Kiritimati").resolve(jar)),
                    jar
            );
            assertEquals(
                    -1,
                    Files.mismatch(tmp.resolve("UTC").resolve(jar), tmp.resolve("America-Los_Angeles").resolve(jar)),
                    jar
            );
            assertEquals(0x0041, (utc[12] & 0xff) | (utc[13] & 0xff) << 8, jar + ": 1980-02-01 as a DOS date");
        }
    }

    @Test
    void extractsZipsIntoUnnormalizedPaths(@TempDir Path dir) throws Exception {
        Path zip = dir.resolve("a.zip");
        try (var out = new ZipOutputStream(Files.newOutputStream(zip))) {
            out.putNextEntry(new ZipEntry("jdk/bin/x"));
            out.write(1);
            out.closeEntry();
        }
        Path target = dir.resolve("sub").resolve("..").resolve("out");
        Jars.extract(zip, target);
        assertTrue(Files.exists(dir.resolve("out/jdk/bin/x")));
    }
}
