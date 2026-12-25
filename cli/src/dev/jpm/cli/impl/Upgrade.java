package dev.jpm.cli.impl;

import dev.jpm.api.log.Log;
import dev.jpm.cli.Main;
import dev.jpm.toolchain.Foojay;
import dev.jpm.util.Exec;
import dev.jpm.util.Fs;
import dev.jpm.util.Http;
import dev.jpm.util.JpmException;
import dev.jpm.util.JpmReleases;
import dev.jpm.util.Releases;
import dev.jpm.version.Version;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

public final class Upgrade {
    private Upgrade() {
    }

    static boolean isCanary(String version) {
        return version.contains("-");
    }

    private static int compare(String a, String b) {
        return Version.of(a).compareTo(Version.of(b));
    }

    static String canaryBase() {
        String mirror = JpmReleases.mirror();
        return mirror != null ? mirror : JpmReleases.base("canary");
    }

    static String asset() {
        String os = Foojay.os();
        if (os.equals("alpine_linux")) os = "linux";
        String arch = Foojay.arch().equals("aarch64") ? "arm64" : Foojay.arch();
        return "jpm-" + os + "-" + arch + (os.equals("windows") ? ".exe" : "");
    }

    public static int version() {
        Log.out("jpm " + Main.VERSION);
        String notice = updateNotice();
        if (notice != null) Log.info(notice);
        return 0;
    }

    static int version(Path cwd) {
        String used = PinnedJpm.inUse(cwd);
        Log.out("jpm " + Main.VERSION
                + (used == null || used.equals(Main.VERSION) ? "" : " (this project uses " + used + ")"));
        String notice = updateNotice();
        if (notice == null) notice = PinnedJpm.behind(cwd, Main.VERSION);
        if (notice != null) Log.info(notice);
        return 0;
    }

    static String updateNotice() {
        if (Fs.offline() || System.getenv("JPM_NO_UPDATE_CHECK") != null) return null;
        return updateNotice(Main.VERSION, JpmReleases.base(null) + "/VERSION", canaryBase() + "/VERSION");
    }

    static String updateNotice(String current, String latestUrl, String canaryUrl) {
        String latest = quickFetch(latestUrl);
        List<String> lines = new ArrayList<>();
        try {
            if (latest != null && !isCanary(latest) && compare(latest, current) > 0) {
                lines.add("jpm " + latest + " is available. Run `jpm upgrade`.");
            }
            if (isCanary(current)) {
                String canary = quickFetch(canaryUrl);
                if (canary != null && isCanary(canary) && compare(canary, current) > 0) {
                    lines.add("jpm " + canary + " is the newest prerelease. Run `jpm upgrade --canary`.");
                }
            }
        } catch (RuntimeException ignored) {
        }
        return lines.isEmpty() ? null : String.join("\n", lines);
    }

