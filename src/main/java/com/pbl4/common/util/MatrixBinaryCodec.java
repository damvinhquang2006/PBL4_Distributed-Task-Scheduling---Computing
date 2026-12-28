package com.pbl4.common.util;

import com.pbl4.model.entity.TaskResult;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

/**
 * Lossless, compact binary codec for matrix slices (`double[][]`).
 *
 * Format P4MB v1:
 *   [0..3]   Magic bytes: 'P', '4', 'M', 'B'
 *   [4]      Version: 1
 *   [5]      Flags:
 *              0x01 = INT32_EXACT (all values fit losslessly in signed 32-bit int, avoiding -0.0)
 *              0x02 = COMPRESSED_DEFLATE (zlib DEFLATE at BEST_SPEED)
 *              0x04 = BYTE_SHUFFLED (byte-plane transposed for much better DEFLATE ratio)
 *   [6..9]   rows (big-endian int32)
 *   [10..13] cols (big-endian int32)
 *   [14..17] rawByteLength (big-endian int32 = rows * cols * elementWidth)
 *   [18..]   payload bytes (raw or DEFLATE-compressed)
 */
public final class MatrixBinaryCodec {
    public static final String ARTIFACT_FORMAT = "P4_BIN_V1";
    public static final int ENCODE_THRESHOLD_CELLS = 64;
    public static final int COMPRESS_THRESHOLD_CELLS = 256;

    private static final byte[] MAGIC = {'P', '4', 'M', 'B'};
    private static final byte VERSION = 1;
    private static final int HEADER_SIZE = 18;

    private static final int FLAG_INT32 = 0x01;
    private static final int FLAG_DEFLATE = 0x02;
    private static final int FLAG_SHUFFLED = 0x04;

    private static final int MAX_DECOMPRESSED_BYTES = 256 * 1024 * 1024;
    private static final int CHUNK_SIZE = 64 * 1024;

    private MatrixBinaryCodec() {
    }

    /**
     * Attaches a matrix slice to {@link TaskResult}. For slices with at least
     * {@link #ENCODE_THRESHOLD_CELLS} elements, stores a compact binary representation
     * in {@link TaskResult#setBinarySlice(byte[])} instead of JSON {@code double[][]}.
     */
    public static void attachSliceResult(TaskResult result, double[][] slice) {
        if (slice == null || slice.length == 0 || slice[0] == null || slice[0].length == 0) {
            result.addResult("sliceResult", slice);
            return;
        }
        long cells = (long) slice.length * slice[0].length;
        if (cells < ENCODE_THRESHOLD_CELLS) {
            result.addResult("sliceResult", slice);
            return;
        }
        result.setBinarySlice(encode(slice));
    }

    public static byte[] encode(double[][] matrix) {
        if (matrix == null) {
            throw new IllegalArgumentException("Matrix slice cannot be null");
        }
        int rows = matrix.length;
        int cols = rows == 0 ? 0 : matrix[0].length;
        long totalCellsLong = (long) rows * cols;
        if (totalCellsLong == 0L) {
            return writeFrame(0, rows, cols, new byte[0], 0);
        }
        if (totalCellsLong > MAX_DECOMPRESSED_BYTES / 4L) {
            throw new IllegalArgumentException("Matrix slice too large for binary codec: " + rows + "x" + cols);
        }
        for (int r = 0; r < rows; r++) {
            if (matrix[r] == null || matrix[r].length != cols) {
                throw new IllegalArgumentException("Ragged matrix slice at row " + r);
            }
        }

        int totalCells = (int) totalCellsLong;
        boolean allInt32 = checkAllExactInt32(matrix, rows, cols);
        int flags = allInt32 ? FLAG_INT32 : 0;
        int width = allInt32 ? 4 : 8;
        int rawLength = totalCells * width;

        byte[] raw = allInt32
                ? packInt32Shuffled(matrix, rows, cols, totalCells, totalCells >= COMPRESS_THRESHOLD_CELLS)
                : packFloat64Shuffled(matrix, rows, cols, totalCells, totalCells >= COMPRESS_THRESHOLD_CELLS);

        if (totalCells >= COMPRESS_THRESHOLD_CELLS) {
            byte[] deflated = deflateBestSpeed(raw);
            if (deflated.length + 16 < raw.length) {
                flags |= FLAG_DEFLATE | FLAG_SHUFFLED;
                return writeFrame(flags, rows, cols, deflated, rawLength);
            }
            // Compression did not help: store unshuffled plain bytes to save decode time.
            byte[] plain = allInt32
                    ? packInt32Shuffled(matrix, rows, cols, totalCells, false)
                    : packFloat64Shuffled(matrix, rows, cols, totalCells, false);
            return writeFrame(flags, rows, cols, plain, rawLength);
        }
        return writeFrame(flags, rows, cols, raw, rawLength);
    }

