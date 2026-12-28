package com.z7x.netflixcompanion;

import android.graphics.Bitmap;
import android.graphics.Color;

import java.nio.charset.StandardCharsets;

/**
 * Pure-Java zero-dependency ISO/IEC 18004 QR Code encoder (Byte mode, Error Correction Level M,
 * Versions 1..6 supporting up to 106 UTF-8 bytes — ample for LAN onboarding URLs).
 */
public final class QrCodeGenerator {
    // Version 1..6 parameters for EC Level M (single RS block for V1..V3, 2 blocks for V4..V6)
    private static final int[] TOTAL_CODEWORDS = {0, 26, 44, 70, 100, 134, 172};
    private static final int[] DATA_CODEWORDS  = {0, 16, 28, 44,  64,  86, 108};
    private static final int[] EC_PER_BLOCK    = {0, 10, 16, 26,  18,  24,  16};
    private static final int[] NUM_BLOCKS      = {0,  1,  1,  1,   2,   2,   4};
    private static final int[] ALIGN_CENTER    = {0,  0, 18, 22,  26,  30,  34};

    // Precomputed 15-bit BCH format info strings for EC Level M (00) + Masks 0..7 (masked with 0x5412)
    private static final int[] FORMAT_BITS_M = {
            0x5412, 0x5125, 0x5E7C, 0x5B4B, 0x45F9, 0x40CE, 0x4F97, 0x4AA0
    };

    private QrCodeGenerator() {
    }

    public static Bitmap encodeToBitmap(String text, int pixelSize) {
        boolean[][] modules = encodeMatrix(text);
        int n = modules.length;
        int quiet = 4;
        int totalModules = n + quiet * 2;
        int scale = Math.max(1, pixelSize / totalModules);
        int imgSize = totalModules * scale;

        int[] pixels = new int[imgSize * imgSize];
        for (int i = 0; i < pixels.length; i++) {
            pixels[i] = Color.WHITE;
        }
        for (int r = 0; r < n; r++) {
            for (int c = 0; c < n; c++) {
                if (modules[r][c]) {
                    int y0 = (r + quiet) * scale;
                    int x0 = (c + quiet) * scale;
                    for (int dy = 0; dy < scale; dy++) {
                        int rowOffset = (y0 + dy) * imgSize + x0;
                        for (int dx = 0; dx < scale; dx++) {
                            pixels[rowOffset + dx] = Color.BLACK;
                        }
                    }
                }
            }
        }
        return Bitmap.createBitmap(pixels, imgSize, imgSize, Bitmap.Config.ARGB_8888);
    }

    public static boolean[][] encodeMatrix(String text) {
        byte[] payload = text.getBytes(StandardCharsets.UTF_8);
        int version = selectVersion(payload.length);
        int size = version * 4 + 17;

        byte[] dataCodewords = buildDataCodewords(payload, version);
        byte[] finalStream = interleaveWithReedSolomon(dataCodewords, version);

        boolean[][] modules = new boolean[size][size];
        boolean[][] isFunction = new boolean[size][size];

        drawFunctionPatterns(modules, isFunction, version);
        placeDataBits(modules, isFunction, finalStream);

        int bestMask = 0;
        int bestPenalty = Integer.MAX_VALUE;
        boolean[][] bestMatrix = null;

        for (int mask = 0; mask < 8; mask++) {
            boolean[][] candidate = copyMatrix(modules);
            applyMask(candidate, isFunction, mask);
            drawFormatBits(candidate, FORMAT_BITS_M[mask]);
            int penalty = computePenaltyScore(candidate);
            if (penalty < bestPenalty) {
                bestPenalty = penalty;
                bestMask = mask;
                bestMatrix = candidate;
            }
        }
        return bestMatrix != null ? bestMatrix : modules;
    }

    private static int selectVersion(int byteLen) {
        for (int v = 1; v <= 6; v++) {
            // Byte mode overhead: 4-bit mode + 8-bit length = 12 bits -> needs at least byteLen + 2 codewords
            if (byteLen + 2 <= DATA_CODEWORDS[v]) {
                return v;
            }
        }
        throw new IllegalArgumentException("QR payload too long (max 106 UTF-8 bytes): " + byteLen);
    }

    private static byte[] buildDataCodewords(byte[] payload, int version) {
        int capacityBytes = DATA_CODEWORDS[version];
        int capacityBits = capacityBytes * 8;
        int[] bits = new int[capacityBits];
        int bitPos = 0;

        // Mode indicator: Byte mode = 0100
        bitPos = appendBits(bits, bitPos, 0b0100, 4);
        // Character count indicator (8 bits for versions 1..9)
        bitPos = appendBits(bits, bitPos, payload.length, 8);
        // Payload bytes
        for (byte b : payload) {
            bitPos = appendBits(bits, bitPos, b & 0xFF, 8);
        }
        // Terminator (up to 4 zero bits)
        int termLen = Math.min(4, capacityBits - bitPos);
        bitPos += termLen;
        // Pad to byte boundary
        while ((bitPos & 7) != 0) {
            bitPos++;
        }

        byte[] out = new byte[capacityBytes];
        int byteCount = bitPos / 8;
        for (int i = 0; i < byteCount; i++) {
            int val = 0;
            for (int b = 0; b < 8; b++) {
                val = (val << 1) | bits[i * 8 + b];
            }
            out[i] = (byte) val;
        }
        int padIdx = 0;
        for (int i = byteCount; i < capacityBytes; i++) {
            out[i] = (byte) ((padIdx++ & 1) == 0 ? 0xEC : 0x11);
        }
        return out;
    }

