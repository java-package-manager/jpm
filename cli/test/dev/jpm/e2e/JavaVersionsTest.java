package dev.jpm.e2e;

import dev.jpm.util.Fs;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.jar.JarFile;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Builds and runs a plain project and a module project for every supported target (docs/java-versions.md)
 * with every JDK at hand: the one running the tests, or the JDK homes in {@code JPM_TEST_JDKS} (separated
 * like PATH), as the CI matrix passes them.
 */
@Execution(ExecutionMode.CONCURRENT)
@DisabledOnOs(
        value = OS.WINDOWS,
        disabledReason = "the fixtures run through sh-free jpm start, but CI covers this on Linux"
)
class JavaVersionsTest {
    static final List<Integer> TARGETS = List.of(8, 11, 17, 21, 25, 27);

    @ParameterizedTest(name = "{1} on JDK {2} for target {3}")
    @MethodSource("builds")
    void everyTargetWithEveryJdk(Path home, String fixture, int jdk, int target, @TempDir Path tmp) {
        Session s = new Session(tmp).fixture(fixture).env("JAVA_HOME", home.toString());
        String manifest = Fs.read(s.project.resolve("project.jsonc"));
        Fs.write(
                s.project.resolve("project.jsonc"),
                manifest.replace(
                        "\"version\": \"1.0.0\"",
                        "\"version\": \"1.0.0\", \"java\": \"" + jdk + "\", \"target\": \"" + target + "\""
                )
        );
        boolean module = fixture.equals("java-module");
        String build = s.jpm("build");
        if (module && target < 9) {
            assertTrue(
                    build.contains("modules need target 9 or newer"),
                    "expected the error for modules on 8, got\n" + build
            );
            return;
        }
        Path jar = s.project.resolve("dist/" + (module ? "module-app" : "plain") + "-1.0.0.jar");
        assertTrue(Files.exists(jar), "build failed\n" + build);
        assertEquals(
                44 + target,
                classVersion(jar, module ? "demo/mod/Main.class" : "plain/Main.class"),
                "class file version"
        );
        String run = s.jpm("start");
        assertTrue(run.contains(module ? "module demo.mod" : "plain ok"), "jpm start printed\n" + run);
    }

    static Stream<Arguments> builds() {
        List<Arguments> out = new ArrayList<>();
        for (Path home : jdks()) {
            int jdk = major(home);
            for (int target : TARGETS) {
                if (target > jdk) continue;
                for (String fixture : List.of("java-plain", "java-module"))
                    out.add(Arguments.of(home, fixture, jdk, target));
            }
        }
        return out.stream();
    }

    static List<Path> jdks() {
        String env = System.getenv("JPM_TEST_JDKS");
        List<Path> out = new ArrayList<>();
        if (env == null || env.isBlank()) out.add(Path.of(System.getProperty("java.home")));
        else
            for (String h : env.split(File.pathSeparator))
                if (!h.isBlank()) out.add(Path.of(h));
        return out;
    }

    private static final Pattern RELEASE = Pattern.compile("JAVA_VERSION=\"(?:1\\.)?(\\d+)");

    static int major(Path home) {
        Matcher m = RELEASE.matcher(Fs.read(home.resolve("release")));
        if (!m.find()) throw new IllegalStateException("no JAVA_VERSION in " + home.resolve("release"));
        return Integer.parseInt(m.group(1));
    }

    private static int classVersion(Path jar, String entry) {
        try (JarFile jf = new JarFile(jar.toFile()); InputStream in = jf.getInputStream(jf.getEntry(entry))) {
            DataInputStream d = new DataInputStream(in);
            d.readInt();
            d.readUnsignedShort();
            return d.readUnsignedShort();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
