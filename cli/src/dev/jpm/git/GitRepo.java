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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * What is cached of a Git repository, driven through the system {@code git} command so SSH keys and credential helpers
 * work as usual: the names of its branches and tags, the commits that were asked for without their history, and only
 * where that is not enough the history without files, or a mirror of everything (ADR 0007).
 */
public final class GitRepo {
    private static final Map<String, GitRepo> OPEN = new LinkedHashMap<>();
    private final Map<String, Path> present = new ConcurrentHashMap<>();

    private final DepKey key;
    private final String url;
    private final Path mirror;
    private final Path commits;
    private final Path history;
    private Refs refs;
    private Instant fetched = Instant.MIN;
    private boolean mirrored;

    GitRepo(DepKey repoKey, String url) {
        this.key = repoKey;
        this.url = url;
        this.mirror = Fs.home().resolve("git").resolve(repoKey.gitFolder() + ".git");
        this.commits = Fs.home().resolve("git-commits").resolve(repoKey.gitFolder() + ".git");
        this.history = Fs.home().resolve("git-commits").resolve(repoKey.gitFolder() + ".history");
    }

    private static final Duration RECENTLY = Duration.ofMinutes(10);
    private static final String STAMP = "jpm-fetched";
    private static final String REFS = "jpm-refs";
    private static final String KEPT = "refs/jpm/";
    private static final Pattern FULL = Pattern.compile("[0-9a-f]{40}");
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
        return OPEN.computeIfAbsent(rk.toString(), k -> new GitRepo(rk, rk.gitUrl()));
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
     * Asks for the branches and tags, unless any run of jpm did in the last ten minutes. It always asks the URL the key
     * names now, so a repository that moved (or another {@code JPM_GIT_BASE_<HOST>}) is followed.
     */
    public synchronized void fetch() {
        if (refs != null && current(fetched)) return;
        Refs known = Refs.read(commits.resolve(REFS), url);
        if (Fs.offline()) {
            if (known == null && Files.isDirectory(mirror)) known = mirroredRefs();
            if (known == null)
                throw new JpmException("Offline and " + key + " is not cached").withHint(Fs.offlineHint());
            refs = known;
            fetched = Instant.now();
        } else if (known != null && current(known.at())) {
            Log.debug("using " + url + " as fetched at " + known.at());
            refs = known;
            fetched = known.at();
        } else {
            load();
        }
    }

    /**
     * Asks again when what is known comes from another run of jpm, for something that is not in it.
     *
     * @return whether it did, so that looking again can find more
     */
    public synchronized boolean fetchAgain() {
        if (Fs.offline() || refs != null && refs.asked() && current(fetched)) return false;
        load();
        return true;
    }

    private static boolean current(Instant at) {
        Instant now = Instant.now();
        return at.isAfter(now.minus(RECENTLY)) && !at.isBefore(staleBefore) && !at.isAfter(now);
    }

    private void load() {
        requireGit();
        Fs.mkdirs(commits.getParent());
        Exec.Result r = remotely(
                "Fetching",
                commits.getParent(),
                Exec.cmd("git", "ls-remote", "--symref", url, "HEAD", "refs/heads/*", "refs/tags/*")
        );
        if (!r.ok()) throw remote("Could not " + (isCloned() ? "fetch " : "clone ") + url, r);
        refs = Refs.of(r.out(), Instant.now(), true);
        fetched = refs.at();
        Fs.write(commits.resolve(REFS), refs.at() + "\n" + url + "\n" + r.out());
    }

    private Refs mirroredRefs() {
        String all =
                Exec.checked(
                        mirror,
                        Exec.cmd(
                                "git",
                                "for-each-ref",
                                "--format=%(objectname) %(refname)%0a%(*objectname) %(refname)^{}"
                        )
                )
                        .out();
        Exec.Result head = Exec.capture(mirror, Exec.cmd("git", "symbolic-ref", "HEAD"));
        String text = all.lines()
                .filter(l -> !l.startsWith(" "))
                .map(l -> l.replaceFirst(" ", "\t"))
                .collect(Collectors.joining("\n"));
        return Refs.of((head.ok() ? "ref: " + head.out().strip() + "\tHEAD\n" : "") + text, Instant.now(), false);
    }