    private static int appendBits(int[] bits, int pos, int val, int len) {
        for (int i = len - 1; i >= 0; i--) {
            bits[pos++] = (val >>> i) & 1;
        }
        return pos;
    }

    private static byte[] interleaveWithReedSolomon(byte[] data, int version) {
        int numBlocks = NUM_BLOCKS[version];
        int ecLen = EC_PER_BLOCK[version];
        int total = TOTAL_CODEWORDS[version];
        int shortBlockDataLen = data.length / numBlocks;
        int longBlocks = data.length % numBlocks;
        int shortBlocks = numBlocks - longBlocks;

        byte[][] dataBlocks = new byte[numBlocks][];
        byte[][] ecBlocks = new byte[numBlocks][];
        int[] gen = reedSolomonGenerator(ecLen);

        int offset = 0;
        for (int b = 0; b < numBlocks; b++) {
            int len = shortBlockDataLen + (b < shortBlocks ? 0 : 1);
            dataBlocks[b] = new byte[len];
            System.arraycopy(data, offset, dataBlocks[b], 0, len);
            offset += len;
            ecBlocks[b] = reedSolomonRemainder(dataBlocks[b], gen);
        }

        byte[] result = new byte[total];
        int outPos = 0;
        int maxDataLen = shortBlockDataLen + (longBlocks > 0 ? 1 : 0);
        for (int i = 0; i < maxDataLen; i++) {
            for (int b = 0; b < numBlocks; b++) {
                if (i < dataBlocks[b].length) {
                    result[outPos++] = dataBlocks[b][i];
                }
            }
        }
        for (int i = 0; i < ecLen; i++) {
            for (int b = 0; b < numBlocks; b++) {
                result[outPos++] = ecBlocks[b][i];
            }
        }
        return result;
    }

    private static int[] reedSolomonGenerator(int degree) {
        int[] poly = new int[degree];
        poly[degree - 1] = 1;
        int root = 1;
        for (int i = 0; i < degree; i++) {
            for (int j = 0; j < degree; j++) {
                poly[j] = gfMul(poly[j], root);
                if (j + 1 < degree) {
                    poly[j] ^= poly[j + 1];
                }
            }
            root = gfMul(root, 0x02);
        }
        return poly;
    }

    private static byte[] reedSolomonRemainder(byte[] data, int[] gen) {
        int ecLen = gen.length;
        int[] rem = new int[ecLen];
        for (byte b : data) {
            int factor = (b & 0xFF) ^ rem[0];
            System.arraycopy(rem, 1, rem, 0, ecLen - 1);
            rem[ecLen - 1] = 0;
            for (int j = 0; j < ecLen; j++) {
                rem[j] ^= gfMul(gen[j], factor);
            }
        }
        byte[] out = new byte[ecLen];
        for (int i = 0; i < ecLen; i++) {
            out[i] = (byte) rem[i];
        }
        return out;
    }

    private static int gfMul(int x, int y) {
        int z = 0;
        for (int i = 7; i >= 0; i--) {
            z = (z << 1) ^ ((z >>> 7) * 0x11D);
            z ^= ((y >>> i) & 1) * x;
        }
        return z;
    }

    private static void drawFunctionPatterns(boolean[][] m, boolean[][] fn, int version) {
        int size = m.length;
        // Timing patterns
        for (int i = 0; i < size; i++) {
            setFn(m, fn, 6, i, (i & 1) == 0);
            setFn(m, fn, i, 6, (i & 1) == 0);
        }
        // Finder patterns + separators
        drawFinder(m, fn, 3, 3);
        drawFinder(m, fn, 3, size - 4);
        drawFinder(m, fn, size - 4, 3);
        // Alignment pattern (Versions 2..6 have single alignment pattern at (c, c))
        if (version >= 2) {
            int ac = ALIGN_CENTER[version];
            for (int dy = -2; dy <= 2; dy++) {
                for (int dx = -2; dx <= 2; dx++) {
                    int dist = Math.max(Math.abs(dx), Math.abs(dy));
                    setFn(m, fn, ac + dy, ac + dx, dist != 1);
                }
            }
        }
        // Reserve format info areas & dark module
        for (int i = 0; i <= 8; i++) {
            if (i != 6) {
                setFn(m, fn, 8, i, false);
                setFn(m, fn, i, 8, false);
            }
        }
        for (int i = size - 8; i < size; i++) {
            setFn(m, fn, 8, i, false);
            setFn(m, fn, i, 8, false);
        }
        setFn(m, fn, size - 8, 8, true); // Dark module
    }

