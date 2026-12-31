package dev.jpm.git;

import dev.jpm.DepKey;
import dev.jpm.util.Exec;
import dev.jpm.util.Fs;
import dev.jpm.util.JpmException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Only the commits that are needed are fetched, and only those a branch or tag of the repository leads to. The server
 * here sends any commit it has when asked for it, as GitHub does for those of forks.
 */
class GitRepoTest {
    private static final DepKey KEY = DepKey.parse("github:me/lib");
    @TempDir
    private Path server;

    private String git(String... args) {
        List<String> cmd = new ArrayList<>(List.of(
                "git",
                "-c",
                "user.name=t",
                "-c",
                "user.email=t@example.com",
                "-c",
                "commit.gpgsign=false",
                "-c",
                "tag.gpgsign=false"
        ));
        cmd.addAll(List.of(args));
        return Exec.checked(server, cmd).out().strip();
    }

    private String commit(String text) {
        Fs.write(server.resolve("file.txt"), text);
        git("add", "-A");
        git("commit", "--quiet", "-m", text);
        return git("rev-parse", "HEAD");
    }

    private GitRepo anotherRun() {
        return new GitRepo(KEY, server.toUri().toString());
    }

    private static Path cached(String name) {
        return Fs.home().resolve(name);
    }

    private static int commitsIn(String dir) {
        return Exec.checked(cached(dir), Exec.cmd("git", "rev-list", "--all")).out().split("\n").length;
    }

    @BeforeEach
    void create() {
        git("init", "--quiet", "-b", "main");
        git("config", "uploadpack.allowFilter", "true");
    }

    @AfterEach
    void online() {
        System.clearProperty("jpm.offline");
    }

    @Test
    void aTaggedCommitComesAlone() {
        commit("one");
        String two = commit("two");
        git("tag", "-a", "1.0.0", "-m", "1.0.0");
        commit("three");
        GitRepo repo = anotherRun();
        assertEquals(Map.of("1.0.0", two), repo.tags());
        assertEquals("main", repo.defaultBranch());
        repo.ensureCommit(two);
        assertEquals("two", repo.show(two, "file.txt"));
        assertNull(repo.show(two, "none.txt"));
        assertEquals(1, commitsIn("git-commits/github/me/lib.git"));
        assertFalse(Files.exists(cached("git")));
        assertFalse(Files.exists(cached("git-commits/github/me/lib.history")));

        Path src = repo.checkout(two);
        assertEquals("two", Fs.read(src.resolve("file.txt")));
        assertEquals(two, Exec.checked(src, Exec.cmd("git", "rev-parse", "HEAD")).out().strip());
        assertEquals("", Exec.checked(src, Exec.cmd("git", "status", "--porcelain", "-uno")).out());

        System.setProperty("jpm.offline", "true");
        GitRepo offline = anotherRun();
        offline.ensureCommit(two);
        assertEquals("two", offline.show(two, "file.txt"));
        assertEquals(Map.of("1.0.0", two), offline.tags());
        assertThrows(JpmException.class, offline::tagDates);
    }

    @Test
    void anOlderCommitIsFoundInTheHistoryWithoutFiles() {
        String one = commit("one");
        commit("two");
        GitRepo repo = anotherRun();
        repo.ensureCommit(one);
        assertEquals("one", repo.show(one, "file.txt"));
        assertEquals(1, commitsIn("git-commits/github/me/lib.git"));
        assertEquals(2, commitsIn("git-commits/github/me/lib.history"));
        assertTrue(
                Exec.checked(
                        cached("git-commits/github/me/lib.history"),
                        Exec.cmd("git", "rev-list", "--all", "--objects", "--missing=print")
                )
                        .out()
                        .contains("?")
        );
        assertFalse(Files.exists(cached("git")));
    }