    /**
     * Everything the repository has, once per run: for a commit no branch or tag leads to, such as that of a pull
     * request, and for a server that sends no single commits.
     */
    private void mirror() {
        if (mirrored || Fs.offline()) return;
        requireGit();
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
        mirrored = true;
        Fs.write(mirror.resolve(STAMP), Instant.now() + "\n" + url);
    }

    /**
     * Brings the commits all branches and tags lead to, without their files, up to date with {@link #refs}.
     *
     * @return whether that worked
     */
    private boolean loadHistory() {
        Path stamp = history.resolve(STAMP);
        String now = refs.at() + "\n" + url;
        if (Files.isRegularFile(stamp) && Fs.read(stamp).equals(now)) return true;
        if (Fs.offline()) return false;
        if (!Files.isRegularFile(history.resolve("HEAD"))) {
            Fs.mkdirs(history);
            if (!done(Exec.capture(history, Exec.cmd("git", "init", "--quiet", "--bare")))) return false;
        }
        Exec.capture(history, Exec.cmd("git", "remote", "add", "origin", url));
        if (!done(Exec.capture(history, Exec.cmd("git", "remote", "set-url", "origin", url)))) return false;
        Exec.Result r = remotely(
                "Fetching",
                history,
                Exec.cmd(
                        "git",
                        "fetch",
                        "--quiet",
                        "--prune",
                        "--filter=tree:0",
                        "origin",
                        "+refs/heads/*:refs/heads/*",
                        "+refs/tags/*:refs/tags/*"
                )
        );
        if (!done(r)) return false;
        Fs.write(stamp, now);
        return true;
    }

    /**
     * The commits the branches and tags lead to that start with {@code prefix}, or null when that cannot be found out.
     * They are listed, as Git would ask the server for a single one it does not have, and get it from any fork.
     */
    private List<String> inHistory(String prefix) {
        if (!loadHistory()) return null;
        Exec.Result r = Exec.capture(history, Exec.cmd("git", "rev-list", "--all"));
        return done(r) ? r.out().lines().filter(c -> c.startsWith(prefix)).toList() : null;
    }

    private boolean done(Exec.Result r) {
        if (!r.ok()) Log.debug(key + ": " + r.err().strip());
        return r.ok();
    }