    public static boolean isEncoded(byte[] data) {
        return data != null
                && data.length >= HEADER_SIZE
                && data[0] == MAGIC[0]
                && data[1] == MAGIC[1]
                && data[2] == MAGIC[2]
                && data[3] == MAGIC[3]
                && data[4] == VERSION;
    }

    public static double[][] decode(byte[] encoded) {
        Frame frame = parseAndInflate(encoded);
        double[][] out = new double[frame.rows][frame.cols];
        if (frame.rows == 0 || frame.cols == 0) {
            return out;
        }
        if (frame.isInt32) {
            readInt32Into(frame.payload, frame.rows, frame.cols, frame.shuffled, out, 0, false);
        } else {
            readFloat64Into(frame.payload, frame.rows, frame.cols, frame.shuffled, out, 0, false);
        }
        return out;
    }

    public static void decodeInto(byte[] encoded, double[][] dest, int startRow) {
        Frame frame = parseAndInflate(encoded);
        if (frame.rows == 0 || frame.cols == 0) {
            return;
        }
        if (frame.isInt32) {
            readInt32Into(frame.payload, frame.rows, frame.cols, frame.shuffled, dest, startRow, false);
        } else {
            readFloat64Into(frame.payload, frame.rows, frame.cols, frame.shuffled, dest, startRow, false);
        }
    }

    public static void decodeTransposeInto(byte[] encoded, double[][] dest, int startRow) {
        Frame frame = parseAndInflate(encoded);
        if (frame.rows == 0 || frame.cols == 0) {
            return;
        }
        if (frame.isInt32) {
            readInt32Into(frame.payload, frame.rows, frame.cols, frame.shuffled, dest, startRow, true);
        } else {
            readFloat64Into(frame.payload, frame.rows, frame.cols, frame.shuffled, dest, startRow, true);
        }
    }

    private record Frame(boolean isInt32, boolean shuffled, int rows, int cols, byte[] payload) {
    }

    private static Frame parseAndInflate(byte[] data) {
        if (!isEncoded(data)) {
            throw new IllegalArgumentException("Invalid P4MB binary matrix slice header");
        }
        ByteBuffer header = ByteBuffer.wrap(data, 5, 13);
        int flags = header.get() & 0xFF;
        int rows = header.getInt();
        int cols = header.getInt();
        int rawLength = header.getInt();
        if (rows < 0 || cols < 0 || rawLength < 0 || rawLength > MAX_DECOMPRESSED_BYTES) {
            throw new IllegalArgumentException("Corrupted P4MB dimensions: " + rows + "x" + cols + " (" + rawLength + "B)");
        }
        boolean isInt32 = (flags & FLAG_INT32) != 0;
        boolean compressed = (flags & FLAG_DEFLATE) != 0;
        boolean shuffled = (flags & FLAG_SHUFFLED) != 0;
        int expectedRaw = (int) ((long) rows * cols * (isInt32 ? 4L : 8L));
        if (rawLength != expectedRaw) {
            throw new IllegalArgumentException("P4MB raw length mismatch: expected " + expectedRaw + ", got " + rawLength);
        }

        byte[] payload;
        int bodyLen = data.length - HEADER_SIZE;
        if (compressed) {
            payload = inflateExact(data, HEADER_SIZE, bodyLen, rawLength);
        } else {
            if (bodyLen != rawLength) {
                throw new IllegalArgumentException("P4MB uncompressed payload length mismatch: expected " + rawLength + ", got " + bodyLen);
            }
            payload = Arrays.copyOfRange(data, HEADER_SIZE, data.length);
        }
        return new Frame(isInt32, shuffled, rows, cols, payload);
    }

