package dev.jpm.build;

import dev.jpm.Project;
import dev.jpm.util.Fs;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Which configuration files a build reports as changed since the one before it.
 */
class ConfigRecordTest {
    @TempDir
    Path dir;

    @BeforeEach
    void project() {
        Fs.write(
                dir.resolve("project.jsonc"),
                "{ \"name\": \"shop\", \"version\": \"1.0.0\", \"workspace\": [\"core\"] }"
        );
        Fs.write(dir.resolve("core/project.jsonc"), "{ \"name\": \"core\" }");
    }

    private List<String> update(String... settings) {
        return ConfigRecord.update(Project.load(dir), List.of(settings));
    }

    @Test
    void reportsAChangeOnce() {
        assertEquals(List.of(), update(), "the first build");
        assertEquals(List.of(), update());
        Fs.write(dir.resolve("core/project.jsonc"), "{ \"name\": \"core\", \"javacArgs\": [\"-Xlint\"] }");
        assertEquals(List.of("core/project.jsonc"), update());
        assertEquals(List.of(), update());
    }

    @Test
    void ignoresCommentsWhitespaceAndTheSchema() {
        update();
        Fs.write(
                dir.resolve("core/project.jsonc"),
                "// the core\n{\n  \"$schema\": \"x\",\n  \"name\": \"core\", // its name\n}\n"
        );
        assertEquals(List.of(), update());
    }

    @Test
    void reportsNothingAfterAClean() {
        update();
        Fs.write(dir.resolve("core/project.jsonc"), "{ \"name\": \"core\", \"javacArgs\": [\"-Xlint\"] }");
        Fs.deleteTree(dir.resolve(".cache/build"));
        assertEquals(List.of(), update());
    }

    @Test
    void anUnreadableRecordCountsAsNone() {
        update();
        Fs.write(dir.resolve(".cache/build/.config.json"), "{ \"project.jsonc\": ");
        assertEquals(List.of(), update());
        assertEquals(List.of(), update());
    }

    @Test
    void comparesSettingsFilesInTheRootAndTheModules() {
        update();
        Fs.write(dir.resolve("gen.jsonc"), "{ \"a\": 1 }");
        assertEquals(List.of(), update("gen.jsonc", "gen.txt"), "an extension that has just started to ask for it");
        Fs.write(dir.resolve("gen.jsonc"), "{ \"a\": 1 } // same");
        assertEquals(List.of(), update("gen.jsonc", "gen.txt"));
        Fs.write(dir.resolve("gen.jsonc"), "{ \"a\": 2 }");
        Fs.write(dir.resolve("core/gen.txt"), "new");
        assertEquals(List.of("core/gen.txt", "gen.jsonc"), update("gen.jsonc", "gen.txt"));
        Fs.deleteTree(dir.resolve("gen.jsonc"));
        assertEquals(List.of("gen.jsonc"), update("gen.jsonc", "gen.txt"));
        Fs.write(dir.resolve("gen.jsonc"), "{ not json");
        assertEquals(List.of("gen.jsonc"), update("gen.jsonc", "gen.txt"));
    }
}