    /**
     * Gets one commit without its history, if a branch or tag leads to it. Servers send the commits of forks too when
     * asked for them, so a lockfile could else name a stranger's commit as one of this repository.
     */
    private boolean loadCommit(String commit) {
        if (Fs.offline() || !FULL.matcher(commit).matches()) return false;
        fetch();
        if (!refs.leadTo(commit)) {
            List<String> found = inHistory(commit);
            if (found != null && found.isEmpty() && fetchAgain() && !refs.leadTo(commit)) found = inHistory(commit);
            if (!refs.leadTo(commit) && (found == null || found.isEmpty())) return false;
        }
        Fs.mkdirs(commits);
        if (!Files.isRegularFile(commits.resolve("HEAD"))
                && !done(Exec.capture(commits, Exec.cmd("git", "init", "--quiet", "--bare"))))
            return false;
        Exec.Result r = remotely(
                "Fetching",
                commits,
                Exec.cmd("git", "fetch", "--quiet", "--depth=1", "--no-tags", url, "+" + commit + ":" + KEPT + commit)
        );
        return done(r) && hasCommit(commit);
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
     * Ensures the commit is cached, fetching only if needed.
     */
    public synchronized void ensureCommit(String commit) {
        if (hasCommit(commit)) return;
        if (!loadCommit(commit)) {
            fetch();
            mirror();
        }
        if (!hasCommit(commit)) {
            throw new JpmException(key + ": commit " + commit + " not found in " + url).withHint(
                    "its branch may have been rewritten; `jpm update " + key + "` locks a commit that is there"
            );
        }
    }

    /**
     * Whether any run of jpm has fetched the commit, or cloned the whole repository. It starts no process, so it is not
     * certain.
     */
    public boolean seemsCached(String commit) {
        return Files.isRegularFile(commits.resolve(KEPT + commit)) || Files.isDirectory(mirror);
    }

    private boolean isCloned() {
        return Files.isDirectory(mirror) || Files.isRegularFile(commits.resolve(REFS));
    }

    private boolean hasCommit(String commit) {
        return holding(commit) != null;
    }

    /**
     * The repository in the cache that has the commit, or null.
     */
    private Path holding(String commit) {
        Path known = present.get(commit);
        if (known != null) return known;
        Path dir = null;
        if (Files.isRegularFile(commits.resolve(KEPT + commit)) || resolved(commits, commit) != null) dir = commits;
        else if (resolved(mirror, commit) != null) dir = mirror;
        if (dir != null) present.put(commit, dir);
        return dir;
    }

    private static String resolved(Path dir, String rev) {
        if (!Files.isRegularFile(dir.resolve("HEAD"))) return null;
        Exec.Result r = Exec.capture(dir, Exec.cmd("git", "rev-parse", "--verify", "--quiet", rev + "^{commit}"));
        return r.ok() ? r.out().trim() : null;
    }

    /**
     * Tag name to commit hash (peeled).
     */
    public synchronized Map<String, String> tags() {
        fetch();
        return refs.tags();
    }

    /**
     * Tag name to when it was made: the tagger date of an annotated tag, the commit date of a lightweight one.
     */
    public synchronized Map<String, Instant> tagDates() {
        fetch();
        Path dir = history;
        if (!loadHistory()) {
            mirror();
            dir = mirror;
            if (!Files.isDirectory(dir))
                throw new JpmException("Offline and the dates of the tags of " + key + " are not cached")
                        .withHint(Fs.offlineHint());
        }
        Exec.Result r = Exec.checked(
                dir,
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
    public synchronized String branchHead(String branch) {
        if (!hasBranch(branch)) throw new JpmException(key + ": branch \"" + branch + "\" not found");
        return refs.branches().get(branch);
    }

    /**
     * True if the remote has a branch with that name.
     */
    public synchronized boolean hasBranch(String branch) {
        fetch();
        return refs.branches().containsKey(branch) || fetchAgain() && refs.branches().containsKey(branch);
    }

    /**
     * The remote's default branch.
     */
    public synchronized String defaultBranch() {
        fetch();
        return refs.head() == null ? "main" : refs.head();
    }

    /**
     * Full hash for a (possibly abbreviated) commit, or null.
     */
    public synchronized String resolveCommit(String rev) {
        Path dir = holding(rev);
        if (dir != null) return resolved(dir, rev);
        if (!FULL.matcher(rev).matches()) {
            fetch();
            List<String> found = refs.startingWith(rev);
            if (found.isEmpty()) found = inHistory(rev);
            if (found != null && found.isEmpty() && fetchAgain()) found = inHistory(rev);
            if (found != null && found.size() > 1) return null;
            if (found != null && !found.isEmpty()) return found.getFirst();
        } else if (loadCommit(rev)) {
            return rev;
        }
        fetch();
        mirror();
        return resolved(mirror, rev);
    }

    /**
     * Reads a file at a commit, or null if absent.
     */
    public String show(String commit, String path) {
        Path dir = present.get(commit);
        if (dir == null) dir = Files.isDirectory(commits) ? holding(commit) : mirror;
        if (dir == null || !Files.isDirectory(dir)) return null;
        Exec.Result r = Exec.capture(dir, Exec.cmd("git", "show", commit + ":" + path));
        if (r.ok()) present.put(commit, dir);
        return r.ok() ? r.out() : null;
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
        if (holding(commit).equals(commits)) share(dir);
        else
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

    /**
     * An empty repository that finds its commits in the cache, as {@code git clone --shared} makes one: that copies a
     * repository without history, and leaves out what no branch leads to.
     */
    private void share(Path dir) {
        Fs.mkdirs(dir);
        Exec.checked(dir, Exec.cmd("git", "init", "--quiet"));
        Fs.write(dir.resolve(".git/objects/info/alternates"), Fs.slash(commits.resolve("objects")) + "\n");
        Path shallow = commits.resolve("shallow");
        if (Files.isRegularFile(shallow)) Fs.write(dir.resolve(".git/shallow"), Fs.read(shallow));
    }
}
