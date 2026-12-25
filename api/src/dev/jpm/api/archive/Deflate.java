package dev.jpm.api.archive;

import java.util.Arrays;

/**
 * Compresses with DEFLATE (RFC 1951) in Java alone. The JDK's {@code Deflater} runs the zlib its vendor built it with,
 * and those write different bytes for the same input; this always writes the same ones.
 */
final class Deflate {
    private static final int WINDOW = 1 << 15, MIN_MATCH = 3, MAX_MATCH = 258;
    private static final int HASH_BITS = 15, MAX_CHAIN = 128, GOOD_MATCH = 32, LAZY_MATCH = 32;
    private static final int BLOCK_SYMBOLS = 1 << 15, END = 256;
    private static final int[] LENGTH_BASE = {
        3, 4, 5, 6, 7, 8, 9, 10, 11, 13, 15, 17, 19, 23, 27, 31, 35, 43, 51, 59, 67, 83, 99, 115, 131, 163, 195, 227, 258
    };
    private static final int[] LENGTH_EXTRA = {
        0, 0, 0, 0, 0, 0, 0, 0, 1, 1, 1, 1, 2, 2, 2, 2, 3, 3, 3, 3, 4, 4, 4, 4, 5, 5, 5, 5, 0
    };
    private static final int[] DISTANCE_BASE = {
        1, 2, 3, 4, 5, 7, 9, 13, 17, 25, 33, 49, 65, 97, 129, 193, 257, 385, 513, 769, 1025, 1537, 2049, 3073, 4097, 6145,
        8193, 12289, 16385, 24577
    };
    private static final int[] DISTANCE_EXTRA = {
        0, 0, 0, 0, 1, 1, 2, 2, 3, 3, 4, 4, 5, 5, 6, 6, 7, 7, 8, 8, 9, 9, 10, 10, 11, 11, 12, 12, 13, 13
    };
    private static final int[] CODE_ORDER = {16, 17, 18, 0, 8, 7, 9, 6, 10, 5, 11, 4, 12, 3, 13, 2, 14, 1, 15};
    private static final byte[] LENGTH_CODE = codes(LENGTH_BASE, MAX_MATCH);
    private static final byte[] DISTANCE_CODE = codes(DISTANCE_BASE, WINDOW);
    private static final int[] FIXED_LITERALS = fixedLiterals();
    private static final int[] FIXED_DISTANCES = filled(30, 5);

    private final byte[] in;
    private byte[] out;
    private int size;
    private long bits;
    private int bitCount;

    private final int[] symbols = new int[BLOCK_SYMBOLS];
    private int count;
    private int blockStart;

    private Deflate(byte[] in) {
        this.in = in;
        this.out = new byte[Math.max(64, in.length / 2)];
    }

    static byte[] compress(byte[] in) {
        return new Deflate(in).run();
    }

    private byte[] run() {
        int[] head = new int[1 << HASH_BITS], previous = new int[Math.min(WINDOW, Math.max(1, in.length))];
        Arrays.fill(head, -1);
        int at = 0, pendingLength = 0, pendingDistance = 0;
        boolean pending = false;
        while (at < in.length) {
            int length = 0, distance = 0;
            if (at + MIN_MATCH <= in.length) {
                int hash = hash(at), candidate = head[hash];
                if (pendingLength < LAZY_MATCH) {
                    int most = Math.min(MAX_MATCH, in.length - at), least = Math.max(MIN_MATCH - 1, pendingLength);
                    int chain = pendingLength >= GOOD_MATCH ? MAX_CHAIN / 4 : MAX_CHAIN;
                    while (candidate >= 0 && at - candidate <= WINDOW && chain-- > 0 && least < most) {
                        if (in[candidate + least] == in[at + least]) {
                            int same = Arrays.mismatch(in, candidate, candidate + most, in, at, at + most);
                            if (same < 0) same = most;
                            if (same > least) {
                                least = same;
                                length = same;
                                distance = at - candidate;
                            }
                        }
                        int next = previous[candidate % previous.length];
                        if (next >= candidate) break;
                        candidate = next;
                    }
                    if (length == MIN_MATCH && distance > 4096) length = 0;
                }
                previous[at % previous.length] = head[hash];
                head[hash] = at;
            }
            if (pending && pendingLength >= MIN_MATCH && pendingLength >= length) {
                int end = at - 1 + pendingLength;
                for (int i = at + 1; i < end; i++) {
                    if (i + MIN_MATCH <= in.length) {
                        int hash = hash(i);
                        previous[i % previous.length] = head[hash];
                        head[hash] = i;
                    }
                }
                symbol(pendingLength << 16 | pendingDistance, end);
                at = end;
                pending = false;
                pendingLength = 0;
                continue;
            }
            if (pending) symbol(in[at - 1] & 0xff, at);
            pending = true;
            pendingLength = length;
            pendingDistance = distance;
            at++;
        }
        if (pending) symbol(in[at - 1] & 0xff, at);
        block(at, true);
        flush();
        return Arrays.copyOf(out, size);
    }

