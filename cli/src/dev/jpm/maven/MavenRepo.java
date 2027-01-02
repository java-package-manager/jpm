package dev.jpm.maven;

import dev.jpm.api.log.Log;
import dev.jpm.util.Connections;
import dev.jpm.util.Fs;
import dev.jpm.util.Hash;
import dev.jpm.util.Http;
import dev.jpm.util.JpmException;
import dev.jpm.util.Reasons;
import dev.jpm.version.Version;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Downloads from Maven repositories into the shared cache {@code ~/.jpm/repository}.
 */
public final class MavenRepo {
    public static final String CENTRAL = "https://repo.maven.apache.org/maven2/";
    private static final Duration METADATA_TTL = Duration.ofHours(24);
    private static final Duration RECENTLY = Duration.ofMinutes(10);
    private static final int LISTERS = 8;

    private final List<String> repos;
    private final Path cache;
    private final boolean offline;
    private Duration metadataAge = METADATA_TTL;
    private final Set<Path> asked = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<String, FutureTask<List<Version>>> versionsMemo = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> preferred = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Set<String>> locked = new ConcurrentHashMap<>();
    private volatile boolean onlyLockedServers;
    private final ConcurrentHashMap<Path, String> pinned = new ConcurrentHashMap<>();

    /**
     * Maven Central (or {@code JPM_MAVEN_CENTRAL}), then the extra repositories.
     */
    public MavenRepo(List<String> extra) {
        this(withCentral(extra), true);
    }

    /**
     * Exactly these repositories, without Maven Central: for tests.
     */
    MavenRepo(List<String> repositories, boolean exact) {
        List<String> r = new ArrayList<>();
        for (String e : repositories) r.add(slash(e));
        this.repos = new CopyOnWriteArrayList<>(r);
        this.cache = Fs.home().resolve("repository");
        this.offline = Fs.offline();
    }

    /**
     * A repository for what is resolved apart from the rest: it searches {@code repositories}, with the checksums and
     * servers of {@code project.lock} that this one knows, and what either adds later stays out of the other.
     */
    public MavenRepo apart(List<String> repositories) {
        MavenRepo out = new MavenRepo(repositories);
        out.metadataAge = metadataAge;
        out.asked.addAll(asked);
        out.preferred.putAll(preferred);
        locked.forEach(
                (module, from) -> out.locked.computeIfAbsent(module, k -> ConcurrentHashMap.newKeySet()).addAll(from)
        );
        out.onlyLockedServers = onlyLockedServers;
        out.pinned.putAll(pinned);
        return out;
    }

    /**
     * Adds repositories that a Git dependency's manifest lists, after those already searched, so that the
     * dependencies it brings resolve from where it says they are.
     */
    public void addRepositories(List<String> more) {
        for (String m : more) {
            String r = slash(m);
            if (!repos.contains(r)) {
                repos.add(r);
                versionsMemo.clear();
            }
        }
    }

    private static List<String> withCentral(List<String> extra) {
        List<String> r = new ArrayList<>();
        String central = System.getProperty("jpm.mavenCentral", System.getenv("JPM_MAVEN_CENTRAL"));
        r.add(central != null && !central.isBlank() ? central : CENTRAL);
        r.addAll(extra);
        return r;
    }

    private static String slash(String s) {
        return s.endsWith("/") ? s : s + "/";
    }

    /**
     * The repositories, in the order they are searched when no package prefers one: Maven Central first.
     */
    public List<String> repositories() {
        return List.copyOf(repos);
    }

    /**
     * Searches {@code repository} first for the files of {@code group:artifact} (the one {@code project.lock} says
     * served it), then the other repositories on the same host, then the rest. It is ignored for as long as this one
     * does not search {@code repository}, which {@link #addRepositories} can change.
     */
    public void prefer(String group, String artifact, String repository) {
        preferred.put(group + ":" + artifact, slash(repository));
    }

    /**
     * Searches {@code repository} first for the files of one version, whatever other versions prefer; null is the first
     * repository, which {@code project.lock} does not name.
     */
    public void prefer(String group, String artifact, String version, String repository) {
        String r = repository == null ? repos.getFirst() : slash(repository);
        preferred.put(group + ":" + artifact + ":" + version, r);
        locked.computeIfAbsent(group + ":" + artifact, k -> ConcurrentHashMap.newKeySet()).add(r);
    }

    /**
     * From now on {@link #versions} asks only the servers {@code project.lock} has a module from: every repository on
     * them, as releases and snapshots are often two repositories of one server. It still asks all repositories for a
     * module the lock does not have, and when those servers list no version of it.
     */
    public void askOnlyLockedServers() {
        onlyLockedServers = true;
        versionsMemo.clear();
    }

