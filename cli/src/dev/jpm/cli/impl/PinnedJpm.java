package dev.jpm.cli.impl;

import dev.jpm.Manifest;
import dev.jpm.api.json.Jsonc;
import dev.jpm.api.log.Log;
import dev.jpm.cli.Main;
import dev.jpm.util.Fs;
import dev.jpm.util.JpmException;
import dev.jpm.util.Releases;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class PinnedJpm {
    static final String ENV = "JPM_PINNED";
    static final String OFF = "JPM_NO_PIN";
    private static final Set<String> OWN = Set.of("upgrade", "jvm", "java", "x");

    private PinnedJpm() {}

    public static Integer delegate(Path cwd, String command, List<String> args, List<String> argv) {
        if (OWN.contains(command) || args.contains("-g") || args.contains("--global")) return null;
        if (System.getenv(ENV) != null || set(System.getenv(OFF))) return null;
        String version = pinned(cwd);
        if (version == null || version.equals(Main.VERSION)) return null;
        if (!Manifest.pinnable(version)) {
            throw new JpmException("This project pins jpm " + version + " (\"jpm\" in " + Manifest.FILE
                    + "), but only jpm " + Manifest.FIRST_PINNABLE
                    + " and later can be pinned: earlier versions do not know the \"jpm\" field")
                    .withHint("pin " + Manifest.FIRST_PINNABLE + " or later, or set " + OFF
                            + "=1 to use jpm " + Main.VERSION);
        }
        Path binary = install(version);
        List<String> cmd = new ArrayList<>();
        cmd.add(binary.toString());
        cmd.addAll(argv);
        return Shims.execTransparently(cmd, Map.of(ENV, version));
    }

    static String pinned(Path cwd) {
        Path root = root(cwd);
        if (root == null) return null;
        Map<?, ?> m = read(root.resolve(Manifest.FILE));
        return m != null && m.get("jpm") instanceof String v ? v : null;
    }

    static Path root(Path cwd) {
        Path found = null;
        for (Path p = cwd.toAbsolutePath().normalize(); p != null; p = p.getParent()) {
            if (Files.exists(p.resolve(Manifest.FILE))) {
                found = p;
                break;
            }
        }
        if (found == null) return null;
        for (Path p = found.getParent(); p != null; p = p.getParent()) {
            if (!Files.exists(p.resolve(Manifest.FILE))) continue;
            Map<?, ?> m = read(p.resolve(Manifest.FILE));
            if (m != null && m.get("workspace") instanceof List<?> ws) {
                for (Object rel : ws) {
                    if (rel instanceof String s && p.resolve(s).normalize().equals(found)) return p;
                }
            }
        }
        return found;
    }

    private static Map<?, ?> read(Path file) {
        try {
            return Jsonc.parse(Fs.read(file)) instanceof Map<?, ?> m ? m : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    static Path install(String version) {
        String asset = Upgrade.asset();
        Path dir = Fs.home().resolve("versions").resolve(version);
        Path binary = dir.resolve(asset.endsWith(".exe") ? "jpm.exe" : "jpm");
        if (Files.isRegularFile(binary)) return binary;
        if (Boolean.getBoolean("jpm.offline")) {
            throw new JpmException("This project pins jpm " + version + " (\"jpm\" in " + Manifest.FILE
                    + "), which is not installed, and --offline"
                    + " was given")
                    .withHint("run it once online, or set " + OFF + "=1 to use jpm " + Main.VERSION);
        }
        String base = Upgrade.base(version);
        Log.step("Installing", "jpm " + version + " for this project" + Log.dim(" (\"jpm\" in " + Manifest.FILE + ")"));
        String sums;
        try {
            sums = Releases.read(base + "/" + Releases.SUMS);
        } catch (JpmException e) {
            throw new JpmException("This project pins jpm " + version + " (\"jpm\" in " + Manifest.FILE
                    + "), but its release could not be"
                    + " found: " + e.getMessage())
                    .withHint("pin a released version, or set " + OFF + "=1 to use jpm " + Main.VERSION);
        }
        String expected = Releases.checksum(sums, asset);
        if (expected == null)
            throw new JpmException("The jpm " + version + " release has no " + asset + " for this platform");
        Fs.mkdirs(dir);
        Path tmp = dir.resolve(binary.getFileName() + ".new");
        try {
            Releases.downloadVerified(base, asset, expected, tmp, "jpm");
        } catch (Releases.ChecksumMismatch e) {
            Log.debug(asset + ": expected sha256 " + e.expected() + ", got " + e.actual());
            throw new JpmException(
                    "The jpm " + version + " download does not match its SHA256SUMS; nothing was installed");
        }
        try {
            tmp.toFile().setExecutable(true);
            Files.move(tmp, binary, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            throw JpmException.io("Could not install jpm " + version + " into " + dir, e);
        }
        return binary;
    }

    private static boolean set(String v) {
        return v != null && !v.isBlank() && !v.equals("0") && !v.equalsIgnoreCase("false");
    }
}
