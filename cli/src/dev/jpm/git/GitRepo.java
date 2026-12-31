package dev.jpm.git;

import dev.jpm.DepKey;
import dev.jpm.api.log.Log;
import dev.jpm.util.Connections;
import dev.jpm.util.Exec;
import dev.jpm.util.Fs;
import dev.jpm.util.JpmException;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A cached bare mirror of a Git repository, driven through the system {@code git} command so SSH keys
 * and credential helpers work as usual.
 */
public final class GitRepo {
    private static final Map<String, GitRepo> OPEN = new LinkedHashMap<>();
    private final Set<String> present = ConcurrentHashMap.newKeySet();

    private final DepKey key;
    private final String url;
    private final Path mirror;
    private Instant fetched = Instant.MIN;

    private GitRepo(DepKey repoKey) {
        this.key = repoKey;
        this.url = repoKey.gitUrl();
        this.mirror = Fs.home().resolve("git").resolve(repoKey.gitFolder() + ".git");
    }

    private static final Duration RECENTLY = Duration.ofMinutes(10);
    private static final String STAMP = "jpm-fetched";
    private static volatile Instant staleBefore = Instant.MIN;

    /**
     * Makes every repository be fetched once more, however recently it was: for {@code jpm update}, which is asked for
     * what is new now.
     */
    public static void refresh() {
        staleBefore = Instant.now();
    }

    /**
     * The repository of a Git dependency, one per repository for the whole run.
     */
    public static synchronized GitRepo of(DepKey key) {
        DepKey rk = key.repoKey();
        return OPEN.computeIfAbsent(rk.toString(), k -> new GitRepo(rk));
    }

    /**
     * The repository's key, without a module.
     */
    public DepKey key() {
        return key;
    }

    /**
     * Fails with a clear message when {@code git} is not on PATH.
     */
    public static void requireGit() {
        if (Exec.which("git") == null) {
            throw new JpmException("Git dependencies and patches need the `git` command, which was not found on PATH")
                    .withHint("install Git (https://git-scm.com/downloads)");
        }
    }

    /**
     * Clones or updates the mirror, unless any run of jpm did in the last ten minutes. The mirror always fetches from
     * the URL the key names now, so a repository that moved (or another {@code JPM_GIT_BASE_<HOST>}) is followed.
     */
    public synchronized void fetch() {
        if (current(fetched)) return;
        if (!Fs.offline() && current(stamped())) {
            Log.debug("using " + url + " as fetched at " + stamped());
            return;
        }
        load();
    }

    /**
     * Fetches again when what the mirror has comes from another run of jpm, for something that is not in it.
     *
     * @return whether it did, so that looking again can find more
     */
    public synchronized boolean fetchAgain() {
        if (Fs.offline() || current(fetched)) return false;
        load();
        return true;
    }

    private static boolean current(Instant at) {
        Instant now = Instant.now();
        return at.isAfter(now.minus(RECENTLY)) && !at.isBefore(staleBefore) && !at.isAfter(now);
    }

    private Instant stamped() {
        Path stamp = mirror.resolve(STAMP);
        try {
            if (!Files.isRegularFile(stamp)) return Instant.MIN;
            String[] lines = Fs.read(stamp).split("\n");
            return lines.length == 2 && lines[1].equals(url) ? Instant.parse(lines[0]) : Instant.MIN;
        } catch (JpmException | DateTimeParseException e) {
            Log.debug("ignoring " + stamp + ": " + e.getMessage());
            return Instant.MIN;
        }
    }

    private void load() {
        requireGit();
        if (Fs.offline()) {
            if (!Files.isDirectory(mirror))
                throw new JpmException("Offline and " + key + " is not cached").withHint(Fs.offlineHint());
            fetched = Instant.now();
            return;
        }
        if (!Files.isDirectory(mirror)) {
            Log.debug("cloning " + url);
            Fs.mkdirs(mirror.getParent());
            Exec.Result r = remotely(
                    "Cloning",
                    mirror.getParent(),
                    Exec.cmd("git", "clone", "--mirror", "--quiet", url, mirror.getFileName().toString())
            );
            if (!r.ok()) {
                Fs.deleteTree(mirror);
                throw remote("Could not clone " + url, r);
            }
        } else {
            Log.debug("fetching " + url);
            Exec.Result set = Exec.capture(mirror, Exec.cmd("git", "remote", "set-url", "origin", url));
            if (!set.ok())
                throw new JpmException("Could not point " + mirror + " at " + url + ":\n" + set.err().strip());
            Exec.Result r = remotely(
                    "Fetching",
                    mirror,
                    Exec.cmd("git", "fetch", "--quiet", "--prune", "--prune-tags", "origin")
            );
            if (!r.ok()) throw remote("Could not fetch " + url, r);
        }
        fetched = Instant.now();
        Fs.write(mirror.resolve(STAMP), fetched + "\n" + url);
    }

    private Exec.Result remotely(String verb, Path dir, List<String> cmd) {
        try (Connections.Slot ignored = Connections.open();
                Log.Progress line = Log.progressing() ? null : Log.working(verb, key.toString())) {
            return Exec.capture(dir, cmd, Map.of("GIT_TERMINAL_PROMPT", "0"));
        }
    }

    private JpmException remote(String what, Exec.Result r) {
        return new JpmException(what + ":\n" + r.err().strip()).withHint(hint(url, r.err()));
    }

