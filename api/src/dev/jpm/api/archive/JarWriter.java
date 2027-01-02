package dev.jpm.api.archive;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ForkJoinPool;
import java.util.zip.CRC32;

/**
 * Writes a jar or zip file whose bytes depend only on the names, contents and order of its entries: every entry has the
 * time 1980-02-01 00:00, and the compression is jpm's own, since the JDK's gives other bytes with another vendor's zlib.
 *
 * <p>Entries are compressed on several threads and written in the order they were added. An instance is used by one
 * thread.
 *
 * @since 0.37.0
 */
public final class JarWriter implements Closeable {
    private static final int DATE = 2 << 5 | 1, VERSION = 20, VERSION_64 = 45;
    private static final int MOST_WAITING = 64 << 20;
    private static final Executor THREADS =
            ForkJoinPool.getCommonPoolParallelism() > 1 ? ForkJoinPool.commonPool() : Runnable::run;
    private static final byte[] JAR_MARK = {(byte) 0xFE, (byte) 0xCA, 0, 0};

    private record Entry(byte[] name, int flags, int method, long crc, long size, byte[] data) {
    }

    private record Waiting(CompletableFuture<Entry> entry, long bytes) {
    }

    private final OutputStream out;
    private final Set<String> names = new HashSet<>();
    private final Deque<Waiting> waiting = new ArrayDeque<>();
    private final ByteArrayOutputStream directory = new ByteArrayOutputStream();
    private long waitingBytes;
    private long offset;
    private long entries;
    private boolean closed;

    /**
     * Writes to a stream, which {@link #close()} closes.
     *
     * @param out where the file goes
     * @since 0.37.0
     */
    public JarWriter(OutputStream out) {
        this.out = Objects.requireNonNull(out);
    }

    /**
     * Adds a file, after the folders it is in that are not there yet. A manifest that is added first stays the first
     * entry, where {@link java.util.jar.JarInputStream} looks for it.
     *
     * @param name    its path in the jar, with {@code /} between folders
     * @param content its content, which must not change afterwards
     * @throws IOException when it cannot be written, or an entry of that name is there already
     * @since 0.37.0
     */
    public void file(String name, byte[] content) throws IOException {
        if (name.isEmpty() || name.endsWith("/")) throw new IOException("Not a file name: \"" + name + "\"");
        if (names.isEmpty() && name.equals("META-INF/MANIFEST.MF")) names.add("META-INF/");
        for (int i = name.indexOf('/'); i >= 0; i = name.indexOf('/', i + 1)) directory(name.substring(0, i + 1));
        if (!names.add(name)) throw new IOException("Duplicate entry: " + name);
        add(CompletableFuture.supplyAsync(() -> compress(name, content), THREADS), content.length);
    }

    /**
     * Adds a folder, unless it is there already. {@link #file} adds a file's folders by itself.
     *
     * @param name its path in the jar, which ends with {@code /}
     * @throws IOException when it cannot be written
     * @since 0.37.0
     */
    public void directory(String name) throws IOException {
        if (!name.endsWith("/")) throw new IOException("Not a folder name: \"" + name + "\"");
        if (names.add(name)) add(CompletableFuture.completedFuture(compress(name, new byte[0])), 0);
    }

    private void add(CompletableFuture<Entry> entry, long bytes) throws IOException {
        if (closed) throw new IOException("The jar is closed");
        waiting.add(new Waiting(entry, bytes));
        waitingBytes += bytes;
        while (waitingBytes > MOST_WAITING || waiting.size() > 4096) next();
    }

    private static Entry compress(String name, byte[] content) {
        CRC32 crc = new CRC32();
        crc.update(content);
        byte[] encoded = name.getBytes(StandardCharsets.UTF_8);
        int flags = encoded.length == name.length() ? 0 : 1 << 11;
        byte[] packed = content.length == 0 ? content : Deflate.compress(content);
        boolean smaller = packed.length < content.length;
        return new Entry(encoded, flags, smaller ? 8 : 0, crc.getValue(), content.length, smaller ? packed : content);
    }

    private void next() throws IOException {
        Waiting w = waiting.remove();
        waitingBytes -= w.bytes();
        Entry e;
        try {
            e = w.entry().join();
        } catch (CompletionException x) {
            throw new IOException("Could not compress an entry", x.getCause());
        }
        byte[] extra = entries == 0 ? JAR_MARK : new byte[0];
        ByteArrayOutputStream header = new ByteArrayOutputStream(64);
        number(header, 0x04034b50, 4);
        common(header, e, VERSION, extra.length);
        header.writeBytes(e.name());
        header.writeBytes(extra);
        header.writeTo(out);
        out.write(e.data());

        boolean far = offset >= 0xffffffffL;
        number(directory, 0x02014b50, 4);
        number(directory, far ? VERSION_64 : VERSION, 2);
        common(directory, e, far ? VERSION_64 : VERSION, extra.length + (far ? 12 : 0));
        number(directory, 0, 10);
        number(directory, far ? 0xffffffffL : offset, 4);
        directory.writeBytes(e.name());
        directory.writeBytes(extra);
        if (far) {
            number(directory, 1, 2);
            number(directory, 8, 2);
            number(directory, offset, 8);
        }
        offset += header.size() + e.data().length;
        entries++;
    }

    private static void common(ByteArrayOutputStream to, Entry e, int version, int extra) {
        number(to, version, 2);
        number(to, e.flags(), 2);
        number(to, e.method(), 2);
        number(to, 0, 2);
        number(to, DATE, 2);
        number(to, e.crc(), 4);
        number(to, e.data().length, 4);
        number(to, e.size(), 4);
        number(to, e.name().length, 2);
        number(to, extra, 2);
    }

    private static void number(ByteArrayOutputStream to, long value, int bytes) {
        for (int i = 0; i < bytes; i++) to.write(i < 8 ? (int) (value >>> 8 * i) : 0);
    }

    /**
     * Writes what is left and closes the stream.
     */
    @Override
    public void close() throws IOException {
        if (closed) return;
        closed = true;
        try (out) {
            while (!waiting.isEmpty()) next();
            long size = directory.size();
            ByteArrayOutputStream end = new ByteArrayOutputStream(98);
            boolean large = entries >= 0xffff || offset >= 0xffffffffL || size >= 0xffffffffL;
            if (large) {
                number(end, 0x06064b50, 4);
                number(end, 44, 8);
                number(end, VERSION_64, 2);
                number(end, VERSION_64, 2);
                number(end, 0, 8);
                number(end, entries, 8);
                number(end, entries, 8);
                number(end, size, 8);
                number(end, offset, 8);
                number(end, 0x07064b50, 4);
                number(end, 0, 4);
                number(end, offset + size, 8);
                number(end, 1, 4);
            }
            number(end, 0x06054b50, 4);
            number(end, 0, 4);
            number(end, Math.min(entries, 0xffff), 2);
            number(end, Math.min(entries, 0xffff), 2);
            number(end, Math.min(size, 0xffffffffL), 4);
            number(end, Math.min(offset, 0xffffffffL), 4);
            number(end, 0, 2);
            directory.writeTo(out);
            end.writeTo(out);
        }
    }
}
