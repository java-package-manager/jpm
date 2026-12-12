package dev.jpm.maven;

import dev.jpm.testing.TestRepo;
import dev.jpm.util.Fs;
import dev.jpm.util.JpmException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The cache is shared by every project, but a project uses a cached file only when one of its own repositories serves
 * it, as on a machine where nothing is cached.
 */
class CacheOriginTest {
    @TempDir
    Path tmp;

    @Test
    void aFileAnotherProjectDownloadedIsNotUsedWithoutItsRepository() {
        TestRepo other = new TestRepo(tmp.resolve("other")).publish("g:lib:1.0");
        TestRepo mine = new TestRepo(tmp.resolve("mine"));
        assertNotNull(new MavenRepo(List.of(other.uri()), true).fetch("g", "lib", "1.0", null, "jar"));

        MavenRepo without = new MavenRepo(List.of(mine.uri()), true);
        assertNull(without.fetch("g", "lib", "1.0", null, "jar"));
        JpmException e = assertThrows(JpmException.class, () -> without.require("g", "lib", "1.0", null, "jar"));
        assertTrue(e.getMessage().startsWith("Could not find g:lib:1.0"), e.getMessage());
        assertNull(without.servedBy("g", "lib", "1.0", null, "jar"));
    }

    @Test
    void theFirstRepositoryThatServesTheFileIsAskedAndRemembered() {
        TestRepo other = new TestRepo(tmp.resolve("other")).publish("g:lib:1.0");
        TestRepo first = new TestRepo(tmp.resolve("first"));
        TestRepo second = new TestRepo(tmp.resolve("second")).publish("g:lib:1.0");
        assertNotNull(new MavenRepo(List.of(other.uri()), true).fetch("g", "lib", "1.0", null, "jar"));

        MavenRepo repo = new MavenRepo(List.of(first.uri(), second.uri()), true);
        assertNotNull(repo.fetch("g", "lib", "1.0", null, "jar"));
        assertEquals(second.uri(), repo.servedBy("g", "lib", "1.0", null, "jar"));
        Path from = repo.local("g", "lib", "1.0", null, "jar").resolveSibling("lib-1.0.jar.from");
        assertEquals(other.uri() + "\n" + second.uri() + "\n-" + first.uri() + "\n", Fs.read(from));
    }

    @Test
    void aRepositoryThatAnsweredBeforeTheOneThatServedADownloadIsNotAskedAgain() {
        TestRepo first = new TestRepo(tmp.resolve("first"));
        TestRepo second = new TestRepo(tmp.resolve("second")).publish("g:lib:1.0");
        MavenRepo repo = new MavenRepo(List.of(first.uri(), second.uri()), true);
        assertNotNull(repo.fetch("g", "lib", "1.0", null, "jar"));
        Path from = repo.local("g", "lib", "1.0", null, "jar").resolveSibling("lib-1.0.jar.from");
        assertEquals(second.uri() + "\n-" + first.uri() + "\n", Fs.read(from));
    }

    @Test
    void aFileCachedWithoutItsOriginGetsOne() throws Exception {
        TestRepo central = new TestRepo(tmp.resolve("central")).publish("g:lib:1.0");
        TestRepo extra = new TestRepo(tmp.resolve("extra"));
        MavenRepo repo = new MavenRepo(List.of(central.uri(), extra.uri()), true);
        Path jar = repo.local("g", "lib", "1.0", null, "jar");
        Files.createDirectories(jar.getParent());
        Files.copy(central.root().resolve("g/lib/1.0/lib-1.0.jar"), jar);
        assertNull(repo.servedBy("g", "lib", "1.0", null, "jar"));

        assertNotNull(repo.fetch("g", "lib", "1.0", null, "jar"));
        assertEquals(central.uri(), repo.servedBy("g", "lib", "1.0", null, "jar"));
    }

    @Test
    void listedVersionsAreKeptPerRepository() {
        TestRepo central = new TestRepo(tmp.resolve("central"));
        TestRepo one = new TestRepo(tmp.resolve("one")).publish("g:lib:1.0");
        TestRepo two = new TestRepo(tmp.resolve("two")).publish("g:lib:2.0");
        assertEquals("[1.0]", new MavenRepo(List.of(central.uri(), one.uri()), true).versions("g", "lib").toString());
        assertEquals("[2.0]", new MavenRepo(List.of(central.uri(), two.uri()), true).versions("g", "lib").toString());
    }
}
