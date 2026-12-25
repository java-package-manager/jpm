package dev.jpm.build.impl;

import dev.jpm.api.log.Log;
import dev.jpm.build.Compiler;
import dev.jpm.toolchain.Jdk;
import dev.jpm.util.Exec;
import dev.jpm.util.Fs;
import dev.jpm.util.Hash;
import dev.jpm.util.JpmException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

public final class Helpers {
    private Helpers() {
    }

    public static List<Path> classpath(Jdk jdk, String name, String source, List<Path> libraries) {
        Hash h = new Hash().add("helper-v1").add(jdk.id()).add(name).add(source);
        for (Path p : libraries) h.add(p.getFileName().toString());
        Path out = Fs.home().resolve("cache").resolve("helpers").resolve(h.hex().substring(0, 24));
        if (!Files.isRegularFile(out.resolve(mainClass(name)))) build(jdk, name, source, libraries, out);
        List<Path> all = new ArrayList<>(List.of(out));
        all.addAll(libraries);
        return all;
    }

    private static String mainClass(String name) {
        return name.replace('.', '/') + ".class";
    }

    private static void build(Jdk jdk, String name, String source, List<Path> cp, Path out) {
        Log.debug("compiling " + name + " for " + jdk.id());
        String main = mainClass(name);
        Fs.mkdirs(out.getParent());
        Path tmp;
        try {
            tmp = Files.createTempDirectory(out.getParent(), "build-");
        } catch (IOException e) {
            throw JpmException.io("Could not create a folder in " + out.getParent(), e);
        }
        try {
            Path java = tmp.resolve("src").resolve(name.substring(name.lastIndexOf('.') + 1) + ".java");
            Fs.write(java, source);
            Path classes = tmp.resolve("classes");
            Fs.mkdirs(classes);
            List<String> cmd = new ArrayList<>(
                    List.of(jdk.javac(), "-nowarn", "-proc:none", "-encoding", "UTF-8", "-d", classes.toString())
            );
            if (!cp.isEmpty()) cmd.addAll(List.of("-cp", Compiler.join(cp)));
            cmd.add(java.toString());
            Exec.Result r = Exec.capture(null, cmd);
            if (!r.ok())
                throw new JpmException(
                        "Could not compile jpm's " + name + " with " + jdk.id() + ":\n" + (r.out() + r.err()).strip()
                );
            try {
                if (Files.isDirectory(out) && !Files.isRegularFile(out.resolve(main))) Fs.deleteTree(out);
                Fs.replace(classes, out);
            } catch (IOException e) {
                if (!Files.isRegularFile(out.resolve(main)))
                    throw JpmException.io("Could not move " + classes + " to " + out, e);
            }
        } finally {
            try {
                Fs.deleteTree(tmp);
            } catch (JpmException e) {
                Log.debug(e.getMessage());
            }
        }
    }
}
