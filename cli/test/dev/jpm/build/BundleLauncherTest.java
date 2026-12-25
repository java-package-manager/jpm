package dev.jpm.build;

import dev.jpm.build.impl.BundleLauncher;
import dev.jpm.toolchain.JavaSpec;
import dev.jpm.toolchain.Jdk;
import dev.jpm.toolchain.Toolchain;
import dev.jpm.util.Fs;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The launcher inside a bundle runs on every Java version a bundle can target.
 */
class BundleLauncherTest {
    @Test
    void bundleLauncherCompilesForJava8(@TempDir Path dir) {
        Jdk jdk = Toolchain.require(JavaSpec.any());
        Fs.write(dir.resolve("src/dev/jpm/bundle/Launcher.java"), BundleLauncher.LAUNCHER);
        assertTrue(Compiler.compile(new Compiler.Request(
                "launcher",
                jdk,
                8,
                List.of(dir.resolve("src")),
                List.of(),
                List.of(),
                dir.resolve("out"),
                dir.resolve("state.json"),
                List.of("-nowarn"),
                "k"
        )));
        for (String c : List.of("Launcher", "IsolatedLoader", "ContextLoader")) {
            assertTrue(Files.exists(dir.resolve("out/dev/jpm/bundle/" + c + ".class")), c);
        }
    }
}
