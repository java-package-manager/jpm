package dev.jpm.api.model;

import dev.jpm.api.client.Results;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ExtensionTest {
    @Test
    void theConstructorsOfOlderProtocolsStay() {
        Extension e = new Extension("me/x", "github:me/x", "1.0.0", "global", null, List.of(), List.of(), List.of());
        assertNull(e.settings());
        assertNull(new Extension.Option("--fix", null, false, null).shortName());
    }

    @Test
    void readsTheSettings() {
        Map<String, Object> answer = Map.of(
                "id",
                "me/x",
                "key",
                "github:me/x",
                "source",
                "project",
                "settings",
                Map.of("file", "x.jsonc", "schema", "/home/me/.jpm/git-src/x/x.schema.json")
        );
        Extension.Settings s = Results.extension(answer).settings();
        assertEquals(new Extension.Settings("x.jsonc", "/home/me/.jpm/git-src/x/x.schema.json"), s);
        assertFalse(s.schemaIsUrl());
        assertTrue(new Extension.Settings("x.jsonc", "https://example.com/x.json").schemaIsUrl());
        assertNull(
                Results.extension(Map.of("id", "me/x", "key", "github:me/x", "source", "project")).settings(),
                "a jpm on protocol 1.4 sends no settings"
        );
    }
}
