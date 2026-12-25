package dev.jpm.cli.impl;

import dev.jpm.util.Fs;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.ToolProvider;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.jar.Attributes;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.zip.ZipEntry;

import static org.junit.jupiter.api.Assertions.assertEquals;

class StartCommandTest {
    /**
     * Every workspace module was compiled reading the class path, so each explicit module on the module path
     * reads it at run time too, not only the one holding main. Automatic modules read it already.
     */
    @Test
    void everyExplicitModuleReadsTheClassPath(@TempDir Path dir) throws Exception {
        Path src = dir.resolve("src");
        Fs.write(src.resolve("module-info.java"), "module com.example.api { }");
        Path api = dir.resolve("api-classes");
        int rc = ToolProvider.getSystemJavaCompiler()
                .run(null, null, null, "-d", api.toString(), src.resolve("module-info.java").toString());
        assertEquals(0, rc);
        Path apiJar = dir.resolve("api-1.0.jar");
        Manifest mf = new Manifest();
        mf.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(apiJar), mf)) {
            out.putNextEntry(new ZipEntry("module-info.class"));
            out.write(Files.readAllBytes(api.resolve("module-info.class")));
            out.closeEntry();
        }
        Path automatic = dir.resolve("auto-1.0.jar");
        Manifest auto = new Manifest();
        auto.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        auto.getMainAttributes().putValue("Automatic-Module-Name", "org.auto");
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(automatic), auto)) {
            out.putNextEntry(new ZipEntry("x/Y.class"));
            out.closeEntry();
        }

        assertEquals(
                Set.of("com.example.app", "com.example.api"),
                StartCommand.classPathReaders("com.example.app", List.of(api, automatic))
        );
        assertEquals(
                Set.of("com.example.app", "com.example.api"),
                StartCommand.classPathReaders("com.example.app", List.of(apiJar, automatic))
        );
    }
}
