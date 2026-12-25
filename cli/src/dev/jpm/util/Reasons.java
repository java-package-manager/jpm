package dev.jpm.util;

import javax.net.ssl.SSLException;
import java.io.EOFException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.UnknownHostException;
import java.net.http.HttpTimeoutException;
import java.nio.channels.UnresolvedAddressException;
import java.nio.charset.CharacterCodingException;
import java.nio.file.AccessDeniedException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystemException;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipException;

/**
 * Says in words why a file, network or process operation failed. An {@link IOException} often has only the file's
 * name as its message, or none at all.
 */
public final class Reasons {
    private Reasons() {
    }

    private static final Pattern PROCESS =
            Pattern.compile("(?s)Cannot run program .*?(?:error=\\d+, (.*)|error: \\d+ \\((.*)\\)\\s*)");

    /**
     * Why it failed, such as {@code permission denied}, in lower case unless the system said it.
     */
    public static String reason(IOException e) {
        String network = network(e);
        if (network != null) return network;
        if (e instanceof CharacterCodingException) return "it is not UTF-8 text";
        if (e instanceof AccessDeniedException) return "permission denied";
        if (e instanceof NoSuchFileException) return "no such file or folder";
        if (e instanceof FileAlreadyExistsException) return "it exists already";
        if (e instanceof DirectoryNotEmptyException) return "the folder is not empty";
        if (e instanceof NotDirectoryException) return "not a folder";
        if (e instanceof FileSystemException f && f.getReason() != null) return f.getReason();
        String m = e.getMessage();
        if (m == null || m.isBlank()) return e.getClass().getSimpleName();
        Matcher p = PROCESS.matcher(m);
        return !p.matches() ? m : p.group(1) != null ? p.group(1) : p.group(2);
    }

    private static String network(IOException e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof UnresolvedAddressException || t instanceof UnknownHostException)
                return "the host was not found";
        }
        if (e instanceof HttpTimeoutException) return "no answer in time";
        if (e instanceof ConnectException) return e.getMessage() == null ? "connection refused" : e.getMessage();
        if (untrusted(e)) return "the server's certificate is not trusted";
        if (e instanceof SSLException) return "no secure connection: " + e.getMessage();
        if (e instanceof EOFException) return "the data ended early";
        return null;
    }

    private static boolean untrusted(IOException e) {
        return e instanceof SSLException
                && String.valueOf(e.getMessage()).contains("unable to find valid certification path");
    }

    /**
     * What to do about it, or null when there is nothing to say that the reason does not.
     */
    public static String hint(IOException e) {
        if (untrusted(e))
            return "if a proxy signs the connections itself, set SSL_CERT_FILE to a PEM file with its certificate";
        if (network(e) != null && !(e instanceof EOFException))
            return "check the network connection and the proxy settings (HTTPS_PROXY, NO_PROXY)";
        String reason = reason(e).toLowerCase();
        if (reason.contains("no space left")
                || reason.contains("not enough space")
                || reason.contains("quota exceeded"))
            return "free some space; `jpm cache size` shows what jpm's caches take, `jpm cache clean` empties them";
        Path file = file(e);
        if (file == null || !file.toAbsolutePath().normalize().startsWith(Fs.home())) return null;
        if (e instanceof AccessDeniedException || reason.contains("read-only file system"))
            return "jpm must be able to write to " + Fs.home() + " (a run with sudo may have made root its owner);"
                    + " JPM_HOME names another folder";
        return null;
    }

    /**
     * Whether it is about this machine's files or disk and not about the network.
     */
    public static boolean local(IOException e) {
        return e instanceof FileSystemException
                || reason(e).toLowerCase().contains("no space left")
                || reason(e).toLowerCase().contains("not enough space");
    }

    static Path file(IOException e) {
        return e instanceof FileSystemException f && f.getFile() != null ? Path.of(f.getFile()) : null;
    }

    /**
     * What to do about a cached file that cannot be read, or null when the file is not one of jpm's or it is intact.
     */
    static String corrupt(Path file, IOException e) {
        return e instanceof ZipException && file.toAbsolutePath().normalize().startsWith(Fs.home())
                ? "delete " + file + " and try again: jpm downloads or builds it again"
                : null;
    }
}