    private List<String> lockedServers(String group, String artifact) {
        Set<String> from = locked.get(group + ":" + artifact);
        if (!onlyLockedServers || from == null || !repos.containsAll(from)) return repositories();
        Set<String> servers = new HashSet<>();
        for (String r : from) servers.add(origin(r));
        return repos.stream().filter(r -> servers.contains(origin(r))).toList();
    }

    /**
     * The repositories in the order they are searched for the files of {@code group:artifact} (see {@link #prefer}).
     */
    public List<String> order(String group, String artifact) {
        return startingWith(preferred.get(group + ":" + artifact));
    }

    private List<String> preferredOrder(String group, String artifact, String version) {
        String first = preferred.get(group + ":" + artifact + ":" + version);
        return first != null && repos.contains(first) ? startingWith(first) : order(group, artifact);
    }

    private List<String> startingWith(String first) {
        if (first == null || !repos.contains(first)) return repos;
        List<String> out = new ArrayList<>();
        out.add(first);
        String origin = origin(first);
        for (String r : repos)
            if (!r.equals(first) && origin(r).equals(origin)) out.add(r);
        for (String r : repos)
            if (!out.contains(r)) out.add(r);
        return out;
    }

    /**
     * {@link #order(String, String)}, with the repositories known not to have the version's POM last: they do not have
     * its other files either, so asking them first would be a request for nothing.
     */
    private List<String> order(String group, String artifact, String version) {
        List<String> all = preferredOrder(group, artifact, version);
        if (all.size() == 1) return all;
        Set<String> absent = Origins.read(local(group, artifact, version, null, "pom")).absent();
        if (absent.isEmpty()) return all;
        List<String> out = new ArrayList<>();
        for (String r : all)
            if (!absent.contains(r)) out.add(r);
        for (String r : all)
            if (absent.contains(r)) out.add(r);
        return out;
    }

    private static String origin(String url) {
        try {
            URI u = URI.create(url);
            return u.getScheme() + "://" + u.getAuthority();
        } catch (IllegalArgumentException e) {
            return url;
        }
    }

    /**
     * The repository this project gets a cached file from: the first one, in the order it is searched, that is known to
     * serve it; null if none is known to.
     */
    public String servedBy(String group, String artifact, String version, String classifier, String ext) {
        Origins o = Origins.read(local(group, artifact, version, classifier, ext));
        for (String r : preferredOrder(group, artifact, version))
            if (o.served().contains(r)) return r;
        return null;
    }

    /**
     * What is known about which repositories serve a cached file, kept next to it in a {@code .from} file, one
     * repository per line: those that serve it, and with a leading {@code -} those that answered that they do not. The
     * cache is shared by every project, so a file one project downloaded is used by another only once one of that
     * project's own repositories is known to serve it.
     */
    private record Origins(Set<String> served, Set<String> absent) {
        static Origins read(Path local) {
            Origins o = new Origins(new LinkedHashSet<>(), new LinkedHashSet<>());
            Path from = fromFile(local);
            if (!Files.isRegularFile(from)) return o;
            for (String line : Fs.read(from).split("\\R")) {
                String l = line.strip();
                if (l.startsWith("-")) o.absent.add(l.substring(1));
                else if (!l.isEmpty()) o.served.add(l);
            }
            return o;
        }

        Origins with(String repo, boolean serves) {
            (serves ? served : absent).add(repo);
            (serves ? absent : served).remove(repo);
            return this;
        }

        void write(Path local) {
            StringBuilder b = new StringBuilder();
            for (String r : served) b.append(r).append('\n');
            for (String r : absent) b.append('-').append(r).append('\n');
            Fs.write(fromFile(local), b.toString());
        }
    }

    private static Path fromFile(Path local) {
        return local.resolveSibling(local.getFileName() + ".from");
    }

    /**
     * Whether to fetch {@code maven-metadata.xml} again even when the cached copy is fresh: once, whatever this
     * instance has asked for itself is not asked for again.
     */
    public void setRefreshMetadata(boolean b) {
        this.metadataAge = b ? Duration.ZERO : METADATA_TTL;
    }

    /**
     * Fetches {@code maven-metadata.xml} again when the cached copy is older than ten minutes, for commands that look
     * for the newest version but may run many times in a row.
     */
    public void useRecentMetadata() {
        this.metadataAge = RECENTLY;
    }

    private boolean refreshing() {
        return metadataAge.isZero();
    }

    /**
     * The download cache, {@code ~/.jpm/repository}.
     */
    public Path cacheDir() {
        return cache;
    }

    /**
     * The path of a file in Maven's repository layout.
     */
    public static String path(String group, String artifact, String version, String classifier, String ext) {
        return group.replace('.', '/') + "/" + artifact + "/" + version + "/" + artifact + "-" + version
                + (classifier == null || classifier.isEmpty() ? "" : "-" + classifier) + "." + ext;
    }

    /**
     * Where a file is in the cache, whether it is there or not.
     */
    public Path local(String group, String artifact, String version, String classifier, String ext) {
        return cache.resolve(path(group, artifact, version, classifier, ext));
    }

