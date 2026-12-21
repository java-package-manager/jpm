package dev.jpm.build.impl;

import dev.jpm.util.Hash;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public record ClassInfo(String name, String sourceFile, Set<String> refs, Set<String> abiRefs, String abi,
                        String constants) {

    private static final Pattern DESC_REF = Pattern.compile("L([^;<:()\\[]+)[;<]");
    private static final int PRIVATE = 0x0002, SYNCHRONIZED = 0x0020, SYNTHETIC = 0x1000;

    public static ClassInfo read(byte[] bytes) throws IOException {
        return new Reader(new DataInputStream(new ByteArrayInputStream(bytes))).read();
    }

    public boolean seenAs(ClassInfo other) {
        return other != null && abi.equals(other.abi) && constants.equals(other.constants);
    }

    private static void addDescRefs(String desc, Set<String> out) {
        Matcher m = DESC_REF.matcher(desc);
        while (m.find()) out.add(m.group(1));
    }

    private static final class Reader {
        private final DataInputStream in;
        private final Set<String> refs = new TreeSet<>();
        private final Set<String> abiRefs = new TreeSet<>();
        private Object[] pool;
        private int[] tags;
        private int[][] index;

        Reader(DataInputStream in) {
            this.in = in;
        }

        private String utf8() throws IOException {
            int i = in.readUnsignedShort();
            return i == 0 ? "" : (String) pool[i];
        }

        private String cls() throws IOException {
            int i = in.readUnsignedShort();
            return i == 0 ? "" : (String) pool[index[i][0]];
        }

        private String constant() throws IOException {
            int i = in.readUnsignedShort();
            return tags[i] == 8 ? "s:" + pool[index[i][0]] : tags[i] + ":" + pool[i];
        }

        private void readPool() throws IOException {
            int count = in.readUnsignedShort();
            pool = new Object[count];
            tags = new int[count];
            index = new int[count][];
            for (int i = 1; i < count; i++) {
                int tag = in.readUnsignedByte();
                tags[i] = tag;
                switch (tag) {
                    case 1 -> pool[i] = in.readUTF();
                    case 3 -> pool[i] = in.readInt();
                    case 4 -> pool[i] = in.readFloat();
                    case 5 -> {
                        pool[i] = in.readLong();
                        i++;
                    }
                    case 6 -> {
                        pool[i] = in.readDouble();
                        i++;
                    }
                    case 7, 8, 16, 19, 20 -> index[i] = new int[]{in.readUnsignedShort()};
                    case 9, 10, 11, 12, 17, 18 -> index[i] = new int[]{in.readUnsignedShort(), in.readUnsignedShort()};
                    case 15 -> {
                        in.readUnsignedByte();
                        index[i] = new int[]{in.readUnsignedShort()};
                    }
                    default -> throw new IOException("bad constant pool tag " + tag);
                }
            }
            for (int i = 1; i < count; i++) {
                if (tags[i] == 7) {
                    String n = (String) pool[index[i][0]];
                    if (n.startsWith("[")) addDescRefs(n, refs);
                    else refs.add(n);
                } else if (tags[i] == 1) {
                    String s = (String) pool[i];
                    if (s.indexOf('L') >= 0 && s.indexOf(';') > 0) addDescRefs(s, refs);
                }
            }
        }

        ClassInfo read() throws IOException {
            if (in.readInt() != 0xCAFEBABE) throw new IOException("not a class file");
            in.readInt();
            readPool();
            int access = in.readUnsignedShort();
            String self = cls(), sup = cls();
            Hash abi = new Hash().add(self).add(Integer.toString(access & ~SYNCHRONIZED)).add(sup);
            abiRefs.add(sup);
            List<String> interfaces = new ArrayList<>();
            for (int i = in.readUnsignedShort(); i > 0; i--) interfaces.add(cls());
            abiRefs.addAll(interfaces);
            interfaces.sort(null);
            for (String s : interfaces) abi.add("i " + s);

            List<String> members = new ArrayList<>();
            List<String> constants = new ArrayList<>();
            for (int i = in.readUnsignedShort(); i > 0; i--) {
                int flags = in.readUnsignedShort();
                String name = utf8(), desc = utf8();
                boolean visible = (flags & PRIVATE) == 0;
                List<String> attributes = attributes(visible, name, constants);
                if (visible) member(members, "f " + flags + " " + name + " " + desc, desc, attributes);
            }
            for (int i = in.readUnsignedShort(); i > 0; i--) {
                int flags = in.readUnsignedShort();
                String name = utf8(), desc = utf8();
                boolean visible = (flags & (PRIVATE | SYNTHETIC)) == 0;
                List<String> attributes = attributes(visible, name, constants);
                if (visible)
                    member(members, "m " + (flags & ~SYNCHRONIZED) + " " + name + " " + desc, desc, attributes);
            }
            members.sort(null);
            for (String s : members) abi.add(s);
            constants.sort(null);
            Hash values = new Hash();
            for (String s : constants) values.add(s);

            String sourceFile = null;
            List<String> own = new ArrayList<>();
            for (int i = in.readUnsignedShort(); i > 0; i--) {
                String name = utf8();
                int length = in.readInt();
                switch (name) {
                    case "SourceFile" -> sourceFile = utf8();
                    case "InnerClasses" -> {
                        for (int n = in.readUnsignedShort(); n > 0; n--) {
                            String inner = cls(), outer = cls(), simple = utf8();
                            int flags = in.readUnsignedShort();
                            if (inner.equals(self)) own.add("nested " + outer + " " + simple + " " + flags);
                            else if (outer.equals(self) && (flags & PRIVATE) == 0)
                                own.add("nests " + inner + " " + flags);
                        }
                    }
                    case "PermittedSubclasses" -> {
                        for (int n = in.readUnsignedShort(); n > 0; n--) {
                            String permitted = cls();
                            abiRefs.add(permitted);
                            own.add("permits " + permitted);
                        }
                    }
                    case "Record" -> {
                        StringBuilder components = new StringBuilder("record");
                        for (int n = in.readUnsignedShort(); n > 0; n--) {
                            String component = utf8(), desc = utf8();
                            addDescRefs(desc, abiRefs);
                            components.append(' ').append(component).append(' ').append(desc).append(attributes(true, component, constants));
                        }
                        own.add(components.toString());
                    }
                    default -> attribute(name, length, own);
                }
            }
            own.sort(null);
            for (String s : own) abi.add(s);
            refs.addAll(abiRefs);
            abiRefs.removeIf(r -> r.isEmpty() || r.startsWith("java/") || r.equals(self));
            refs.removeIf(String::isEmpty);
            refs.remove(self);
            return new ClassInfo(self, sourceFile, refs, abiRefs, abi.hex(), values.hex());
        }

        private void member(List<String> members, String signature, String desc, List<String> attributes) {
            addDescRefs(desc, abiRefs);
            members.add(signature + attributes);
        }

        private List<String> attributes(boolean visible, String member, List<String> constants) throws IOException {
            List<String> out = new ArrayList<>();
            for (int i = in.readUnsignedShort(); i > 0; i--) {
                String name = utf8();
                int length = in.readInt();
                if (!visible) in.skipNBytes(length);
                else if (name.equals("ConstantValue")) constants.add(member + "=" + constant());
                else attribute(name, length, out);
            }
            out.sort(null);
            return out;
        }

        private void attribute(String name, int length, List<String> out) throws IOException {
            switch (name) {
                case "Signature" -> {
                    String s = utf8();
                    addDescRefs(s, abiRefs);
                    out.add("signature " + s);
                }
                case "Exceptions" -> {
                    for (int n = in.readUnsignedShort(); n > 0; n--) {
                        String thrown = cls();
                        abiRefs.add(thrown);
                        out.add("throws " + thrown);
                    }
                }
                case "Deprecated" -> {
                    in.skipNBytes(length);
                    out.add("deprecated");
                }
                case "AnnotationDefault" -> out.add("default " + value());
                case "RuntimeVisibleAnnotations", "RuntimeInvisibleAnnotations" -> {
                    for (int n = in.readUnsignedShort(); n > 0; n--) out.add(annotation());
                }
                case "RuntimeVisibleParameterAnnotations", "RuntimeInvisibleParameterAnnotations" -> {
                    int parameters = in.readUnsignedByte();
                    for (int p = 0; p < parameters; p++) {
                        for (int n = in.readUnsignedShort(); n > 0; n--) out.add(p + " " + annotation());
                    }
                }
                case "RuntimeVisibleTypeAnnotations", "RuntimeInvisibleTypeAnnotations" -> {
                    for (int n = in.readUnsignedShort(); n > 0; n--) out.add(typeAnnotation());
                }
                default -> in.skipNBytes(length);
            }
        }

        private String typeAnnotation() throws IOException {
            int target = in.readUnsignedByte();
            StringBuilder at = new StringBuilder("type ").append(target);
            int info = switch (target) {
                case 0x00, 0x01, 0x16 -> 1;
                case 0x10, 0x11, 0x12, 0x17 -> 2;
                case 0x13, 0x14, 0x15 -> 0;
                default -> throw new IOException("bad type annotation target " + target);
            };
            for (int i = 0; i < info; i++) at.append(' ').append(in.readUnsignedByte());
            at.append(" at");
            for (int n = in.readUnsignedByte(); n > 0; n--) at.append(' ').append(in.readUnsignedShort());
            return at.append(' ').append(annotation()).toString();
        }

        private String annotation() throws IOException {
            String type = utf8();
            addDescRefs(type, abiRefs);
            StringBuilder sb = new StringBuilder("@").append(type).append('(');
            for (int n = in.readUnsignedShort(); n > 0; n--) sb.append(utf8()).append('=').append(value()).append(';');
            return sb.append(')').toString();
        }

        private String value() throws IOException {
            int tag = in.readUnsignedByte();
            return switch (tag) {
                case 'e' -> {
                    String type = utf8();
                    addDescRefs(type, abiRefs);
                    yield type + "." + utf8();
                }
                case 'c' -> {
                    String type = utf8();
                    addDescRefs(type, abiRefs);
                    yield "class " + type;
                }
                case '@' -> annotation();
                case '[' -> {
                    StringBuilder sb = new StringBuilder("[");
                    for (int n = in.readUnsignedShort(); n > 0; n--) sb.append(value()).append(',');
                    yield sb.append(']').toString();
                }
                case 's' -> "s:" + utf8();
                default -> (char) tag + ":" + constant();
            };
        }
    }
}
