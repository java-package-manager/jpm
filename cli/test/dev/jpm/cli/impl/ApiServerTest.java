package dev.jpm.cli.impl;

import dev.jpm.toolchain.Jdk;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ApiServerTest {
    @Test
    void jdksAreListedWithWhatJvmListShows() {
        Jdk graal = new Jdk(Path.of("/opt/x/graalvm_community-21.0.2"), 21, "21.0.2", true, "graalvm_community", false);
        Jdk system = new Jdk(Path.of("/usr/lib/jvm/java-25-openjdk"), 25, "25.0.5", false, "openjdk", false);
        Map<String, Object> first = new LinkedHashMap<>();
        first.put("name", "graalvm-21.0.2");
        first.put("home", Path.of("/opt/x/graalvm_community-21.0.2").toString());
        first.put("version", "21.0.2");
        first.put("release", 21);
        first.put("distribution", "graalvm_community");
        first.put("managed", false);
        first.put("nativeImage", true);
        first.put("debugSymbols", false);
        first.put("default", false);
        List<Object> jdks = ApiServer.jdks(List.of(graal, system), system);
        assertEquals(first, jdks.getFirst());
        Map<?, ?> second = (Map<?, ?>) jdks.get(1);
        assertEquals("openjdk-25.0.5", second.get("name"));
        assertEquals(true, second.get("default"));
    }
}