    private static final Pattern TIMESTAMPED = Pattern.compile("(.+)-\\d{8}\\.\\d{6}-\\d+");

    /**
     * 0.1-SNAPSHOT for the timestamped snapshot 0.1-20240720.200737-2; null for other versions.
     */
    static String snapshotBase(String version) {
        Matcher m = TIMESTAMPED.matcher(version);
        return m.matches() ? m.group(1) + "-SNAPSHOT" : null;
    }

    /**
     * Why the last {@link #fetch} of a file found nothing although a repository could not be asked, by cache path.
     */
    private final ConcurrentHashMap<Path, String> failures = new ConcurrentHashMap<>();

    /**
     * Repositories that failed (a server error, a rate limit, a timeout, no connection), with why and when: they are
     * not asked again for {@link #DOWN_FOR}, so a repository that is down costs one wait, not one per file. Shared by
     * every instance, since one command resolves the project and each extension with its own; long-running commands
     * (the protocol server, {@code jpm dev}) ask again once the time is up.
     */
    private static final ConcurrentHashMap<String, Down> DOWN = new ConcurrentHashMap<>();

    private static final Duration DOWN_FOR = Duration.ofMinutes(10);

    private record Down(String why, Instant since) {
    }

    /**
     * For tests: forgets the repositories that failed, as a new run of jpm does.
     */
    static void forgetFailedRepositories() {
        DOWN.clear();
    }

    private String repoOf(String url) {
        String best = null;
        for (String r : repos)
            if (url.startsWith(r) && (best == null || r.length() > best.length())) best = r;
        return best;
    }

    private String skipped(String url) {
        String r = repoOf(url);
        Down d = r == null ? null : DOWN.get(r);
        if (d == null) return null;
        if (d.since().plus(DOWN_FOR).isBefore(Instant.now())) {
            DOWN.remove(r, d);
            return null;
        }
        Log.debug("skipping " + url + ": " + r + " failed earlier");
        return url + " was not asked: " + r + " failed earlier (" + d.why() + ")";
    }

    private void failed(String url, String why) {
        String r = repoOf(url);
        if (r != null && DOWN.putIfAbsent(r, new Down(why, Instant.now())) == null) {
            Log.warn(r + " is not answering (" + why + "); jpm does not ask it again for " + DOWN_FOR.toMinutes()
                    + " minutes");
        }
    }

    private static boolean repositoryDown(int status) {
        return status == 429 || status >= 500;
    }

    /**
     * One lock per cache path, so a file is downloaded and checked once and nobody gets it before it is checked.
     */
    private static final ConcurrentHashMap<Path, Object> FETCHING = new ConcurrentHashMap<>();

    /**
     * Fetches a file into the cache, returning null if no repository has it. "Not found" is remembered
     * (in a {@code .missing} file) for each repository that answered 404 or 410: a rate limit, a server error,
     * a refusal or a network error is not proof the file does not exist, so the next run asks that repository again.
     */
    public Path fetch(String group, String artifact, String version, String classifier, String ext) {
        Path local = local(group, artifact, version, classifier, ext);
        synchronized (FETCHING.computeIfAbsent(local, k -> new Object())) {
            return fetch(local, group, artifact, version, classifier, ext);
        }
    }

    private Path fetch(Path local, String group, String artifact, String version, String classifier, String ext) {
        if (Files.exists(local)) return cached(local, group, artifact, version, classifier, ext);
        Path missing = local.resolveSibling(local.getFileName() + ".missing");
        Set<String> known = Files.exists(missing) ? Set.copyOf(Fs.read(missing).lines().toList()) : Set.of();
        if (!refreshing() && known.containsAll(repos)) return null;
        List<String> problems = new ArrayList<>();
        Set<String> absent = new LinkedHashSet<>();
        for (String repo : order(group, artifact, version)) {
            if (!refreshing() && known.contains(repo)) {
                absent.add(repo);
                continue;
            }
            int before = problems.size();
            if (locate(repo, local, group, artifact, version, classifier, ext, true, problems)) {
                Origins o = Origins.read(local);
                for (String a : absent) o.with(a, false);
                o.with(repo, true).write(local);
                return local;
            }
            if (problems.size() == before && answers(repo)) absent.add(repo);
        }
        if (!offline && !absent.isEmpty()) {
            Set<String> all = new LinkedHashSet<>(known);
            if (refreshing()) all.removeAll(repos);
            all.addAll(absent);
            if (!all.equals(known)) Fs.write(missing, String.join("\n", all));
        }
        if (problems.isEmpty()) {
            failures.remove(local);
        } else {
            failures.put(local, String.join("; ", problems));
            Log.debug("not caching a miss of every repository for " + path(group, artifact, version, classifier, ext)
                    + ": " + String.join("; ", problems));
        }
        return null;
    }

