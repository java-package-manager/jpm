package dev.jpm.util;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ReleasesTest {
    @Test
    void readsChecksums() {
        String sums = "AAA  jpm-linux-x64\nbbb  jpm-linux-arm64\nccc *jpm-windows-x64.exe\n";
        assertEquals("aaa", Releases.checksum(sums, "jpm-linux-x64"), "in lower case");
        assertEquals("ccc", Releases.checksum(sums, "jpm-windows-x64.exe"), "binary mode, as sha256sum -b writes it");
        assertNull(Releases.checksum(sums, "jpm-macos-x64"));
        assertNull(Releases.checksum(sums, "jpm-linux"), "the whole name");
    }

    @Test
    void readsWhatIsThereAndTellsWhatIsNot(@TempDir Path dir) {
        Fs.write(dir.resolve("SHA256SUMS"), "aaa  a\n");
        String base = dir.toUri().toString();
        assertEquals("aaa  a\n", Releases.readIfFound(base + "SHA256SUMS"));
        assertNull(Releases.readIfFound(base + "missing"));
        assertThrows(JpmException.class, () -> Releases.read(base + "missing"));
    }

    @Test
    void aDownloadIsCheckedAndDeletedWhenItDoesNotMatch(@TempDir Path dir) {
        Path release = dir.resolve("release");
        Fs.write(release.resolve("tool"), "tool\n");
        String base = release.toUri().toString().replaceAll("/$", "");
        String sha = Hash.sha256(release.resolve("tool"));
        Path target = dir.resolve("out/tool");
        Releases.downloadVerified(base, "tool", sha, target, "tool");
        assertEquals("tool\n", Fs.read(target));

        Path other = dir.resolve("out/other");
        Releases.ChecksumMismatch e = assertThrows(
                Releases.ChecksumMismatch.class,
                () -> Releases.downloadVerified(base, "tool", "0".repeat(64), other, "tool")
        );
        assertEquals("0".repeat(64), e.expected());
        assertEquals(sha, e.actual());
        assertTrue(e.getMessage().startsWith("Checksum mismatch for tool"), e.getMessage());
        assertFalse(Files.exists(other), "what did not match is deleted");
    }
}