    private static byte[] writeFrame(int flags, int rows, int cols, byte[] payload, int rawLength) {
        ByteBuffer buf = ByteBuffer.allocate(HEADER_SIZE + payload.length);
        buf.put(MAGIC);
        buf.put(VERSION);
        buf.put((byte) flags);
        buf.putInt(rows);
        buf.putInt(cols);
        buf.putInt(rawLength);
        buf.put(payload);
        return buf.array();
    }

    private static boolean checkAllExactInt32(double[][] matrix, int rows, int cols) {
        for (int r = 0; r < rows; r++) {
            double[] row = matrix[r];
            for (int c = 0; c < cols; c++) {
                double v = row[c];
                int iv = (int) v;
                if ((double) iv != v) {
                    return false;
                }
                if (iv == 0 && Double.doubleToRawLongBits(v) != 0L) {
                    return false;
                }
            }
        }
        return true;
    }

    private static byte[] packInt32Shuffled(double[][] matrix, int rows, int cols, int n, boolean shuffled) {
        byte[] out = new byte[n * 4];
        if (shuffled) {
            int p1 = n;
            int p2 = n * 2;
            int p3 = n * 3;
            int idx = 0;
            for (int r = 0; r < rows; r++) {
                double[] row = matrix[r];
                for (int c = 0; c < cols; c++) {
                    int v = (int) row[c];
                    out[idx] = (byte) (v >>> 24);
                    out[p1 + idx] = (byte) (v >>> 16);
                    out[p2 + idx] = (byte) (v >>> 8);
                    out[p3 + idx] = (byte) v;
                    idx++;
                }
            }
        } else {
            int pos = 0;
            for (int r = 0; r < rows; r++) {
                double[] row = matrix[r];
                for (int c = 0; c < cols; c++) {
                    int v = (int) row[c];
                    out[pos++] = (byte) (v >>> 24);
                    out[pos++] = (byte) (v >>> 16);
                    out[pos++] = (byte) (v >>> 8);
                    out[pos++] = (byte) v;
                }
            }
        }
        return out;
    }

    private static byte[] packFloat64Shuffled(double[][] matrix, int rows, int cols, int n, boolean shuffled) {
        byte[] out = new byte[n * 8];
        if (shuffled) {
            int p1 = n;
            int p2 = n * 2;
            int p3 = n * 3;
            int p4 = n * 4;
            int p5 = n * 5;
            int p6 = n * 6;
            int p7 = n * 7;
            int idx = 0;
            for (int r = 0; r < rows; r++) {
                double[] row = matrix[r];
                for (int c = 0; c < cols; c++) {
                    long bits = Double.doubleToRawLongBits(row[c]);
                    out[idx] = (byte) (bits >>> 56);
                    out[p1 + idx] = (byte) (bits >>> 48);
                    out[p2 + idx] = (byte) (bits >>> 40);
                    out[p3 + idx] = (byte) (bits >>> 32);
                    out[p4 + idx] = (byte) (bits >>> 24);
                    out[p5 + idx] = (byte) (bits >>> 16);
                    out[p6 + idx] = (byte) (bits >>> 8);
                    out[p7 + idx] = (byte) bits;
                    idx++;
                }
            }
        } else {
            int pos = 0;
            for (int r = 0; r < rows; r++) {
                double[] row = matrix[r];
                for (int c = 0; c < cols; c++) {
                    long bits = Double.doubleToRawLongBits(row[c]);
                    out[pos++] = (byte) (bits >>> 56);
                    out[pos++] = (byte) (bits >>> 48);
                    out[pos++] = (byte) (bits >>> 40);
                    out[pos++] = (byte) (bits >>> 32);
                    out[pos++] = (byte) (bits >>> 24);
                    out[pos++] = (byte) (bits >>> 16);
                    out[pos++] = (byte) (bits >>> 8);
                    out[pos++] = (byte) bits;
                }
            }
        }
        return out;
    }