    /**
     * A file already in the cache, if one of this project's repositories serves it: the first, in the order a download
     * would ask them, that is known to, or that says so when asked (a HEAD request, nothing is downloaded again). What
     * the repositories answer is kept in the {@code .from} file, so each is asked once. Offline, the cache is used as is.
     */
    private Path cached(Path local, String group, String artifact, String version, String classifier, String ext) {
        if (offline) return local;
        Origins o = Origins.read(local);
        List<String> problems = new ArrayList<>();
        boolean changed = false;
        Path found = null;
        for (String repo : order(group, artifact, version)) {
            if (o.served().contains(repo)) {
                found = local;
                break;
            }
            if (o.absent().contains(repo)) continue;
            int before = problems.size();
            if (locate(repo, local, group, artifact, version, classifier, ext, false, problems)) {
                o.with(repo, true);
                changed = true;
                found = local;
                break;
            }
            if (problems.size() == before) {
                o.with(repo, false);
                changed = true;
            }
        }
        if (changed) o.write(local);
        if (found == null) {
            if (problems.isEmpty()) failures.remove(local);
            else failures.put(local, String.join("; ", problems));
            Log.debug("the cached " + local + " is not served by " + String.join(", ", repos));
        }
        return found;
    }

    private boolean answers(String repo) {
        return !offline || repo.startsWith("file:");
    }

    /**
     * Whether {@code repo} has the file, under its own name or, for a snapshot, its timestamped one: downloaded to
     * {@code local} and checked when {@code download}, else only asked about.
     */
    private boolean locate(
            String repo,
            Path local,
            String group,
            String artifact,
            String version,
            String classifier,
            String ext,
            boolean download,
            List<String> problems
    ) {
        if (ask(repo + path(group, artifact, version, classifier, ext), local, download, problems)) return true;
        if (version.endsWith("-SNAPSHOT")) {
            String timestamped = snapshotVersion(repo, group, artifact, version, classifier, ext, problems);
            if (timestamped != null
                    && ask(
                            repo + file(group, artifact, version, timestamped, classifier, ext),
                            local,
                            download,
                            problems
                    )) {
                return true;
            }
        }
        String base = snapshotBase(version);
        return base != null
                && ask(repo + file(group, artifact, base, version, classifier, ext), local, download, problems);
    }

    private static String file(
            String group,
            String artifact,
            String dir,
            String version,
            String classifier,
            String ext
    ) {
        return group.replace('.', '/') + "/" + artifact + "/" + dir + "/" + artifact + "-" + version
                + (classifier == null || classifier.isEmpty() ? "" : "-" + classifier) + "." + ext;
    }

    private boolean ask(String url, Path local, boolean download, List<String> problems) {
        Result r;
        if (download) {
            r = download(url, local);
        } else {
            Released h = lastModified(url);
            r = new Result(h.found(), h.problem());
        }
        if (r.problem() != null) problems.add(r.problem());
        if (r.found() && download) verified(url, local, r.checksums());
        return r.found();
    }

    /**
     * The checksums a repository may publish next to a file, strongest first (ADR 0017).
     */
    private static final List<String> CHECKSUMS = List.of("sha512", "sha256", "sha1");

    /**
     * The headers in which repositories send a file's checksum with the file, before the name of the algorithm: Maven
     * Central and Artifactory, and Google's mirror of Maven Central.
     */
    private static final List<String> CHECKSUM_HEADERS = List.of("x-checksum-", "x-goog-meta-checksum-");

    /**
     * The checksum each repository last published for a file: asked for first, since most publish the same for all.
     */
    private final ConcurrentHashMap<String, String> published = new ConcurrentHashMap<>();

    private List<String> checksumsOf(String url) {
        String last = url.startsWith("file:") ? null : published.get(String.valueOf(repoOf(url)));
        if (last == null) return CHECKSUMS;
        List<String> out = new ArrayList<>(List.of(last));
        for (String c : CHECKSUMS)
            if (!c.equals(last)) out.add(c);
        return out;
    }

    private static Map<String, String> checksums(HttpResponse<?> response) {
        Map<String, String> out = new HashMap<>();
        for (String algorithm : CHECKSUMS) {
            for (String header : CHECKSUM_HEADERS) {
                response.headers()
                        .firstValue(header + algorithm)
                        .map(v -> v.strip().toLowerCase(Locale.ROOT))
                        .filter(v -> v.matches(CHECKSUM))
                        .ifPresent(v -> out.putIfAbsent(algorithm, v));
            }
        }
        return out;
    }

    private static final String CHECKSUM = "[0-9a-f]{40,128}";

    /**
     * Says which SHA-256 a file has, from {@code project.lock}: a download that matches it needs no checksum from the
     * repository, which saves a request for each file. One that does not match is checked as if nothing were known.
     */
    public void pin(String group, String artifact, String version, String classifier, String ext, String sha256) {
        if (sha256 != null) pinned.put(local(group, artifact, version, classifier, ext), sha256);
    }