    private static String quickFetch(String url) {
        try {
            if (url.startsWith("file:")) {
                Path p = Path.of(URI.create(url));
                return Files.isRegularFile(p) ? Fs.read(p).strip() : null;
            }
            HttpClient client = Http.client(Duration.ofSeconds(2));
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(3))
                    .header("User-Agent", "jpm")
                    .GET()
                    .build();
            HttpResponse<String> r = client.send(req, HttpResponse.BodyHandlers.ofString());
            String body = r.body() == null ? "" : r.body().strip();
            return r.statusCode() == 200 && !body.isEmpty() && body.length() < 100 && !body.contains("\n")
                    ? body
                    : null;
        } catch (Exception e) {
            return null;
        }
    }

    static int run(Path cwd, List<String> args) {
        String behind = PinnedJpm.behind(cwd, upgrade(args));
        if (behind != null) Log.info(behind);
        return 0;
    }

    private static String upgrade(List<String> args) {
        boolean check = args.remove("--check");
        boolean force = args.remove("--force");
        boolean canary = args.remove("--canary");
        if (args.size() > 1 || (canary && !args.isEmpty())) {
            throw new JpmException("Usage: jpm upgrade [version | --canary] [--check] [--force]");
        }
        String wanted = args.isEmpty() ? null : args.getFirst().replaceFirst("^v", "");
        String current = Main.VERSION;

        String base;
        String latest;
        if (canary) {
            try {
                latest = Releases.read(canaryBase() + "/VERSION").strip();
            } catch (JpmException e) {
                throw e.withMessage("Could not find the newest jpm prerelease (" + e.getMessage() + ")");
            }
            base = JpmReleases.base(latest);
            if (check) {
                Log.info(
                        latest.equals(current)
                                ? "jpm " + current + " is the newest prerelease or release."
                                : "jpm " + latest + " is the newest prerelease or release (you have " + current
                                        + "). Run `jpm upgrade --canary`."
                );
                return current;
            }
            if (latest.equals(current) && !force) {
                Log.info("jpm " + current + " is already the newest prerelease or release.");
                return current;
            }
        } else {
            base = JpmReleases.base(wanted);
            if (wanted != null) {
                latest = wanted;
            } else {
                try {
                    latest = Releases.read(base + "/VERSION").strip();
                } catch (JpmException e) {
                    throw e.withMessage("Could not find the latest jpm release (" + e.getMessage() + ")");
                }
            }
            if (latest.equals(current) && !force) {
                Log.info("jpm " + current
                        + " is already the " + (wanted == null ? "latest version" : "installed version") + ".");
                return current;
            }
            boolean onCanary = isCanary(current) && wanted == null;
            int cmp = compare(latest, current);
            if (onCanary && cmp <= 0 && !force) {
                Log.info("jpm " + current + " is a prerelease after the latest release (" + latest
                        + "). Run `jpm upgrade --canary`"
                        + " for newer prereleases, or `jpm upgrade " + latest + "` to go back to the release.");
                return current;
            }
            if (check) {
                if (cmp > 0) Log.info("jpm " + latest + " is available (you have " + current + "). Run `jpm upgrade`.");
                else
                    Log.info("jpm " + current
                            + " is up to date" + (cmp < 0 ? " (newer than the latest release, " + latest + ")" : "")
                            + ".");
                return current;
            }
            if (cmp == 0 && !force && !(wanted != null && !wanted.equals(current))) {
                Log.info("jpm " + current
                        + " is already the " + (wanted == null ? "latest version" : "installed version") + ".");
                return current;
            }
            if (cmp < 0 && wanted == null && !force) {
                Log.info("jpm " + current + " is newer than the latest release (" + latest + "); nothing to do.");
                return current;
            }
        }

        Path self = Shims.self();
        if (self == null) {
            throw new JpmException("`jpm upgrade` replaces the native jpm binary, but this is the jar build").withHint(
                    "update the source (git pull) and run ./bootstrap.sh, or install the binary with the install "
                            + "script"
            );
        }
        try {
            self = self.toRealPath();
        } catch (IOException ignored) {
        }

        String asset = asset();
        Log.step("Upgrading", "jpm " + current + " -> " + latest + Log.dim(" (" + asset + ")"));
        String expected = Releases.checksum(Releases.read(base + "/" + Releases.SUMS), asset);
        if (expected == null)
            throw new JpmException("The " + latest + " release has no " + asset + " for this platform");
        Path tmp = self.resolveSibling(self.getFileName() + ".new");
        try {
            Releases.downloadVerified(base, asset, expected, tmp, "jpm");
        } catch (Releases.ChecksumMismatch e) {
            throw new JpmException(e.getMessage() + "; nothing was changed")
                    .withHint("try again; if it stays, the release or the connection is broken");
        }
        tmp.toFile().setExecutable(true);
        replace(self, tmp);

        Exec.Result r = Exec.capture(null, List.of(self.toString(), "jvm", "setup"));
        if (!r.ok()) Log.warn("could not refresh the java shims: " + (r.err() + r.out()).strip());
        Exec.Result v = Exec.capture(null, List.of(self.toString(), "--version"));
        Log.step("Upgraded", (v.ok() ? v.out().strip() : "jpm " + latest) + Log.dim(" (" + self + ")"));
        return latest;
    }

    private static void replace(Path self, Path fresh) {
        boolean win = System.getProperty("os.name").toLowerCase().contains("win");
        try {
            if (win) {
                Path old = self.resolveSibling(self.getFileName() + ".old");
                try {
                    Files.deleteIfExists(old);
                } catch (IOException ignored) {
                }
                Files.move(self, old, StandardCopyOption.REPLACE_EXISTING);
                Files.move(fresh, self);
            } else {
                Files.move(fresh, self, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            }
        } catch (IOException e) {
            JpmException x = JpmException.io("Could not replace " + self, e);
            throw Files.isWritable(self.getParent())
                    ? x
                    : x.withHint("jpm needs write access to " + self.getParent()
                            + "; if a package manager installed jpm there, upgrade it with that");
        }
    }
}