    private static void readInt32Into(byte[] payload, int rows, int cols, boolean shuffled,
                                      double[][] dest, int startRow, boolean transpose) {
        int n = rows * cols;
        if (shuffled) {
            int p1 = n;
            int p2 = n * 2;
            int p3 = n * 3;
            int idx = 0;
            if (!transpose) {
                for (int r = 0; r < rows; r++) {
                    double[] targetRow = dest[startRow + r];
                    for (int c = 0; c < cols; c++) {
                        int v = ((payload[idx] & 0xFF) << 24)
                                | ((payload[p1 + idx] & 0xFF) << 16)
                                | ((payload[p2 + idx] & 0xFF) << 8)
                                | (payload[p3 + idx] & 0xFF);
                        targetRow[c] = v;
                        idx++;
                    }
                }
            } else {
                for (int r = 0; r < rows; r++) {
                    double[] targetRow = dest[r];
                    for (int c = 0; c < cols; c++) {
                        int v = ((payload[idx] & 0xFF) << 24)
                                | ((payload[p1 + idx] & 0xFF) << 16)
                                | ((payload[p2 + idx] & 0xFF) << 8)
                                | (payload[p3 + idx] & 0xFF);
                        targetRow[startRow + c] = v;
                        idx++;
                    }
                }
            }
        } else {
            int pos = 0;
            if (!transpose) {
                for (int r = 0; r < rows; r++) {
                    double[] targetRow = dest[startRow + r];
                    for (int c = 0; c < cols; c++) {
                        int v = ((payload[pos] & 0xFF) << 24)
                                | ((payload[pos + 1] & 0xFF) << 16)
                                | ((payload[pos + 2] & 0xFF) << 8)
                                | (payload[pos + 3] & 0xFF);
                        targetRow[c] = v;
                        pos += 4;
                    }
                }
            } else {
                for (int r = 0; r < rows; r++) {
                    double[] targetRow = dest[r];
                    for (int c = 0; c < cols; c++) {
                        int v = ((payload[pos] & 0xFF) << 24)
                                | ((payload[pos + 1] & 0xFF) << 16)
                                | ((payload[pos + 2] & 0xFF) << 8)
                                | (payload[pos + 3] & 0xFF);
                        targetRow[startRow + c] = v;
                        pos += 4;
                    }
                }
            }
        }
    }

