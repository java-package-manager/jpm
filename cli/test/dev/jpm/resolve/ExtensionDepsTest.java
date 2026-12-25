package dev.jpm.resolve;

import dev.jpm.DepKey;
import dev.jpm.api.json.Jsonc;
import dev.jpm.util.JpmException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ext:<extension>/<name>: dependencies an extension provides, such as paperweight's Paper server; EndToEndTest has one that
 * provides them.
 */
class ExtensionDepsTest {
    @Test
    void keys() {
        DepKey k = DepKey.parse("ext:paperweight/server");
        assertTrue(k.isExtension());
        assertEquals("paperweight", k.group());
        assertEquals("server", k.artifact());
        assertEquals("ext:paperweight/server", k.toString());
        assertThrows(JpmException.class, () -> DepKey.parse("ext:paperweight/server/extra"));
        assertTrue(DepKey.parse("ext:artifact").isMaven(), "a Maven group named ext is still one");
    }

    @Test
    void missingExtensionsSayHowToInstallThem(@TempDir Path tmp) {
        System.setProperty("jpm.home", tmp.resolve("home").toString());
        JpmException e = assertThrows(
                JpmException.class,
                () -> ExtensionDeps.resolve(DepKey.parse("ext:nosuchextension/x"), "1.0")
        );
        assertTrue(
                e.getMessage().contains("provided by the extension nosuchextension, which is not installed"),
                e.getMessage()
        );
        assertTrue(e.hint().contains("jpm add -g"), e.hint());
    }

    @Test
    void answersAreChecked(@TempDir Path tmp) throws IOException {
        DepKey key = DepKey.parse("ext:x/y");
        assertThrows(JpmException.class, () -> ExtensionDeps.parse(key, "not json"));
        assertThrows(
                JpmException.class,
                () -> ExtensionDeps.parse(key, "{\"version\": \"1\", \"jars\": [" + q(tmp.resolve("nope.jar")) + "]}")
        );
        Path jar = Files.writeString(tmp.resolve("a.jar"), "x");
        assertThrows(JpmException.class, () -> ExtensionDeps.parse(
                key,
                "{\"version\": \"1\", \"jars\": [" + q(jar) + "]," + " \"dependencies\": { \"github:a/b\": \"1\" }}"
        ));
        assertEquals(List.of(jar), ExtensionDeps.parse(key, "{\"version\": \"1\", \"jars\": [" + q(jar) + "]}").jars());
    }

    private static String q(Path p) {
        return Jsonc.quote(p.toString());
    }
}
