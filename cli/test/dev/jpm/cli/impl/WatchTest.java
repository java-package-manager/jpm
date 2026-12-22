package dev.jpm.cli.impl;

import dev.jpm.Project;
import dev.jpm.util.Fs;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

class WatchTest {
    @Test
    void temporaryFilesOfEditorsAndAtomicWritesAreNotChanges(@TempDir Path dir) {
        Fs.write(dir.resolve("project.jsonc"), "{ \"name\": \"hr\", \"version\": \"1.0.0\" }");
        Fs.write(dir.resolve("src/hr/App.java"), "package hr;\n");
        Project p = Project.find(dir);
        String files = Watch.snapshot(p, false), code = Watch.code(p.modules.getFirst());
        for (String name : new String[] {
            "App.java.tmp", "App.java~", ".App.java.swp", ".App.java.swx", ".#App.java", "#App.java#"
        })
            Fs.write(dir.resolve("src/hr").resolve(name), "x");
        assertEquals(files, Watch.snapshot(p, false));
        assertEquals(code, Watch.code(p.modules.getFirst()));
        Fs.write(dir.resolve("src/hr/app.properties"), "x");
        assertNotEquals(files, Watch.snapshot(p, false));
    }
}