    /**
     * {@code local}, just downloaded from {@code url}, checked against the strongest checksum the repository sent with
     * it, else against one it publishes next to it; a file that does not match is deleted and fails. A repository that
     * publishes none is trusted, and the lockfile then pins what was downloaded.
     */
    private void verified(String url, Path local, Map<String, String> sent) {
        String locked = pinned.get(local);
        if (locked != null && locked.equals(Hash.sha256(local))) {
            Log.debug("verified " + url + " (project.lock)");
            return;
        }
        for (String algorithm : CHECKSUMS) {
            String checksum = sent.get(algorithm);
            if (checksum == null) continue;
            matches(url, local, algorithm, checksum);
            return;
        }
        for (String algorithm : checksumsOf(url)) {
            Path sum =
                    local.resolveSibling(local.getFileName() + "." + algorithm + "." + UUID.randomUUID() + ".download");
            Result r = download(url + "." + algorithm, sum);
            if (!r.found()) continue;
            String checksum;
            try {
                checksum = Fs.read(sum).strip().split("\\s+")[0].toLowerCase(Locale.ROOT);
            } finally {
                try {
                    Files.deleteIfExists(sum);
                } catch (IOException ignored) {
                }
            }
            if (!checksum.matches(CHECKSUM)) {
                Log.debug(url + "." + algorithm + " is not a checksum; ignoring it");
                continue;
            }
            String repo = repoOf(url);
            if (repo != null) published.put(repo, algorithm);
            matches(url, local, algorithm, checksum);
            return;
        }
        Log.debug(url + " has no published checksum");
    }

    private static void matches(String url, Path local, String algorithm, String published) {
        String actual = Hash.of(algorithm, local);
        if (!actual.equals(published)) {
            try {
                Files.deleteIfExists(local);
            } catch (IOException ignored) {
            }
            throw new JpmException("Checksum mismatch for " + url + ":\n  " + algorithm + " published: " + published
                    + "\n  downloaded:       " + actual)
                    .withHint("the download or the repository is corrupt or was tampered with;"
                            + " nothing was kept. Try again, and report it to the repository if it stays");
        }
        Log.debug("verified " + url + " (" + algorithm + ")");
    }

    /**
     * The timestamped version a snapshot repository publishes for {@code version} (e.g. 1.0-SNAPSHOT is
     * 1.0-20250101.120000-3), for the given extension and classifier, or null if the repository has none.
     */
    String snapshotVersion(
            String repo,
            String group,
            String artifact,
            String version,
            String classifier,
            String ext,
            List<String> problems
    ) {
        String rel = group.replace('.', '/') + "/" + artifact + "/" + version + "/maven-metadata.xml";
        Path meta =
                cache.resolve(rel).resolveSibling("maven-metadata-" + Integer.toHexString(repo.hashCode()) + ".xml");
        if (refreshing() || !recent(meta, RECENTLY)) {
            Result r = download(repo + rel, meta);
            if (r.problem() != null) problems.add(r.problem());
            if (!r.found()) return null;
        }
        return snapshotVersion(Fs.read(meta), version, classifier, ext);
    }

    static String snapshotVersion(String metadata, String version, String classifier, String ext) {
        String cls = classifier == null ? "" : classifier;
        Matcher sv = Pattern.compile("<snapshotVersion>(.*?)</snapshotVersion>", Pattern.DOTALL).matcher(metadata);
        String found = null;
        while (sv.find()) {
            String block = sv.group(1);
            String e = tag(block, "extension"), c = tag(block, "classifier"), v = tag(block, "value");
            if (v != null && ext.equals(e) && cls.equals(c == null ? "" : c)) found = v;
        }
        if (found != null) return found;
        String ts = tag(metadata, "timestamp"), build = tag(metadata, "buildNumber");
        if (ts != null && build != null)
            return version.substring(0, version.length() - "SNAPSHOT".length()) + ts + "-" + build;
        return null;
    }

    private static String tag(String xml, String name) {
        Matcher m = Pattern.compile("<" + name + ">\\s*([^<]*?)\\s*</" + name + ">").matcher(xml);
        return m.find() ? m.group(1) : null;
    }

    /**
     * A file in the cache, downloaded first if needed; fails when no repository has it (ADR 0005).
     */
    public Path require(String group, String artifact, String version, String classifier, String ext) {
        Path p = fetch(group, artifact, version, classifier, ext);
        if (p == null) {
            String failure = failures.get(local(group, artifact, version, classifier, ext));
            if (failure != null) {
                throw new JpmException("Could not download " + group + ":" + artifact + ":" + version
                        + (classifier != null ? ":" + classifier : "") + " (" + ext + "): " + failure)
                        .withHint(networkHint(failure));
            }
            throw new JpmException("Could not find " + group + ":" + artifact + ":" + version
                    + (classifier != null ? ":" + classifier : "") + " (" + ext
                    + ") in " + (offline ? "the cache" : String.join(", ", repos)) + (offline ? " (offline)" : ""))
                    .withHint(offline ? Fs.offlineHint() : elsewhere(group, artifact));
        }
        return p;
    }