    private static void drawFinder(boolean[][] m, boolean[][] fn, int cy, int cx) {
        int size = m.length;
        for (int dy = -4; dy <= 4; dy++) {
            for (int dx = -4; dx <= 4; dx++) {
                int y = cy + dy;
                int x = cx + dx;
                if (y >= 0 && y < size && x >= 0 && x < size) {
                    int dist = Math.max(Math.abs(dx), Math.abs(dy));
                    setFn(m, fn, y, x, dist != 2 && dist != 4);
                }
            }
        }
    }

    private static void setFn(boolean[][] m, boolean[][] fn, int r, int c, boolean dark) {
        m[r][c] = dark;
        fn[r][c] = true;
    }

    private static void placeDataBits(boolean[][] m, boolean[][] fn, byte[] stream) {
        int size = m.length;
        int bitIdx = 0;
        int totalBits = stream.length * 8;
        boolean upward = true;

        for (int right = size - 1; right >= 1; right -= 2) {
            if (right == 6) {
                right = 5; // Skip vertical timing column
            }
            for (int step = 0; step < size; step++) {
                int r = upward ? (size - 1 - step) : step;
                for (int dx = 0; dx < 2; dx++) {
                    int c = right - dx;
                    if (!fn[r][c]) {
                        boolean dark = false;
                        if (bitIdx < totalBits) {
                            dark = ((stream[bitIdx >>> 3] >>> (7 - (bitIdx & 7))) & 1) != 0;
                            bitIdx++;
                        }
                        m[r][c] = dark;
                    }
                }
            }
            upward = !upward;
        }
    }

    private static void applyMask(boolean[][] m, boolean[][] fn, int mask) {
        int size = m.length;
        for (int r = 0; r < size; r++) {
            for (int c = 0; c < size; c++) {
                if (fn[r][c]) {
                    continue;
                }
                boolean invert;
                switch (mask) {
                    case 0: invert = ((r + c) & 1) == 0; break;
                    case 1: invert = (r & 1) == 0; break;
                    case 2: invert = (c % 3) == 0; break;
                    case 3: invert = ((r + c) % 3) == 0; break;
                    case 4: invert = (((r / 2) + (c / 3)) & 1) == 0; break;
                    case 5: invert = ((r * c) % 2 + (r * c) % 3) == 0; break;
                    case 6: invert = ((((r * c) % 2) + ((r * c) % 3)) & 1) == 0; break;
                    default: invert = ((((r + c) % 2) + ((r * c) % 3)) & 1) == 0; break;
                }
                if (invert) {
                    m[r][c] = !m[r][c];
                }
            }
        }
    }

    private static void drawFormatBits(boolean[][] m, int bits) {
        int size = m.length;
        // Around top-left finder
        for (int i = 0; i <= 5; i++) {
            m[8][i] = ((bits >>> (14 - i)) & 1) != 0;
        }
        m[8][7] = ((bits >>> 8) & 1) != 0;
        m[8][8] = ((bits >>> 7) & 1) != 0;
        m[7][8] = ((bits >>> 6) & 1) != 0;
        for (int i = 9; i < 15; i++) {
            m[14 - i][8] = ((bits >>> (14 - i)) & 1) != 0;
        }
        // Bottom-left & top-right copies
        for (int i = 0; i < 7; i++) {
            m[size - 1 - i][8] = ((bits >>> (14 - i)) & 1) != 0;
        }
        for (int i = 7; i < 15; i++) {
            m[8][size - 15 + i] = ((bits >>> (14 - i)) & 1) != 0;
        }
    }

    private static int computePenaltyScore(boolean[][] m) {
        int size = m.length;
        int score = 0;
        // Rule 1: adjacent modules in row/col
        for (int r = 0; r < size; r++) {
            int runLen = 1;
            for (int c = 1; c < size; c++) {
                if (m[r][c] == m[r][c - 1]) {
                    runLen++;
                    if (runLen == 5) score += 3;
                    else if (runLen > 5) score += 1;
                } else {
                    runLen = 1;
                }
            }
        }
        for (int c = 0; c < size; c++) {
            int runLen = 1;
            for (int r = 1; r < size; r++) {
                if (m[r][c] == m[r - 1][c]) {
                    runLen++;
                    if (runLen == 5) score += 3;
                    else if (runLen > 5) score += 1;
                } else {
                    runLen = 1;
                }
            }
        }
        // Rule 2: 2x2 blocks
        for (int r = 0; r < size - 1; r++) {
            for (int c = 0; c < size - 1; c++) {
                boolean b = m[r][c];
                if (b == m[r][c + 1] && b == m[r + 1][c] && b == m[r + 1][c + 1]) {
                    score += 3;
                }
            }
        }
        return score;
    }

    private static boolean[][] copyMatrix(boolean[][] src) {
        boolean[][] dst = new boolean[src.length][src.length];
        for (int i = 0; i < src.length; i++) {
            System.arraycopy(src[i], 0, dst[i], 0, src.length);
        }
        return dst;
    }
}