    static String hint(String url, String err) {
        if (err.contains("Could not resolve host")
                || err.contains("Failed to connect")
                || err.contains("Connection timed out"))
            return "check the network connection; what is cached works with --offline";
        if (err.contains("terminal prompts disabled")
                || err.contains("Authentication failed")
                || err.contains("Permission denied")
                || err.contains("not found")
                || err.contains("Could not read from remote repository")
                || err.contains("does not exist"))
            return "check the name, and that Git may read it without asking for a password: `git ls-remote " + url
                    + "`";
        return null;
    }

    /**
     * Ensures the mirror exists and contains the commit, fetching only if needed.
     */
    public void ensureCommit(String commit) {
        if (Files.isDirectory(mirror) && hasCommit(commit)) return;
        fetch();
        if (!hasCommit(commit) && (!fetchAgain() || !hasCommit(commit))) {
            throw new JpmException(key + ": commit " + commit + " not found in " + url).withHint(
                    "its branch may have been rewritten; `jpm update " + key + "` locks a commit that is there"
            );
        }
    }

    /**
     * Whether any run of jpm has cloned the repository.
     */
    public boolean isCloned() {
        return Files.isDirectory(mirror);
    }

    private boolean hasCommit(String commit) {
        if (present.contains(commit)) return true;
        boolean has = Exec.capture(mirror, Exec.cmd("git", "cat-file", "-e", commit + "^{commit}")).ok();
        if (has) present.add(commit);
        return has;
    }

    /**
     * Tag name to commit hash (peeled).
     */
    public Map<String, String> tags() {
        fetch();
        Exec.Result r = Exec.checked(
                mirror,
                Exec.cmd("git", "for-each-ref", "refs/tags", "--format=%(refname:strip=2) %(objectname) %(*objectname)")
        );
        Map<String, String> out = new LinkedHashMap<>();
        for (String line : r.out().split("\n")) {
            if (line.isBlank()) continue;
            String[] p = line.trim().split(" ");
            out.put(p[0], p.length > 2 && !p[2].isEmpty() ? p[2] : p[1]);
        }
        return out;
    }

    /**
     * Tag name to when it was made: the tagger date of an annotated tag, the commit date of a lightweight one.
     */
    public Map<String, Instant> tagDates() {
        fetch();
        Exec.Result r = Exec.checked(
                mirror,
                Exec.cmd("git", "for-each-ref", "refs/tags", "--format=%(refname:strip=2) %(creatordate:unix)")
        );
        Map<String, Instant> out = new LinkedHashMap<>();
        for (String line : r.out().split("\n")) {
            String[] p = line.trim().split(" ");
            if (p.length == 2 && p[1].matches("\\d+")) out.put(p[0], Instant.ofEpochSecond(Long.parseLong(p[1])));
        }
        return out;
    }

    /**
     * The newest commit of a branch, after fetching.
     */
    public String branchHead(String branch) {
        fetch();
        Exec.Result r = head(branch);
        if (!r.ok() && fetchAgain()) r = head(branch);
        if (!r.ok()) throw new JpmException(key + ": branch \"" + branch + "\" not found");
        return r.out().trim();
    }

    /**
     * True if the remote has a branch with that name.
     */
    public boolean hasBranch(String branch) {
        fetch();
        return head(branch).ok() || fetchAgain() && head(branch).ok();
    }

    private Exec.Result head(String branch) {
        return Exec.capture(mirror, Exec.cmd("git", "rev-parse", "--verify", "refs/heads/" + branch + "^{commit}"));
    }

    /**
     * The remote's default branch.
     */
    public String defaultBranch() {
        fetch();
        Exec.Result r = Exec.capture(mirror, Exec.cmd("git", "symbolic-ref", "--short", "HEAD"));
        return r.ok() ? r.out().trim() : "main";
    }

    /**
     * Full hash for a (possibly abbreviated) commit, or null.
     */
    public String resolveCommit(String rev) {
        if (!Files.isDirectory(mirror) || !hasCommit(rev)) fetch();
        if (!hasCommit(rev)) fetchAgain();
        Exec.Result r = Exec.capture(mirror, Exec.cmd("git", "rev-parse", "--verify", rev + "^{commit}"));
        return r.ok() ? r.out().trim() : null;
    }

    /**
     * Reads a file at a commit, or null if absent.
     */
    public String show(String commit, String path) {
        Exec.Result r = Exec.capture(mirror, Exec.cmd("git", "show", commit + ":" + path));
        if (r.ok()) present.add(commit);
        return r.ok() ? r.out() : null;
    }

    /**
     * {@link #show} without fetching: also null when the mirror does not have the commit yet.
     */
    public String showCached(String commit, String path) {
        return Files.isDirectory(mirror) ? show(commit, path) : null;
    }

    /**
     * Checks out a commit into the shared source cache and returns the directory.
     */
    public synchronized Path checkout(String commit) {
        ensureCommit(commit);
        Path dir = Fs.home().resolve("git-src").resolve(key.gitFolder()).resolve(commit);
        if (Files.isDirectory(dir.resolve(".jpm-complete"))) return dir;
        Fs.deleteTree(dir);
        Fs.mkdirs(dir.getParent());
        Exec.checked(
                dir.getParent(),
                Exec.cmd(
                        "git",
                        "clone",
                        "--quiet",
                        "--shared",
                        "--no-checkout",
                        mirror.toString(),
                        dir.getFileName().toString()
                )
        );
        Exec.checked(dir, Exec.cmd("git", "-c", "advice.detachedHead=false", "checkout", "--quiet", commit));
        Fs.mkdirs(dir.resolve(".jpm-complete"));
        return dir;
    }
}
