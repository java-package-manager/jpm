package dev.jpm.testing;

import dev.jpm.maven.MavenRepo;
import dev.jpm.util.Fs;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JpmHomeTest {
    @Test
    void everyTestHasItsOwnEmptyHome() throws Exception {
        assertNotEquals(JpmHome.outerRepository().getParent(), Fs.home());
        try (var files = Files.list(Fs.home())) {
            assertTrue(files.findAny().isEmpty(), Fs.home().toString());
        }
    }

    @Test
    void mavenCentralIsAnEmptyDirectory() throws Exception {
        String central = new MavenRepo(List.of()).repositories().getFirst();
        assertTrue(central.startsWith("file:"), central);
        Path dir = Path.of(URI.create(central));
        try (var files = Files.list(dir)) {
            assertTrue(files.findAny().isEmpty(), central);
        }
    }
}
