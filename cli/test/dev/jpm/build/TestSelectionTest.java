package dev.jpm.build;

import dev.jpm.util.JpmException;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class TestSelectionTest {
    private static final Path CLASSES = Path.of("classes");

    @Test
    void classesAndMethodsAreSelectedByName() {
        assertEquals(
                List.of("--select-class=shop.CartTest", "--select-method=shop.CartTest#adds()"),
                TestRunner.selectors(List.of("shop.CartTest", "shop.CartTest#adds()"), CLASSES)
        );
    }

    @Test
    void aClassNextToAPatternIsAPatternToo() {
        assertEquals(
                List.of(
                        "--scan-class-path=classes",
                        "--include-classname=shop\\.CartTest",
                        "--include-classname=api\\..*"
                ),
                TestRunner.selectors(List.of("shop.CartTest", "api.*"), CLASSES)
        );
    }

    @Test
    void aMethodNextToAPatternIsRefused() {
        assertThrows(JpmException.class, () -> TestRunner.selectors(List.of("shop.CartTest#adds()", "api.*"), CLASSES));
    }
}