    private static void readFloat64Into(byte[] payload, int rows, int cols, boolean shuffled,
                                        double[][] dest, int startRow, boolean transpose) {
        int n = rows * cols;
        if (shuffled) {
            int p1 = n;
            int p2 = n * 2;
            int p3 = n * 3;
            int p4 = n * 4;
            int p5 = n * 5;
            int p6 = n * 6;
            int p7 = n * 7;
            int idx = 0;
            if (!transpose) {
                for (int r = 0; r < rows; r++) {
                    double[] targetRow = dest[startRow + r];
                    for (int c = 0; c < cols; c++) {
                        long bits = ((long) (payload[idx] & 0xFF) << 56)
                                | ((long) (payload[p1 + idx] & 0xFF) << 48)
                                | ((long) (payload[p2 + idx] & 0xFF) << 40)
                                | ((long) (payload[p3 + idx] & 0xFF) << 32)
                                | ((long) (payload[p4 + idx] & 0xFF) << 24)
                                | ((long) (payload[p5 + idx] & 0xFF) << 16)
                                | ((long) (payload[p6 + idx] & 0xFF) << 8)
                                | ((long) (payload[p7 + idx] & 0xFF));
                        targetRow[c] = Double.longBitsToDouble(bits);
                        idx++;
                    }
                }
            } else {
                for (int r = 0; r < rows; r++) {
                    double[] targetRow = dest[r];
                    for (int c = 0; c < cols; c++) {
                        long bits = ((long) (payload[idx] & 0xFF) << 56)
                                | ((long) (payload[p1 + idx] & 0xFF) << 48)
                                | ((long) (payload[p2 + idx] & 0xFF) << 40)
                                | ((long) (payload[p3 + idx] & 0xFF) << 32)
                                | ((long) (payload[p4 + idx] & 0xFF) << 24)
                                | ((long) (payload[p5 + idx] & 0xFF) << 16)
                                | ((long) (payload[p6 + idx] & 0xFF) << 8)
                                | ((long) (payload[p7 + idx] & 0xFF));
                        targetRow[startRow + c] = Double.longBitsToDouble(bits);
                        idx++;
                    }
                }
            }
        } else {
            int pos = 0;
            if (!transpose) {
                for (int r = 0; r < rows; r++) {
                    double[] targetRow = dest[startRow + r];
                    for (int c = 0; c < cols; c++) {
                        long bits = ((long) (payload[pos] & 0xFF) << 56)
                                | ((long) (payload[pos + 1] & 0xFF) << 48)
                                | ((long) (payload[pos + 2] & 0xFF) << 40)
                                | ((long) (payload[pos + 3] & 0xFF) << 32)
                                | ((long) (payload[pos + 4] & 0xFF) << 24)
                                | ((long) (payload[pos + 5] & 0xFF) << 16)
                                | ((long) (payload[pos + 6] & 0xFF) << 8)
                                | ((long) (payload[pos + 7] & 0xFF));
                        targetRow[c] = Double.longBitsToDouble(bits);
                        pos += 8;
                    }
                }
            } else {
                for (int r = 0; r < rows; r++) {
                    double[] targetRow = dest[r];
                    for (int c = 0; c < cols; c++) {
                        long bits = ((long) (payload[pos] & 0xFF) << 56)
                                | ((long) (payload[pos + 1] & 0xFF) << 48)
                                | ((long) (payload[pos + 2] & 0xFF) << 40)
                                | ((long) (payload[pos + 3] & 0xFF) << 32)
                                | ((long) (payload[pos + 4] & 0xFF) << 24)
                                | ((long) (payload[pos + 5] & 0xFF) << 16)
                                | ((long) (payload[pos + 6] & 0xFF) << 8)
                                | ((long) (payload[pos + 7] & 0xFF));
                        targetRow[startRow + c] = Double.longBitsToDouble(bits);
                        pos += 8;
                    }
                }
            }
        }
    }

    private static byte[] deflateBestSpeed(byte[] input) {
        Deflater deflater = new Deflater(Deflater.BEST_SPEED, false);
        try {
            deflater.setInput(input);
            deflater.finish();
            ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(input.length, Math.max(1024, input.length / 2)));
            byte[] buf = new byte[CHUNK_SIZE];
            while (!deflater.finished()) {
                int count = deflater.deflate(buf);
                if (count > 0) {
                    out.write(buf, 0, count);
                } else if (!deflater.finished()) {
                    throw new IllegalStateException("Deflater made no progress");
                }
            }
            return out.toByteArray();
        } finally {
            deflater.end();
        }
    }

    private static byte[] inflateExact(byte[] input, int offset, int length, int expectedLength) {
        Inflater inflater = new Inflater(false);
        try {
            inflater.setInput(input, offset, length);
            byte[] out = new byte[expectedLength];
            int total = 0;
            while (total < expectedLength && !inflater.finished()) {
                int count = inflater.inflate(out, total, expectedLength - total);
                if (count == 0) {
                    if (inflater.needsInput() || inflater.needsDictionary()) {
                        throw new IllegalArgumentException("Truncated DEFLATE stream in P4MB payload");
                    }
                }
                total += count;
            }
            if (total != expectedLength) {
                throw new IllegalArgumentException("P4MB inflated size mismatch: expected " + expectedLength + ", got " + total);
            }
            return out;
        } catch (DataFormatException e) {
            throw new IllegalArgumentException("Corrupted DEFLATE data in P4MB payload: " + e.getMessage(), e);
        } finally {
            inflater.end();
        }
    }
}
