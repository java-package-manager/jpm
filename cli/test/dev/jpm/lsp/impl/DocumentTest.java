package dev.jpm.lsp.impl;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class DocumentTest {
    private static Map<String, Object> range(int l1, int c1, int l2, int c2) {
        return Map.of("start", Map.of("line", l1, "character", c1), "end", Map.of("line", l2, "character", c2));
    }

    private static Document doc(String text) {
        return new Document("file:///p/a.txt", "text", 1, text);
    }

    @Test
    void appliesChangesInOrder() {
        Document d = doc("one\r\ntwo\nthree").changed(
                2,
                List.of(
                        Map.of("range", range(1, 0, 1, 3), "text", "2\n2\uD83D\uDE00b"),
                        Map.of("range", range(2, 1, 2, 3), "text", "")
                )
        );
        assertEquals("one\r\n2\n2b\nthree", d.text);
        assertEquals(2, d.version);
        assertEquals("all", d.changed(3, List.of(Map.of("text", "all"))).text);
    }

    @Test
    void positionsOutsideTheTextAreClamped() {
        Document d = doc("ab\r\ncd\r");
        assertEquals(2, d.offset(Map.of("p", Map.of("line", 0, "character", 99)), "p"));
        assertEquals(7, d.offset(Map.of("p", Map.of("line", 99, "character", 0)), "p"));
        assertEquals(Map.of("line", 1, "character", 1), d.position(5));
        assertEquals(Map.of("line", 2, "character", 0), d.position(7));
        assertThrows(Rpc.Failure.class, () -> d.offset(Map.of(), "p"));
    }
}
