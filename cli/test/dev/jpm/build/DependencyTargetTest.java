package dev.jpm.build;

import dev.jpm.Manifest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;

class DependencyTargetTest {
    private static byte[] header(int release) {
        int major = release + 44;
        return new byte[]{(byte) 0xCA, (byte) 0xFE, (byte) 0xBA, (byte) 0xBE, 0, 0, (byte) (major >> 8), (byte) major};
    }

    private static void put(ZipOutputStream z, String name, byte[] bytes) throws IOException {
        z.putNextEntry(new ZipEntry(name));
        z.write(bytes);
        z.closeEntry();
    }

    @Test
    void highestReleaseOfTheBaseClasses(@TempDir Path dir) throws IOException {
        Path jar = dir.resolve("lib.jar");
        try (OutputStream out = Files.newOutputStream(jar); ZipOutputStream z = new ZipOutputStream(out)) {
            put(z, "a/A.class", header(8));
            put(z, "a/B.class", header(11));
            put(z, "module-info.class", header(17));
            put(z, "META-INF/versions/21/a/A.class", header(21));
            put(z, "a/readme.txt", "text".getBytes());
        }
        assertEquals(11, Builder.highestRelease(jar));
    }

    @Test
    void noClassesNeedNoRelease(@TempDir Path dir) throws IOException {
        Path jar = dir.resolve("empty.jar");
        try (OutputStream out = Files.newOutputStream(jar); ZipOutputStream z = new ZipOutputStream(out)) {
            put(z, "a/readme.txt", "text".getBytes());
        }
        assertEquals(0, Builder.highestRelease(jar));
    }

    @Test
    void extensionsBuildWithTheirOwnJava() {
        Manifest consumer =
                Manifest.parse(Path.of("project.jsonc"), "{ \"name\": \"app\", \"version\": \"1\", \"java\": \"25\" }");
        Manifest extension = Manifest.parse(
                Path.of("project.jsonc"),
                "{ \"name\": \"ext\", \"version\": \"1\", \"java\": \"21\", \"extension\": { \"id\": \"me/ext\" } }"
        );
        Manifest anyJava = Manifest.parse(
                Path.of("project.jsonc"),
                "{ \"name\": \"ext\", \"version\": \"1\", \"extension\": { \"id\": \"me/ext\" } }"
        );
        Manifest library =
                Manifest.parse(Path.of("project.jsonc"), "{ \"name\": \"lib\", \"version\": \"1\", \"java\": \"21\" }");
        assertEquals(extension, Builder.buildJdkManifest(extension, consumer));
        assertEquals(consumer, Builder.buildJdkManifest(anyJava, consumer));
        assertEquals(consumer, Builder.buildJdkManifest(library, consumer));
    }
}
