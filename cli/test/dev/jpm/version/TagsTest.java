package dev.jpm.version;

import dev.jpm.DepKey;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class TagsTest {
    @Test
    void tagVersions() {
        DepKey api = DepKey.parse("github:u/r/api");
        DepKey plain = DepKey.parse("github:u/r");
        List<String> lockstep = List.of("v1.0.0", "v1.1.0", "nightly");
        assertEquals("1.1.0", Tags.version(api.module(), "v1.1.0", lockstep));
        assertNull(Tags.version(plain.module(), "nightly", lockstep));
        List<String> prefixed = List.of("api/v1.2.0", "impl/v0.3.0", "v9.0.0");
        assertEquals("1.2.0", Tags.version(api.module(), "api/v1.2.0", prefixed));
        assertNull(Tags.version(api.module(), "v9.0.0", prefixed));
        assertNull(Tags.version(api.module(), "impl/v0.3.0", prefixed));
    }
}