    private static String networkHint(String problems) {
        return problems.contains(LOGIN) || problems.contains(CREDENTIALS)
                ? null
                : "this looks like a network or repository problem, not a missing artifact: try again";
    }

    private static final String LOGIN = "; if the repository needs a login, set ";
    private static final String CREDENTIALS = "; check JPM_REPO_";

    private static String elsewhere(String group, String artifact) {
        return "if it is published elsewhere, add that repository: `jpm add -r <url> " + group + ":" + artifact
                + "`, or list it in \"repositories\" in project.jsonc";
    }

    /**
     * When a version was published (ADR 0018): the {@code Last-Modified} time the first repository that has its POM
     * sends for it, or the POM's modification time in a {@code file:} repository. Kept in the cache next to the POM.
     * Empty when no repository says; throws when none could be asked.
     */
    public Optional<Instant> released(String group, String artifact, String version) {
        Path stamp =
                local(group, artifact, version, null, "pom").resolveSibling(artifact + "-" + version + ".pom.released");
        if (Files.isRegularFile(stamp)) {
            String t = Fs.read(stamp).strip();
            return t.equals("unknown") ? Optional.empty() : Optional.of(Instant.parse(t));
        }
        String rel = path(group, artifact, version, null, "pom");
        List<String> problems = new ArrayList<>();
        for (String repo : repos) {
            Released r = lastModified(repo + rel);
            if (r.problem() != null) {
                problems.add(r.problem());
                continue;
            }
            if (!r.found()) continue;
            Fs.write(stamp, r.time() == null ? "unknown" : r.time().toString());
            return Optional.ofNullable(r.time());
        }
        if (!problems.isEmpty()) {
            throw new JpmException("Could not learn when " + group + ":" + artifact + " " + version
                    + " was released: " + String.join("; ", problems));
        }
        return Optional.empty();
    }

    private record Released(boolean found, Instant time, String problem) {
    }

