package dev.jpm.build;

import dev.jpm.Manifest;
import dev.jpm.util.JpmException;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * "define": values from the manifest and the environment, and the class generated from them.
 */
class DefinesTest {
    private static Manifest lib(String defines) {
        return Manifest.parse(Path.of("lib", "project.jsonc"), "{ \"name\": \"lib\", \"define\": " + defines + " }");
    }

    @Test
    void definesResolveAndType() {
        Manifest m = lib("{ \"URL\": { \"type\": \"string\", \"env\": \"URL\", \"default\": \"d\" },"
                + " \"N\": { \"type\": \"int\", \"env\": \"N\" }, \"F\": true }");
        List<Defines.Value> v = Defines.resolve(m, null, null, null, Map.of("N", "7"));
        assertEquals("d", v.getFirst().value());
        assertEquals(7, v.get(1).value());
        assertTrue((Boolean) v.get(2).value());
        String src = Defines.source("a.b.BuildConfig", v, "lib", "1.0");
        assertTrue(src.contains("public static final int N = 7;"));
        assertTrue(src.contains("package a.b;"));
        JpmException bad =
                assertThrows(JpmException.class, () -> Defines.resolve(m, null, null, null, Map.of("N", "x")));
        assertTrue(bad.getMessage().contains("must be an int"), bad.getMessage());
    }

    @Test
    void libraryDefinesMustBeProvided() {
        Manifest m = lib("{ \"API_URL\": { \"type\": \"string\" } }");
        Manifest consumer = Manifest.parse(Path.of("app", "project.jsonc"), "{ \"name\": \"app\" }");
        JpmException e =
                assertThrows(JpmException.class, () -> Defines.resolve(m, "github:u/lib", null, consumer, Map.of()));
        assertTrue(e.getMessage().contains("github:u/lib needs a value for define API_URL (string)"), e.getMessage());
        assertTrue(e.getMessage().contains("\"github:u/lib\": { \"API_URL\": \"...\" }"), e.getMessage());
        JpmException typed = assertThrows(
                JpmException.class,
                () -> Defines.resolve(m, "github:u/lib", Map.of("API_URL", new BigDecimal(3)), consumer, Map.of())
        );
        assertTrue(typed.getMessage().contains("must be a string"), typed.getMessage());
        assertEquals(
                "x",
                Defines.resolve(m, "github:u/lib", Map.of("API_URL", "x"), consumer, Map.of())
                        .getFirst()
                        .value()
        );
    }

    @Test
    void kotlinOnlyModulesGetTheirDefinesAsKotlin() {
        String src = Defines.kotlinSource(
                "app.Config",
                List.of(
                        new Defines.Value("GREETING", Manifest.DefineType.STRING, "hi $you \"x\""),
                        new Defines.Value("RETRIES", Manifest.DefineType.INT, 3)
                ),
                "app",
                "1.0.0"
        );
        assertEquals("""
                package app

                object Config {
                    const val NAME: String = "app"
                    const val VERSION: String = "1.0.0"
                    const val GREETING: String = "hi \\$you \\"x\\""
                    const val RETRIES: Int = 3
                }
                """, src);
    }
}
