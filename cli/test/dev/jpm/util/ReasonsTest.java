package dev.jpm.util;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.net.ssl.SSLHandshakeException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.http.HttpTimeoutException;
import java.nio.channels.UnresolvedAddressException;
import java.nio.charset.MalformedInputException;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileSystemException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ReasonsTest {
    @Test
    void aFileFailureSaysWhyInsteadOfRepeatingTheFile() {
        assertEquals(
                "Could not read a.txt: no such file or folder",
                JpmException.io("Could not read a.txt", new NoSuchFileException("a.txt")).getMessage()
        );
        String file = Path.of("src", "a.txt").toString();
        assertEquals(
                "Could not copy src: permission denied (" + file + ")",
                JpmException.io("Could not copy src", new AccessDeniedException(file)).getMessage()
        );
        assertEquals(
                "Could not write a.txt: permission denied",
                JpmException.io("Could not write a.txt", new AccessDeniedException("a.txt.123.tmp")).getMessage()
        );
        assertEquals(
                "Could not read a.txt: it is not UTF-8 text",
                JpmException.io("Could not read a.txt", new MalformedInputException(1)).getMessage()
        );
    }

    @Test
    void theCauseIsKeptForVerbose() {
        IOException cause = new NoSuchFileException("a.txt");
        assertSame(cause, JpmException.io("Could not read a.txt", cause).getCause());
    }

    @Test
    void aFullDiskPointsAtTheCaches() {
        FileSystemException full = new FileSystemException("a.txt", null, "No space left on device");
        assertTrue(JpmException.io("Could not write a.txt", full).hint().contains("jpm cache clean"));
        assertTrue(Reasons.local(full));
        assertTrue(Reasons.local(new IOException("No space left on device")));
        assertFalse(Reasons.local(new ConnectException()));
    }

    @Test
    void jpmsOwnFolderMustBeWritable() {
        AccessDeniedException own = new AccessDeniedException(Fs.home().resolve("repository/a.jar").toString());
        assertTrue(JpmException.io("Could not write it", own).hint().contains(Fs.home().toString()));
        assertNull(JpmException.io("Could not write it", new AccessDeniedException("elsewhere.txt")).hint());
    }

    @Test
    void aBrokenJarInTheCacheCanBeDeleted() {
        Path cached = Fs.home().resolve("repository/a.jar");
        assertTrue(JpmException.archive("Could not read", cached, new ZipException("zip END header not found"))
                .hint()
                .startsWith("delete " + cached));
        assertNull(
                JpmException.archive(
                        "Could not read",
                        Path.of("mine.jar"),
                        new ZipException("zip END header not found")
                )
                        .hint()
        );
    }

    @Test
    void aNetworkFailureIsNeverNull() {
        ConnectException unknown = new ConnectException();
        unknown.initCause(new UnresolvedAddressException());
        assertEquals("the host was not found", Reasons.reason(unknown));
        assertEquals("connection refused", Reasons.reason(new ConnectException()));
        assertEquals("no answer in time", Reasons.reason(new HttpTimeoutException("request timed out")));
        SSLHandshakeException untrusted = new SSLHandshakeException(
                "PKIX path building failed: unable to find valid certification path to requested target"
        );
        assertEquals("the server's certificate is not trusted", Reasons.reason(untrusted));
        assertTrue(Reasons.hint(untrusted).contains("SSL_CERT_FILE"));
    }

    @Test
    void aProgramThatDoesNotStartSaysWhy(@TempDir Path dir) {
        String missing = dir.resolve("no-such-program").toString();
        JpmException e = assertThrows(JpmException.class, () -> Exec.inherit(dir, List.of(missing), Map.of()));
        assertTrue(e.getMessage().startsWith("Could not run " + missing + ": "), e.getMessage());
        assertFalse(e.getMessage().contains("Cannot run program"), e.getMessage());
    }

    @Test
    void otherWordsKeepWhereAndWhatToDo() {
        JpmException e = JpmException.at(Path.of("project.jsonc"), 3, "wrong").withHint("fix it");
        JpmException other = e.withMessage("could not add it: wrong");
        assertEquals("project.jsonc:3", other.location());
        assertEquals("fix it", other.hint());
        assertEquals("could not add it: wrong (fix it)", other.summary());
        assertSame(e, e.in(Path.of("other.jsonc"), 1));
        assertEquals(
                "other.jsonc:1",
                new JpmException("wrong").withHint("fix it").in(Path.of("other.jsonc"), 1).location()
        );
    }

    @Test
    void aBadUrlSaysWhereItIsWrong() {
        assertNull(Http.invalid("https://repo.example.com/maven2"));
        assertEquals("illegal character in authority at position 10", Http.invalid("https://a b/"));
    }
}
