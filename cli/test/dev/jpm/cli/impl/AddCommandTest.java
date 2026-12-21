package dev.jpm.cli.impl;

import dev.jpm.Manifest;
import dev.jpm.util.JpmException;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AddCommandTest {
    @Test
    void addsRepositoriesOnce() {
        String src = "{\n  // keep me\n  \"name\": \"x\",\n  \"repositories\": [\"https://repo.a.dev/releases\"]\n}\n";
        Manifest m = Manifest.parse(Path.of("project.jsonc"), src);
        String out = AddCommand.withRepositories(src, m, List.of("https://repo.a.dev/releases/", "https://repo.b.dev"));
        Manifest after = Manifest.parse(Path.of("project.jsonc"), out);
        assertEquals(List.of("https://repo.a.dev/releases", "https://repo.b.dev"), after.repositories);
        assertTrue(out.contains("// keep me"));
        assertEquals(out, AddCommand.withRepositories(out, after, List.of("https://repo.b.dev/")));
        assertThrows(JpmException.class, () -> AddCommand.withRepositories(src, m, List.of("repo.c.dev")));
    }
}
