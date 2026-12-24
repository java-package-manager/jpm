package dev.jpm.cli.impl;

import dev.jpm.Manifest;
import dev.jpm.api.json.Jsonc;
import dev.jpm.api.log.Log;
import dev.jpm.cli.Main;
import dev.jpm.maven.MavenRepo;
import dev.jpm.resolve.JpmVersion;
import dev.jpm.resolve.ReleaseAge;
import dev.jpm.util.Fs;
import dev.jpm.util.JpmException;
import dev.jpm.util.JpmReleases;
import dev.jpm.util.Releases;
import dev.jpm.version.Version;
import dev.jpm.version.VersionSpecs;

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
    private static final Set<String> OWN = Set.of("upgrade", "jvm", "java", "x", "version");

    private PinnedJpm() {}

    public static Integer delegate(Path cwd, String command, List<String> args, List<String> argv) {
        if (OWN.contains(command) || args.contains("-g") || args.contains("--global")) return null;
        if (System.getenv(ENV) != null || set(System.getenv(OFF))) return null;
        String version = wanted(cwd);
        if (version == null || version.equals(Main.VERSION)) return null;
        if (command.equals("update") && args.contains(JpmVersion.ID) && !readsRanges(version)) return null;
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

    private static boolean readsRanges(String version) {
        return Version.of(version).compareTo(Version.of(Manifest.FIRST_WITH_RANGES)) >= 0;
    }

    private static String wanted(Path cwd) {
        String spec = pinned(cwd);
        if (spec == null) return null;
        Path root = root(cwd);
        try {
            String known = JpmVersion.known(spec, JpmVersion.locked(root.resolve(Manifest.LOCK)));
            if (known != null) return known;
        } catch (IllegalArgumentException e) {
            return null;
        }
        return Fs.offline() ? installed(spec) : JpmVersion.newest(spec, age(root));
    }

    private static String installed(String spec) {
        List<Version> have = new ArrayList<>(List.of(Version.of(Main.VERSION)));
        String[] names = Fs.home().resolve("versions").toFile().list();
        if (names != null)
            for (String n : names) have.add(Version.of(n));
        return VersionSpecs.parse(spec)
                .best(have)
                .map(Version::toString)
                .orElseThrow(
                        () ->
                                new JpmException("This project uses jpm " + spec + " (\"jpm\" in " + Manifest.FILE
                                        + "), of which none is installed, and --offline was given")
                                        .withHint(
                                                "run it once online, or set " + OFF + "=1 to use jpm " + Main.VERSION));
    }

    private static ReleaseAge age(Path root) {
        try {
            return ReleaseAge.of(Manifest.load(root), new MavenRepo(List.of()));
        } catch (JpmException e) {
            return ReleaseAge.none();
        }
    }

    static String inUse(Path cwd) {
        if (set(System.getenv(OFF))) return null;
        String spec = pinned(cwd);
        if (spec == null) return null;
        try {
            String known = JpmVersion.known(spec, JpmVersion.locked(root(cwd).resolve(Manifest.LOCK)));
            return known != null ? known : spec;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    static String behind(Path cwd, String newer) {
        String used = inUse(cwd);
        if (used == null || !VersionSpecs.isBareVersion(used) || Version.of(used).compareTo(Version.of(newer)) >= 0)
            return null;
        return "This project uses jpm " + used + ". Run `jpm update --latest jpm` to move it to a newer one.";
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
        String base = JpmReleases.base(version);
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
