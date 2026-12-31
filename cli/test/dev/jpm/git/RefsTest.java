package dev.jpm.git;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RefsTest {
    @Test
    void whatGitLists() {
        Refs refs = Refs.of("""
                ref: refs/heads/dev\tHEAD
                aaaa111\tHEAD
                aaaa111\trefs/heads/dev
                bbbb222\trefs/heads/feature/x
                cccc333\trefs/tags/1.0.0
                dddd444\trefs/tags/1.0.0^{}
                aaaa111\trefs/tags/1.1.0
                eeee555\trefs/pull/1/head
                """, Instant.now(), true);
        assertEquals("dev", refs.head());
        assertEquals(Map.of("dev", "aaaa111", "feature/x", "bbbb222"), refs.branches());
        assertEquals(Map.of("1.0.0", "dddd444", "1.1.0", "aaaa111"), refs.tags());
        assertTrue(refs.leadTo("dddd444"));
        assertFalse(refs.leadTo("cccc333") || refs.leadTo("eeee555"));
        assertEquals(List.of("aaaa111"), refs.startingWith("aaaa"));
    }

    @Test
    void anEmptyRepository() {
        Refs refs = Refs.of("", Instant.now(), true);
        assertNull(refs.head());
        assertTrue(refs.tags().isEmpty() && refs.branches().isEmpty());
    }
}
