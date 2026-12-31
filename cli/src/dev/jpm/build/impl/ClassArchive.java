package dev.jpm.build.impl;

import dev.jpm.api.log.Log;
import dev.jpm.util.Fs;
import dev.jpm.util.Hash;
import dev.jpm.util.JpmException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

record ClassArchive(Path file) {
    private static final List<String> OWN =
            List.of("-Xshare", "-Xlog", "-XX:SharedArchiveFile", "-XX:Archive", "-XX:AOT");
    private static final List<String> QUIET = List.of("-Xlog:disable", "-Xlog:all=error:stderr");

    static ClassArchive of(List<String> jvm) {
        Path home = Path.of(jvm.getFirst()).toAbsolutePath().getParent().getParent();
        boolean base = Files.isRegularFile(home.resolve("lib/server/classes.jsa"))
                || Files.isRegularFile(home.resolve("bin/server/classes.jsa"));
        if (!base || jvm.stream().anyMatch(a -> OWN.stream().anyMatch(a::startsWith))) return null;
        int cp = jvm.indexOf("-cp");
        if (cp < 0 || !jvm.get(cp + 1).endsWith(Helpers.JAR)) return null;
        Path modules = home.resolve("lib/modules");
        Hash h = new Hash();
        jvm.forEach(h::add);
        try {
            h.add(Files.size(modules) + " " + Files.getLastModifiedTime(modules));
        } catch (IOException e) {
            return null;
        }
        return new ClassArchive(Path.of(jvm.get(cp + 1)).resolveSibling(h.hex().substring(0, 16) + ".jsa"));
    }

    boolean known() {
        return Files.exists(file);
    }

    boolean wanted() {
        return Files.exists(used());
    }

    void use() {
        try {
            if (!known() && !wanted()) Fs.write(used(), "");
        } catch (JpmException e) {
            Log.debug(e.getMessage());
        }
    }

    List<String> reading() {
        try {
            if (Files.size(file) == 0) return List.of();
        } catch (IOException e) {
            return List.of();
        }
        return List.of("-XX:SharedArchiveFile=" + file, QUIET.getFirst(), QUIET.getLast());
    }

    List<String> recording() {
        return List.of("-XX:ArchiveClassesAtExit=" + recorded(), QUIET.getFirst(), QUIET.getLast());
    }

    void finish(Process process) {
        Path made = recorded();
        try {
            process.getOutputStream().close();
            boolean ok = process.waitFor(20, TimeUnit.SECONDS) && process.exitValue() == 0;
            if (!ok || !Files.isRegularFile(made)) {
                Log.debug("no class archive from " + process.pid() + ", so none is tried again");
                Files.deleteIfExists(made);
                Fs.write(file, "");
                return;
            }
            Fs.replace(made, file);
        } catch (IOException | JpmException e) {
            Log.debug("no class archive: " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private Path used() {
        return file.resolveSibling(file.getFileName() + ".used");
    }

    private Path recorded() {
        return file.resolveSibling(file.getFileName() + "." + ProcessHandle.current().pid() + ".tmp");
    }
}
