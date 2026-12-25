package dev.jpm.check.impl;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.BitSet;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

public final class ClassFiles {
    private ClassFiles() {
    }

    public static Set<String> referencedClasses(Path classesDir) throws IOException {
        return referencedClasses(classesDir, true);
    }

    public static Set<String> namedClasses(Path classesDir) throws IOException {
        return referencedClasses(classesDir, false);
    }

    private static Set<String> referencedClasses(Path classesDir, boolean calledSignatures) throws IOException {
        Set<String> out = new HashSet<>();
        if (!Files.isDirectory(classesDir)) return out;
        try (Stream<Path> s = Files.walk(classesDir)) {
            for (Path p : (Iterable<Path>) s::iterator) {
                if (!p.toString().endsWith(".class")) continue;
                try (InputStream in = Files.newInputStream(p)) {
                    references(in, out, calledSignatures);
                }
            }
        }
        return out;
    }

    public static Set<String> referencedClassesIn(Path jarOrDir) throws IOException {
        if (Files.isDirectory(jarOrDir)) return referencedClasses(jarOrDir);
        Set<String> out = new HashSet<>();
        if (!Files.isRegularFile(jarOrDir)) return out;
        try (ZipFile z = new ZipFile(jarOrDir.toFile())) {
            for (Enumeration<? extends ZipEntry> e = z.entries(); e.hasMoreElements(); ) {
                ZipEntry entry = e.nextElement();
                if (!entry.getName().endsWith(".class")) continue;
                try (InputStream in = z.getInputStream(entry)) {
                    references(in, out, true);
                }
            }
        }
        return out;
    }

    public static Map<String, String> classesIn(Path jarOrDir) throws IOException {
        Map<String, String> out = new LinkedHashMap<>();
        if (Files.isDirectory(jarOrDir)) {
            try (Stream<Path> s = Files.walk(jarOrDir)) {
                for (Path p : (Iterable<Path>) s::iterator) {
                    String rel = jarOrDir.relativize(p).toString().replace('\\', '/');
                    if (isClass(rel)) out.put(className(rel), rel);
                }
            }
        } else if (Files.isRegularFile(jarOrDir)) {
            try (ZipFile z = new ZipFile(jarOrDir.toFile())) {
                for (Enumeration<? extends ZipEntry> e = z.entries(); e.hasMoreElements(); ) {
                    String name = e.nextElement().getName();
                    if (isClass(name)) out.put(className(name), name);
                }
            }
        }
        return out;
    }

    public static boolean hasEntry(Path jarOrDir, String entry) throws IOException {
        if (Files.isDirectory(jarOrDir)) return Files.exists(jarOrDir.resolve(entry));
        if (!Files.isRegularFile(jarOrDir)) return false;
        try (ZipFile z = new ZipFile(jarOrDir.toFile())) {
            return z.getEntry(entry) != null;
        }
    }

    private static boolean isClass(String entry) {
        return entry.endsWith(".class")
                && !entry.startsWith("META-INF/")
                && !entry.endsWith("module-info.class")
                && !entry.endsWith("package-info.class");
    }

    private static String className(String entry) {
        return entry.substring(0, entry.length() - ".class".length());
    }

    private static void references(InputStream raw, Set<String> out, boolean calledSignatures) throws IOException {
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(raw.readAllBytes()));
        if (in.readInt() != 0xCAFEBABE) return;
        in.readUnsignedShort();
        in.readUnsignedShort();
        int count = in.readUnsignedShort();
        String[] utf8 = new String[count];
        int[] classIndex = new int[count];
        BitSet skipped = new BitSet();
        for (int i = 1; i < count; i++) {
            int tag = in.readUnsignedByte();
            switch (tag) {
                case 1 -> utf8[i] = in.readUTF();
                case 7 -> classIndex[i] = in.readUnsignedShort();
                case 16 -> skipped.set(in.readUnsignedShort());
                case 12 -> {
                    in.readUnsignedShort();
                    skipped.set(in.readUnsignedShort());
                }
                case 8, 19, 20 -> in.readUnsignedShort();
                case 3, 4, 9, 10, 11, 17, 18 -> in.readInt();
                case 5, 6 -> {
                    in.readLong();
                    i++;
                }
                case 15 -> {
                    in.readUnsignedByte();
                    in.readUnsignedShort();
                }
                default -> throw new IOException("unknown constant pool tag " + tag);
            }
        }
        if (calledSignatures) skipped.clear();
        else declaredSignatures(in, skipped);
        for (int i = 1; i < count; i++) {
            if (classIndex[i] != 0 && utf8[classIndex[i]] != null) {
                String n = utf8[classIndex[i]];
                if (n.startsWith("[")) descriptorTypes(n, out);
                else out.add(n);
            }
            if (utf8[i] != null && utf8[i].indexOf(';') >= 0 && !skipped.get(i)) descriptorTypes(utf8[i], out);
        }
    }

    private static void declaredSignatures(DataInputStream in, BitSet skipped) throws IOException {
        in.skipNBytes(6);
        in.skipNBytes(2L * in.readUnsignedShort());
        for (int kind = 0; kind < 2; kind++) {
            int members = in.readUnsignedShort();
            for (int i = 0; i < members; i++) {
                in.skipNBytes(4);
                skipped.clear(in.readUnsignedShort());
                int attributes = in.readUnsignedShort();
                for (int a = 0; a < attributes; a++) {
                    in.skipNBytes(2);
                    in.skipNBytes(Integer.toUnsignedLong(in.readInt()));
                }
            }
        }
    }

    private static void descriptorTypes(String s, Set<String> out) {
        for (int at = s.indexOf('L'); at >= 0; at = s.indexOf('L', at)) {
            int i = at + 1, segment = i, segments = 0;
            for (; i < s.length(); i++) {
                char c = s.charAt(i);
                if (c == '/' && i > segment) {
                    segments++;
                    segment = i + 1;
                } else if (i == segment ? !Character.isJavaIdentifierStart(c) : !Character.isJavaIdentifierPart(c)) {
                    break;
                }
            }
            if (segments > 0 && i > segment && i < s.length() && (s.charAt(i) == ';' || s.charAt(i) == '<'))
                out.add(s.substring(at + 1, i));
            at = i;
        }
    }
}