    @Test
    void aCommitThatLeftTheRepositoryIsRefusedAlthoughTheServerSendsIt() {
        commit("one");
        git("switch", "--quiet", "-c", "fork");
        String foreign = commit("foreign");
        git("switch", "--quiet", "main");
        git("branch", "--quiet", "-D", "fork");
        Exec.checked(server, Exec.cmd("git", "init", "--quiet", "--bare", "direct"));
        assertTrue(
                Exec.capture(
                        server.resolve("direct"),
                        Exec.cmd("git", "fetch", "--quiet", "--depth=1", server.toUri().toString(), foreign)
                )
                        .ok()
        );

        GitRepo repo = anotherRun();
        JpmException e = assertThrows(JpmException.class, () -> repo.ensureCommit(foreign));
        assertTrue(e.getMessage().contains("not found in"), e.getMessage());
        assertNull(repo.resolveCommit(foreign));
        assertNull(repo.resolveCommit(foreign.substring(0, 9)));
        assertNull(repo.show(foreign, "file.txt"));
    }

    @Test
    void aCommitOnlyAPullRequestHasComesFromTheMirror() {
        commit("one");
        git("switch", "--quiet", "-c", "pr");
        String pull = commit("pull");
        git("update-ref", "refs/pull/1/head", pull);
        git("switch", "--quiet", "main");
        git("branch", "--quiet", "-D", "pr");
        GitRepo repo = anotherRun();
        repo.ensureCommit(pull);
        assertEquals("pull", repo.show(pull, "file.txt"));
        assertTrue(Files.isDirectory(cached("git/github/me/lib.git")));
        assertEquals("pull", Fs.read(repo.checkout(pull).resolve("file.txt")));
    }

    @Test
    void shortHashes() {
        String one = commit("one");
        String two = commit("two");
        GitRepo repo = anotherRun();
        assertEquals(two, repo.resolveCommit(two.substring(0, 8)));
        assertFalse(Files.exists(cached("git-commits/github/me/lib.history")));
        assertEquals(one, repo.resolveCommit(one.substring(0, 8)));
        assertEquals(one, repo.resolveCommit(one));
        assertNull(repo.resolveCommit("0000000"));
    }

    @Test
    void whenTagsWereMade() {
        commit("one");
        git("tag", "1.0.0");
        git("tag", "-a", "1.1.0", "-m", "1.1.0");
        Map<String, Instant> dates = anotherRun().tagDates();
        assertEquals(2, dates.size());
        assertEquals(Instant.ofEpochSecond(Long.parseLong(git("log", "-1", "--format=%ct"))), dates.get("1.0.0"));
        assertFalse(Files.exists(cached("git")));
    }

    @Test
    void whatIsNewIsFoundAlthoughAnotherRunAskedJustNow() {
        commit("one");
        anotherRun().fetch();
        String two = commit("two");
        git("branch", "new");
        assertTrue(anotherRun().hasBranch("new"));
        String three = commit("three");
        GitRepo repo = anotherRun();
        repo.ensureCommit(three);
        assertEquals("three", repo.show(three, "file.txt"));
        assertEquals(two, repo.branchHead("new"));
    }

    @Test
    void aMirrorOfAnOlderJpmIsUsed() {
        String one = commit("one");
        git("tag", "-a", "1.0.0", "-m", "1.0.0");
        Path mirror = cached("git/github/me/lib.git");
        Fs.mkdirs(mirror.getParent());
        Exec.checked(mirror.getParent(), Exec.cmd("git", "clone", "--quiet", "--mirror", server.toString(), "lib.git"));
        System.setProperty("jpm.offline", "true");
        GitRepo repo = anotherRun();
        repo.ensureCommit(one);
        assertEquals(Map.of("1.0.0", one), repo.tags());
        assertEquals(one, repo.branchHead("main"));
        assertEquals("main", repo.defaultBranch());
        assertEquals("one", Fs.read(repo.checkout(one).resolve("file.txt")));
        System.clearProperty("jpm.offline");
        String two = commit("two");
        GitRepo online = anotherRun();
        assertEquals(two, online.branchHead("main"));
        online.ensureCommit(two);
        assertEquals("two", online.show(two, "file.txt"));
        assertEquals("one", online.show(one, "file.txt"));
    }

    @Test
    void aServerThatIsGone() {
        GitRepo repo = new GitRepo(KEY, server.resolve("nothing").toUri().toString());
        JpmException e = assertThrows(JpmException.class, repo::tags);
        assertTrue(e.getMessage().startsWith("Could not clone "), e.getMessage());
    }
}
