package dev.jpm;

import dev.jpm.util.JpmException;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PinnedVersionTest {
    private static final Path FILE = Path.of("project.jsonc");

    @Test
    void theRootNamesAVersionOrARange() {
        assertEquals("0.20.0", Manifest.parse(FILE, "{ \"name\": \"app\", \"jpm\": \"0.20.0\" }").jpmVersion);
        assertEquals(
                "1.0.0-beta.2",
                Manifest.parse(FILE, "{ \"name\": \"app\", \"jpm\": \"1.0.0-beta.2\" }").jpmVersion
        );
        assertNull(Manifest.parse(FILE, "{ \"name\": \"app\" }").jpmVersion);
        for (String range : new String[]{"~0.37.0", ">=0.37.0", "[0.37,0.38)", "latest", "=0.37.0"})
            assertEquals(range, Manifest.parse(FILE, "{ \"name\": \"app\", \"jpm\": \"" + range + "\" }").jpmVersion);
        for (String bad : new String[]{"\"0.20\"", "\"main\"", "20"}) {
            JpmException e = assertThrows(
                    JpmException.class,
                    () -> Manifest.parse(FILE, "{ \"name\": \"app\", \"jpm\": " + bad + " }")
            );
            assertTrue(e.getMessage().contains("a released version"), e.getMessage());
        }
    }

    @Test
    void onlyVersionsThatKnowTheFieldCanBePinned() {
        assertFalse(Manifest.pinnable("0.19.0"));
        assertTrue(Manifest.pinnable(Manifest.FIRST_PINNABLE));
        assertTrue(Manifest.pinnable("1.2.3"));
        JpmException e = assertThrows(
                JpmException.class,
                () -> Manifest.parse(FILE, "{ \"name\": \"app\", \"jpm\": \"0.18.0\" }")
        );
        assertTrue(e.getMessage().contains("cannot be pinned"), e.getMessage());
    }

    @Test
    void aModuleDoesNotPin() {
        Manifest root = Manifest.parse(FILE, "{ \"name\": \"ws\", \"workspace\": [\"core\"] }");
        JpmException e = assertThrows(JpmException.class, () -> Manifest.parse(
                Path.of("core/project.jsonc"),
                "{ \"name\": \"core\", \"jpm\": \"0.20.0\" }",
                root
        ));
        assertTrue(e.getMessage().contains("workspace root"), e.getMessage());
    }
}
