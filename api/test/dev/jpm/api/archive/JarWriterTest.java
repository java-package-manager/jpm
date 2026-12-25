package dev.jpm.api.archive;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Random;
import java.util.jar.JarFile;
import java.util.jar.JarInputStream;
import java.util.zip.Deflater;
import java.util.zip.Inflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JarWriterTest {
    private static byte[] inflate(byte[] packed, int size) throws Exception {
        Inflater inflater = new Inflater(true);
        try {
            inflater.setInput(packed);
            byte[] out = new byte[size + 1];
            int n = 0;
            while (!inflater.finished()) {
                int more = inflater.inflate(out, n, out.length - n);
                if (more == 0 && !inflater.finished()) throw new IOException("the data ends early");
                n += more;
            }
            assertEquals(packed.length, inflater.getBytesRead(), "nothing after the last block");
            return Arrays.copyOf(out, n);
        } finally {
            inflater.end();
        }
    }

    private static int zlib(byte[] in) {
        Deflater d = new Deflater(Deflater.DEFAULT_COMPRESSION, true);
        try {
            d.setInput(in);
            d.finish();
            byte[] buffer = new byte[1 << 16];
            int n = 0;
            while (!d.finished()) n += d.deflate(buffer);
            return n;
        } finally {
            d.end();
        }
    }

    private static List<byte[]> samples() {
        Random random = new Random(42);
        List<byte[]> out = new ArrayList<>();
        for (int size : new int[]{0, 1, 2, 3, 4, 257, 258, 259, 260, 32767, 32768, 32769, 65535, 65536, 200_000}) {
            out.add(new byte[size]);
            byte[] noise = new byte[size], few = new byte[size], runs = new byte[size];
            random.nextBytes(noise);
            for (int i = 0; i < size; i++) few[i] = (byte) (random.nextInt(4) + 'a');
            for (int i = 0; i < size; i++)
                runs[i] = (byte) (i < 40 || random.nextInt(50) == 0 ? random.nextInt() : runs[i - 40]);
            out.add(noise);
            out.add(few);
            out.add(runs);
        }
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < 60_000; i++)
            text.append("word").append(random.nextInt(3000)).append(i % 9 == 0 ? "\n" : " ");
        out.add(text.toString().getBytes(StandardCharsets.UTF_8));
        byte[] skewed = new byte[500_000];
        for (int i = 0; i < skewed.length; i++)
            skewed[i] = (byte) (Integer.numberOfTrailingZeros(random.nextInt() | 1 << 30) * 7);
        out.add(skewed);
        return out;
    }

    @Test
    void compressesToWhatTheJdkInflates() throws Exception {
        for (byte[] in : samples())
            assertArrayEquals(in, inflate(Deflate.compress(in), in.length), in.length + " bytes");
    }

    @Test
    void compressesAboutAsWellAsZlib() {
        for (byte[] in : samples()) {
            int own = Deflate.compress(in).length, zlib = zlib(in);
            assertTrue(own <= zlib * 1.05 + 16, in.length + " bytes: " + own + " instead of zlib's " + zlib);
        }
    }

    @Test
    void theBytesNeverChange() throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        for (byte[] in : samples()) digest.update(Deflate.compress(in));
        assertEquals(
                "3d888febe3078a758d314a87be0047d4c75ffaf4c7cd344fcc8238de71e0fb26",
                HexFormat.of().formatHex(digest.digest()),
                "another compression writes other jars: raise dev.jpm.build.Jars.FORMAT with it"
        );
    }

    @Test
    void codesStayWithinTheLimit() {
        int[] fibonacci = new int[40];
        fibonacci[0] = fibonacci[1] = 1;
        for (int i = 2; i < fibonacci.length; i++) fibonacci[i] = fibonacci[i - 1] + fibonacci[i - 2];
        int[] lengths = Deflate.lengths(fibonacci, 15);
        assertEquals(15, Arrays.stream(lengths).max().orElseThrow());
        assertEquals(1.0, Arrays.stream(lengths).mapToDouble(l -> Math.pow(2, -l)).sum(), "a complete code");
    }

    @Test
    void theJdkReadsTheJar(@TempDir Path tmp) throws Exception {
        Path file = tmp.resolve("a.jar");
        byte[] text = "hello ".repeat(100).getBytes(StandardCharsets.UTF_8);
        try (JarWriter jar = new JarWriter(Files.newOutputStream(file))) {
            jar.file(
                    "META-INF/MANIFEST.MF",
                    "Manifest-Version: 1.0\r\nMain-Class: a.B\r\n\r\n".getBytes(StandardCharsets.UTF_8)
            );
            jar.file("a/b/text.txt", text);
            jar.file("a/empty", new byte[0]);
            jar.file("a/gr\u00fc\u00dfe.txt", text);
            assertThrows(IOException.class, () -> jar.file("a/empty", text));
        }
        try (JarFile jar = new JarFile(file.toFile())) {
            assertEquals("a.B", jar.getManifest().getMainAttributes().getValue("Main-Class"));
            assertEquals(
                    List.of("META-INF/MANIFEST.MF", "a/", "a/b/", "a/b/text.txt", "a/empty", "a/gr\u00fc\u00dfe.txt"),
                    Collections.list(jar.entries()).stream().map(ZipEntry::getName).toList()
            );
            for (ZipEntry e : Collections.list(jar.entries()))
                assertEquals(LocalDateTime.of(1980, 2, 1, 0, 0), e.getTimeLocal());
            assertArrayEquals(text, jar.getInputStream(jar.getEntry("a/gr\u00fc\u00dfe.txt")).readAllBytes());
            assertTrue(jar.getEntry("a/b/text.txt").getCompressedSize() < 40);
        }
        try (JarInputStream in = new JarInputStream(Files.newInputStream(file))) {
            assertEquals("a.B", in.getManifest().getMainAttributes().getValue("Main-Class"), "as a stream too");
        }
    }

    @Test
    void moreEntriesThanAPlainZipCounts(@TempDir Path tmp) throws Exception {
        Path file = tmp.resolve("many.jar");
        try (JarWriter jar = new JarWriter(Files.newOutputStream(file))) {
            for (int i = 0; i < 70_000; i++) jar.file("f" + i, new byte[]{(byte) i});
        }
        try (ZipFile zip = new ZipFile(file.toFile())) {
            assertEquals(70_000, zip.size());
            assertArrayEquals(new byte[]{(byte) 69_999}, zip.getInputStream(zip.getEntry("f69999")).readAllBytes());
        }
    }

    @Test
    void anEmptyFileIsAZip() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        new JarWriter(out).close();
        assertEquals(22, out.size());
    }
}
