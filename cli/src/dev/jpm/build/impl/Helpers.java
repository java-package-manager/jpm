package dev.jpm.build.impl;

import dev.jpm.api.log.Log;
import dev.jpm.build.Compiler;
import dev.jpm.build.Jars;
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
import java.util.Map;

public final class Helpers {
    static final String JAR = "helper.jar";

    private Helpers() {
    }

    public static List<Path> classpath(Jdk jdk, String name, String source, List<Path> libraries) {
        Hash h = new Hash().add("helper-v2").add(jdk.id()).add(name).add(source);
        for (Path p : libraries) h.add(p.getFileName().toString());
        Path out = Fs.home().resolve("cache").resolve("helpers").resolve(h.hex().substring(0, 24));
        Path jar = out.resolve(JAR);
        if (!Files.isRegularFile(jar)) build(jdk, name, source, libraries, out);
        List<Path> all = new ArrayList<>(List.of(jar));
        all.addAll(libraries);
        return all;
    }

    private static void build(Jdk jdk, String name, String source, List<Path> cp, Path out) {
        Log.debug("compiling " + name + " for " + jdk.id());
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
            Path made = tmp.resolve("made");
            Jars.write(made.resolve(JAR), List.of(classes), Map.of());
            try {
                if (Files.isDirectory(out) && !Files.isRegularFile(out.resolve(JAR))) Fs.deleteTree(out);
                Fs.replace(made, out);
            } catch (IOException e) {
                if (!Files.isRegularFile(out.resolve(JAR)))
                    throw JpmException.io("Could not move " + made + " to " + out, e);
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