    private Released lastModified(String url) {
        String invalid = Http.invalid(url);
        if (invalid != null) return new Released(false, null, url + " is not a URL: " + invalid);
        if (url.startsWith("file:")) {
            try {
                Path src = Path.of(URI.create(url));
                if (!Files.isRegularFile(src)) return new Released(false, null, null);
                return new Released(
                        true,
                        Files.getLastModifiedTime(src).toInstant().truncatedTo(ChronoUnit.SECONDS),
                        null
                );
            } catch (IOException | IllegalArgumentException e) {
                return new Released(false, null, url + ": " + e.getMessage());
            }
        }
        if (offline) return new Released(false, null, "offline");
        String skip = skipped(url);
        if (skip != null) return new Released(false, null, skip);
        Log.debug("HEAD " + url);
        try (Connections.Slot ignored = Connections.open()) {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofMinutes(2))
                    .header("User-Agent", "jpm")
                    .method("HEAD", HttpRequest.BodyPublishers.noBody());
            String auth = Credentials.authorization(url);
            if (auth != null) b.header("Authorization", auth);
            HttpResponse<Void> resp = Http.client().send(b.build(), HttpResponse.BodyHandlers.discarding());
            int status = resp.statusCode();
            if (status == 404 || status == 410) return new Released(false, null, null);
            if (repositoryDown(status)) failed(url, "HTTP " + status);
            if (status != 200) return new Released(false, null, url + " answered HTTP " + status);
            Instant time = resp.headers()
                    .firstValue("Last-Modified")
                    .map(MavenRepo::httpDate)
                    .orElse(null);
            return new Released(true, time, null);
        } catch (IOException e) {
            String why = Reasons.reason(e);
            failed(url, why);
            return new Released(false, null, url + ": " + why);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new JpmException("Interrupted");
        }
    }

    private static Instant httpDate(String value) {
        try {
            return ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    /**
     * All published versions of a module, from maven-metadata.xml; see {@link #askOnlyLockedServers}.
     */
    public List<Version> versions(String group, String artifact) {
        List<String> servers = lockedServers(group, artifact);
        if (servers.size() < repos.size()) {
            List<Version> found = versions(group + ":" + artifact + " locked", () -> {
                List<Version> out = list(servers, group, artifact, true).versions();
                out.sort(null);
                return out;
            });
            if (!found.isEmpty()) return found;
        }
        return versionsEverywhere(group, artifact);
    }

    /**
     * All published versions of a module in every repository, whatever {@link #askOnlyLockedServers} says.
     */
    public List<Version> versionsEverywhere(String group, String artifact) {
        return versions(group + ":" + artifact, () -> loadVersions(group, artifact));
    }

    private List<Version> versions(String id, Callable<List<Version>> load) {
        FutureTask<List<Version>> mine = new FutureTask<>(load);
        FutureTask<List<Version>> loading = versionsMemo.putIfAbsent(id, mine);
        if (loading == null) {
            loading = mine;
            mine.run();
        }
        try {
            return loading.get();
        } catch (ExecutionException e) {
            versionsMemo.remove(id, loading);
            throw e.getCause() instanceof RuntimeException r ? r : new JpmException(String.valueOf(e.getCause()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new JpmException("Interrupted");
        }
    }

    /**
     * The published versions of a module that jpm has cached, however old the cache is, without asking a repository;
     * empty when it never asked for the module's versions.
     */
    public List<Version> cachedVersions(String group, String artifact) {
        List<Version> out = new ArrayList<>();
        for (String repo : repos) listed(metadata(repo, group, artifact), out);
        out.sort(null);
        return out;
    }

    private Path metadata(String repo, String group, String artifact) {
        return cache.resolve(group.replace('.', '/') + "/" + artifact
                + "/maven-metadata-" + Integer.toHexString(repo.hashCode()) + ".xml");
    }

    private static void listed(Path metadata, List<Version> out) {
        if (!Files.exists(metadata)) return;
        Matcher m = Pattern.compile("<version>\\s*([^<\\s]+)\\s*</version>").matcher(Fs.read(metadata));
        while (m.find()) {
            Version v = Version.of(m.group(1));
            if (!out.contains(v)) out.add(v);
        }
    }

    private List<Version> loadVersions(String group, String artifact) {
        Listing l = list(repositories(), group, artifact, false);
        if (l.versions().isEmpty() && l.skipped()) l = list(repositories(), group, artifact, true);
        List<Version> out = l.versions();
        if (out.isEmpty()) {
            if (!l.problems().isEmpty()) {
                String problems = String.join("; ", l.problems());
                throw new JpmException("Could not list the versions of " + group + ":" + artifact + ": " + problems)
                        .withHint(networkHint(problems));
            }
            JpmException e = new JpmException("Could not find " + group + ":" + artifact
                    + " in " + String.join(", ", repos) + (offline ? " (offline)" : ""));
            throw e.withHint(offline ? Fs.offlineHint() : elsewhere(group, artifact));
        }
        out.sort(null);
        return out;
    }

    /**
     * What the repositories list for a module; {@code skipped} when one was not asked because it had no such module
     * less than {@link #METADATA_TTL} ago.
     */
    private record Listing(List<Version> versions, List<String> problems, boolean skipped) {
    }

    /**
     * Asks each of these repositories whose answer is too old, or, with {@code absentToo}, was that it does not have the module,
     * several at a time.
     */
    private Listing list(List<String> searched, String group, String artifact, boolean absentToo) {
        boolean skipped = false;
        List<String> ask = new ArrayList<>();
        for (String repo : searched) {
            Path local = metadata(repo, group, artifact);
            if (offline || fresh(local) || refreshing() && asked.contains(local)) continue;
            if (!absentToo && fresh(absent(local))) skipped = true;
            else ask.add(repo);
        }
        List<Version> out = new ArrayList<>();
        List<String> problems = new ArrayList<>();
        for (Result r : askForVersions(ask, group, artifact))
            if (r.problem() != null) problems.add(r.problem());
        for (String repo : searched) listed(metadata(repo, group, artifact), out);
        return new Listing(out, problems, skipped);
    }

    private List<Result> askForVersions(List<String> ask, String group, String artifact) {
        if (ask.isEmpty()) return List.of();
        if (ask.size() == 1) return List.of(askForVersions(ask.getFirst(), group, artifact));
        List<Result> out = new ArrayList<>();
        ExecutorService pool = Executors.newFixedThreadPool(Math.min(LISTERS, ask.size()));
        try {
            List<Future<Result>> answers = new ArrayList<>();
            for (String repo : ask) answers.add(pool.submit(() -> askForVersions(repo, group, artifact)));
            for (Future<Result> f : answers) out.add(f.get());
        } catch (ExecutionException e) {
            throw e.getCause() instanceof RuntimeException re ? re : new JpmException(String.valueOf(e.getCause()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new JpmException("Interrupted");
        } finally {
            pool.shutdownNow();
        }
        return out;
    }

    private Result askForVersions(String repo, String group, String artifact) {
        Path local = metadata(repo, group, artifact);
        Result r = download(repo + group.replace('.', '/') + "/" + artifact + "/maven-metadata.xml", local);
        if (r.problem() == null) asked.add(local);
        if (!r.found() && r.problem() == null && !repo.startsWith("file:")) Fs.write(absent(local), "");
        return r;
    }

    private static Path absent(Path local) {
        return local.resolveSibling(local.getFileName() + ".missing");
    }

    private boolean fresh(Path file) {
        return !refreshing() && recent(file, metadataAge);
    }

    private static boolean recent(Path file, Duration age) {
        try {
            return Files.exists(file) && Files.getLastModifiedTime(file).toInstant().plus(age).isAfter(Instant.now());
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * The outcome of asking one repository for one file: {@code found}, or not found with {@code problem}
     * null when the repository said so (404 or 410), or not found with a problem when it could not tell
     * (refused, rate limited, failing, unreachable). {@code checksums} are those the repository sent with the file, by
     * algorithm.
     */
    record Result(boolean found, String problem, Map<String, String> checksums) {
        Result(boolean found, String problem) {
            this(found, problem, Map.of());
        }

        static final Result FOUND = new Result(true, null);
        static final Result ABSENT = new Result(false, null);
    }

    private HttpResponse<InputStream> send(String url, String auth) throws IOException, InterruptedException {
        if (auth == null) return Http.client().send(request(url, null), HttpResponse.BodyHandlers.ofInputStream());
        HttpClient manual = Http.clientWithoutRedirects();
        String at = url;
        for (int hops = 0; ; hops++) {
            HttpResponse<InputStream> resp = manual.send(request(at, auth), HttpResponse.BodyHandlers.ofInputStream());
            int s = resp.statusCode();
            if (s != 301 && s != 302 && s != 303 && s != 307 && s != 308 || hops == 10) return resp;
            String location = resp.headers().firstValue("Location").orElse(null);
            resp.body().close();
            if (location == null) return resp;
            String next = URI.create(at).resolve(location).toString();
            if (!Credentials.sameOrigin(url, next)) auth = null;
            Log.debug("redirected to " + next + (auth == null ? " (without credentials)" : ""));
            if (auth == null) return Http.client().send(request(next, null), HttpResponse.BodyHandlers.ofInputStream());
            at = next;
        }
    }

    private static boolean isPage(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            return in.read() == '<';
        }
    }

    private static HttpRequest request(String url, String auth) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofMinutes(2))
                .header("User-Agent", "jpm")
                .GET();
        if (auth != null) b.header("Authorization", auth);
        return b.build();
    }

    private Result download(String url, Path target) {
        String invalid = Http.invalid(url);
        if (invalid != null) return new Result(false, url + " is not a URL: " + invalid);
        if (url.startsWith("file:")) {
            try {
                Path src = Path.of(URI.create(url));
                if (!Files.isRegularFile(src)) return Result.ABSENT;
                Files.createDirectories(target.getParent());
                Path tmp = Files.createTempFile(target.getParent(), target.getFileName().toString(), ".part");
                Files.copy(src, tmp, StandardCopyOption.REPLACE_EXISTING);
                Fs.replace(tmp, target);
                return Result.FOUND;
            } catch (IOException | IllegalArgumentException e) {
                throw e instanceof IOException io
                        ? JpmException.io("Could not read " + url, io)
                        : new JpmException("Could not read " + url + ": " + e.getMessage());
            }
        }
        if (offline) return Result.ABSENT;
        String skip = skipped(url);
        if (skip != null) return new Result(false, skip);
        Log.debug("GET " + url);
        try (Connections.Slot ignored = Connections.open()) {
            String auth = Credentials.authorization(url);
            HttpResponse<InputStream> resp = send(url, auth);
            int status = resp.statusCode();
            if (status == 200) {
                Files.createDirectories(target.getParent());
                Path tmp = Files.createTempFile(target.getParent(), target.getFileName().toString(), ".part");
                try (InputStream in = resp.body()) {
                    Files.copy(in, tmp, StandardCopyOption.REPLACE_EXISTING);
                } catch (IOException e) {
                    Files.deleteIfExists(tmp);
                    throw e;
                }
                if (url.endsWith(".jar") && isPage(tmp)) {
                    Files.deleteIfExists(tmp);
                    return new Result(
                            false,
                            url + " answered with a web page, perhaps a login page, instead of the jar"
                    );
                }
                Fs.replace(tmp, target);
                return new Result(true, null, checksums(resp));
            }
            resp.body().close();
            if (status == 404 || status == 410) return Result.ABSENT;
            if ((status == 401 || status == 403) && Credentials.prefix(url) != null) {
                String p = Credentials.prefix(url);
                return new Result(
                        false,
                        url + " answered HTTP " + status
                                + (auth == null
                                        ? LOGIN + p + "_USERNAME and " + p + "_PASSWORD (or " + p + "_TOKEN)"
                                        : "; check " + p + "_USERNAME and _PASSWORD (or _TOKEN)")
                );
            }
            if (repositoryDown(status)) failed(url, "HTTP " + status);
            return new Result(false, url + " answered HTTP " + status);
        } catch (IOException e) {
            Log.debug("download failed: " + e);
            if (Reasons.local(e)) throw JpmException.io("Could not save " + url + " to " + target, e);
            String why = Reasons.reason(e);
            failed(url, why);
            return new Result(false, url + ": " + why);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new JpmException("Interrupted");
        }
    }
}