    private int hash(int i) {
        int v = (in[i] & 0xff) << 16 | (in[i + 1] & 0xff) << 8 | in[i + 2] & 0xff;
        return v * 0x9E3779B1 >>> 32 - HASH_BITS;
    }

    private void symbol(int symbol, int end) {
        symbols[count++] = symbol;
        if (count == BLOCK_SYMBOLS) block(end, false);
    }

    private void block(int end, boolean last) {
        int[] literals = new int[286], distances = new int[30];
        literals[END] = 1;
        long extra = 0;
        for (int i = 0; i < count; i++) {
            int length = symbols[i] >>> 16;
            if (length == 0) {
                literals[symbols[i]]++;
            } else {
                int l = LENGTH_CODE[length], d = DISTANCE_CODE[symbols[i] & 0xffff];
                literals[257 + l]++;
                distances[d]++;
                extra += LENGTH_EXTRA[l] + DISTANCE_EXTRA[d];
            }
        }
        int[] literalLengths = lengths(literals, 15), distanceLengths = lengths(distances, 15);
        if (Arrays.stream(distanceLengths).allMatch(l -> l == 0)) distanceLengths[0] = 1;
        int literalCount = 286, distanceCount = 30;
        while (literalCount > 257 && literalLengths[literalCount - 1] == 0) literalCount--;
        while (distanceCount > 1 && distanceLengths[distanceCount - 1] == 0) distanceCount--;
        int[] all = Arrays.copyOf(literalLengths, literalCount + distanceCount);
        System.arraycopy(distanceLengths, 0, all, literalCount, distanceCount);
        int[] runs = runs(all), used = new int[19];
        for (int r : runs) used[r & 31]++;
        int[] codeLengths = lengths(used, 7);
        int codeCount = 19;
        while (codeCount > 4 && codeLengths[CODE_ORDER[codeCount - 1]] == 0) codeCount--;
        long dynamic = 17 + 3L * codeCount + extra + cost(literals, literalLengths) + cost(distances, distanceLengths);
        for (int r : runs) dynamic += codeLengths[r & 31] + runBits(r & 31);
        long fixed = 3 + extra + cost(literals, FIXED_LITERALS) + cost(distances, FIXED_DISTANCES);
        int length = end - blockStart;
        long stored = 8L * length + 42L * (length / 65535 + 1);

        if (stored <= Math.min(dynamic, fixed)) {
            stored(end, last);
        } else if (fixed <= dynamic) {
            bits((last ? 1 : 0) | 1 << 1, 3);
            write(FIXED_LITERALS, FIXED_DISTANCES);
        } else {
            bits((last ? 1 : 0) | 2 << 1, 3);
            bits(literalCount - 257, 5);
            bits(distanceCount - 1, 5);
            bits(codeCount - 4, 4);
            for (int i = 0; i < codeCount; i++) bits(codeLengths[CODE_ORDER[i]], 3);
            int[] codes = codes(codeLengths);
            for (int r : runs) {
                bits(codes[r & 31], codeLengths[r & 31]);
                bits(r >>> 5, runBits(r & 31));
            }
            write(literalLengths, distanceLengths);
        }
        blockStart = end;
        count = 0;
    }

    private void stored(int end, boolean last) {
        int from = blockStart;
        do {
            int n = Math.min(65535, end - from);
            bits(last && from + n == end ? 1 : 0, 3);
            if (bitCount % 8 != 0) bits(0, 8 - bitCount % 8);
            bits(n, 16);
            bits(~n & 0xffff, 16);
            flush();
            room(n);
            System.arraycopy(in, from, out, size, n);
            size += n;
            from += n;
        } while (from < end);
    }

    private void write(int[] literalLengths, int[] distanceLengths) {
        int[] literals = codes(literalLengths), distances = codes(distanceLengths);
        for (int i = 0; i < count; i++) {
            int length = symbols[i] >>> 16, value = symbols[i] & 0xffff;
            if (length == 0) {
                bits(literals[value], literalLengths[value]);
                continue;
            }
            int l = LENGTH_CODE[length], d = DISTANCE_CODE[value];
            bits(literals[257 + l], literalLengths[257 + l]);
            bits(length - LENGTH_BASE[l], LENGTH_EXTRA[l]);
            bits(distances[d], distanceLengths[d]);
            bits(value - DISTANCE_BASE[d], DISTANCE_EXTRA[d]);
        }
        bits(literals[END], literalLengths[END]);
    }

    private void bits(int value, int n) {
        bits |= (long) value << bitCount;
        bitCount += n;
        if (bitCount < 32) return;
        room(4);
        for (int i = 0; i < 4; i++) out[size++] = (byte) (bits >>> 8 * i);
        bits >>>= 32;
        bitCount -= 32;
    }

    private void flush() {
        room(8);
        for (; bitCount > 0; bitCount -= 8) {
            out[size++] = (byte) bits;
            bits >>>= 8;
        }
        bitCount = 0;
    }

    private void room(int n) {
        if (size + n > out.length)
            out = Arrays.copyOf(out, Math.max(size + n, (int) Math.min(out.length * 2L, Integer.MAX_VALUE - 16)));
    }

    private static long cost(int[] frequencies, int[] lengths) {
        long bits = 0;
        for (int i = 0; i < frequencies.length; i++) bits += (long) frequencies[i] * lengths[i];
        return bits;
    }

    private static int runBits(int symbol) {
        return symbol == 16 ? 2 : symbol == 17 ? 3 : symbol == 18 ? 7 : 0;
    }

    /**
     * The code lengths as RFC 1951, 3.2.7 packs them: a symbol in the low five bits, its repeat count above.
     */
    private static int[] runs(int[] lengths) {
        int[] out = new int[lengths.length];
        int n = 0;
        for (int i = 0; i < lengths.length; ) {
            int value = lengths[i], end = i + 1;
            while (end < lengths.length && lengths[end] == value) end++;
            int run = end - i;
            i = end;
            if (value != 0) {
                out[n++] = value;
                run--;
            }
            while (run >= 3) {
                int take = Math.min(run, value == 0 ? 138 : 6);
                out[n++] = value != 0 ? 16 | take - 3 << 5 : take > 10 ? 18 | take - 11 << 5 : 17 | take - 3 << 5;
                run -= take;
            }
            while (run-- > 0) out[n++] = value;
        }
        return Arrays.copyOf(out, n);
    }

    /**
     * The lengths of the best prefix code with none longer than {@code limit}, by package-merge. A code of one symbol
     * gets a second, since some decoders reject a code that is not complete.
     */
    static int[] lengths(int[] frequencies, int limit) {
        int[] lengths = new int[frequencies.length];
        long[] leaves = new long[frequencies.length];
        int n = 0;
        for (int i = 0; i < frequencies.length; i++)
            if (frequencies[i] > 0) leaves[n++] = (long) frequencies[i] << 16 | i;
        if (n == 0) return lengths;
        if (n == 1) {
            int only = (int) (leaves[0] & 0xffff);
            lengths[only] = 1;
            lengths[only == 0 ? 1 : 0] = 1;
            return lengths;
        }
        Arrays.sort(leaves, 0, n);
        long[][] weights = new long[limit][];
        boolean[][] leaf = new boolean[limit][];
        long[] below = new long[0];
        for (int level = 0; level < limit; level++) {
            int pairs = below.length / 2;
            long[] weight = new long[n + pairs];
            boolean[] isLeaf = new boolean[n + pairs];
            for (int i = 0, l = 0, p = 0; i < weight.length; i++) {
                long packaged = p < pairs ? below[2 * p] + below[2 * p + 1] : Long.MAX_VALUE;
                if (l < n && leaves[l] >>> 16 <= packaged) {
                    weight[i] = leaves[l++] >>> 16;
                    isLeaf[i] = true;
                } else {
                    weight[i] = packaged;
                    p++;
                }
            }
            weights[level] = weight;
            leaf[level] = isLeaf;
            below = weight;
        }
        int take = 2 * n - 2;
        for (int level = limit - 1; level >= 0 && take > 0; level--) {
            int l = 0;
            for (int i = 0; i < take; i++)
                if (leaf[level][i]) lengths[(int) (leaves[l++] & 0xffff)]++;
            take = 2 * (take - l);
        }
        return lengths;
    }

    /**
     * The canonical codes of these lengths, with their bits reversed: DEFLATE writes them from the top one.
     */
    private static int[] codes(int[] lengths) {
        int[] perLength = new int[16], next = new int[16], out = new int[lengths.length];
        for (int l : lengths)
            if (l > 0) perLength[l]++;
        for (int i = 1, code = 0; i < 16; i++) {
            code = code + perLength[i - 1] << 1;
            next[i] = code;
        }
        for (int i = 0; i < lengths.length; i++)
            if (lengths[i] > 0) out[i] = Integer.reverse(next[lengths[i]]++) >>> 32 - lengths[i];
        return out;
    }

    private static byte[] codes(int[] bases, int most) {
        byte[] out = new byte[most + 1];
        for (int value = bases[0], code = 0; value <= most; value++) {
            while (code + 1 < bases.length && bases[code + 1] <= value) code++;
            out[value] = (byte) code;
        }
        return out;
    }

    private static int[] fixedLiterals() {
        int[] out = new int[288];
        Arrays.fill(out, 0, 144, 8);
        Arrays.fill(out, 144, 256, 9);
        Arrays.fill(out, 256, 280, 7);
        Arrays.fill(out, 280, 288, 8);
        return out;
    }

    private static int[] filled(int n, int value) {
        int[] out = new int[n];
        Arrays.fill(out, value);
        return out;
    }
}
