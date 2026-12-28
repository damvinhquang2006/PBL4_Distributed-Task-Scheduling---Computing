package com.pbl4.algorithm.matrix;

import java.lang.ref.SoftReference;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Deterministic, fast matrix generator matching MasterHttpServer.generateCellValue bit-for-bit,
 * with hoisted mode dispatch, single-flight anti-stampede locking, and bounded Worker-side caching.
 */
public final class MatrixGenerators {
    private static final int MAX_CACHED_MATRICES = 2;
    private static final int LOCK_STRIPES = 32;
    private static final Object[] GENERATION_LOCKS = new Object[LOCK_STRIPES];

    static {
        for (int i = 0; i < LOCK_STRIPES; i++) {
            GENERATION_LOCKS[i] = new Object();
        }
    }

    public enum Kind {
        IDENTITY, CONSTANT, SPARSE, RANDOM, DIAG_DOMINANT
    }

    public record Spec(Kind kind, String rawType, long seed, double min, double max, double constVal, long rangeMod) {
        public static Spec fromMap(Map<String, Object> descriptor) {
            Map<String, Object> gen = descriptor == null ? Map.of() : descriptor;
            String rawType = String.valueOf(gen.getOrDefault("generator", gen.getOrDefault("type", "random")));
            long seed = toLong(gen.get("seed"), 42L);
            double min = toDouble(gen.get("min"), 1.0);
            double max = toDouble(gen.get("max"), 10.0);
            double val = toDouble(gen.get("val"), 0.0);
            if (!Double.isFinite(min) || !Double.isFinite(max) || !Double.isFinite(val)) {
                throw new IllegalArgumentException("Giá trị bộ sinh phải là số hữu hạn.");
            }
            Kind kind = parseKind(rawType);
            double range = max - min;
            if (range <= 0) range = 1.0;
            long rangeMod = (long) (range + 1.0);
            if (rangeMod <= 0) rangeMod = 1L;
            return new Spec(kind, rawType, seed, min, max, val, rangeMod);
        }

        public Map<String, Object> toMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("generator", rawType);
            map.put("seed", seed);
            map.put("min", min);
            map.put("max", max);
            map.put("val", constVal);
            return map;
        }

        public String cacheKey(int rows, int cols) {
            return kind.name() + "|" + rows + "x" + cols + "|" + seed + "|" + min + "|" + max + "|" + constVal;
        }
    }

    private static final Map<String, SoftReference<double[][]>> FULL_MATRIX_CACHE = new LinkedHashMap<>(4, 0.75f, true);

    private MatrixGenerators() {
    }

    public static Kind parseKind(String genType) {
        if (genType == null) return Kind.RANDOM;
        String lower = genType.trim().toLowerCase(Locale.ROOT);
        if ("identity".equals(lower) || "identity-v1".equals(lower)) return Kind.IDENTITY;
        if ("constant".equals(lower) || "constant-v1".equals(lower)) return Kind.CONSTANT;
        if ("sparse".equals(lower) || "sparse-v1".equals(lower)) return Kind.SPARSE;
        if ("diag-dominant".equals(lower) || "diag-dominant-v1".equals(lower)) return Kind.DIAG_DOMINANT;
        return Kind.RANDOM;
    }

    public static double[][] generateFull(int rows, int cols, Spec spec) {
        return generateSlice(0, rows, cols, spec);
    }

    public static double[][] getOrGenerateFullCached(int rows, int cols, Spec spec) {
        String key = spec.cacheKey(rows, cols);
        synchronized (FULL_MATRIX_CACHE) {
            SoftReference<double[][]> ref = FULL_MATRIX_CACHE.get(key);
            double[][] cached = ref != null ? ref.get() : null;
            if (cached != null) {
                return cached;
            }
        }
        // Single-flight striped lock prevents multiple Worker threads from generating duplicate full matrices concurrently.
        Object stripeLock = GENERATION_LOCKS[(key.hashCode() & 0x7fffffff) % LOCK_STRIPES];
        synchronized (stripeLock) {
            synchronized (FULL_MATRIX_CACHE) {
                SoftReference<double[][]> ref = FULL_MATRIX_CACHE.get(key);
                double[][] cached = ref != null ? ref.get() : null;
                if (cached != null) {
                    return cached;
                }
            }
            double[][] generated = generateFull(rows, cols, spec);
            synchronized (FULL_MATRIX_CACHE) {
                FULL_MATRIX_CACHE.put(key, new SoftReference<>(generated));
                while (FULL_MATRIX_CACHE.size() > MAX_CACHED_MATRICES) {
                    Iterator<String> it = FULL_MATRIX_CACHE.keySet().iterator();
                    if (it.hasNext()) {
                        it.next();
                        it.remove();
                    } else {
                        break;
                    }
                }
            }
            return generated;
        }
    }

    /**
     * Generates rows [startRow, endRow) of a matrix with {@code cols} columns, bit-for-bit identical
     * to MasterHttpServer.generateCellValue. Runs sequentially on the caller thread so concurrent
     * Worker tasks do not thrash ForkJoinPool.commonPool().
     */
    public static double[][] generateSlice(int startRow, int endRow, int cols, Spec spec) {
        int sliceRows = Math.max(0, endRow - startRow);
        double[][] out = new double[sliceRows][cols];
        if (sliceRows == 0 || cols == 0) {
            return out;
        }
        for (int i = 0; i < sliceRows; i++) {
            fillRow(out[i], startRow + i, cols, spec);
        }
        return out;
    }

    public static void fillRow(double[] dest, int row, int cols, Spec spec) {
        switch (spec.kind()) {
            case IDENTITY -> {
                if (row >= 0 && row < cols) {
                    dest[row] = 1.0;
                }
            }
            case CONSTANT -> {
                double val = spec.constVal();
                if (val != 0.0) {
                    java.util.Arrays.fill(dest, val);
                }
            }
            case SPARSE -> {
                long seed = spec.seed();
                long rowHash = (long) row * 374761393L;
                double min = spec.min();
                long rangeMod = spec.rangeMod();
                for (int col = 0; col < cols; col++) {
                    long base = (seed ^ (rowHash + (long) col * 668265263L)) & 0xFFFFFFFFL;
                    long h1 = ((base ^ (base >>> 16)) * 2246822519L) & 0xFFFFFFFFL;
                    if ((h1 % 100L) < 90L) {
                        dest[col] = 0.0;
                        continue;
                    }
                    long h = ((h1 ^ (h1 >>> 13)) * 3266489917L) & 0xFFFFFFFFL;
                    h = (h ^ (h >>> 16)) & 0xFFFFFFFFL;
                    dest[col] = min + (h % rangeMod);
                }
            }
            case RANDOM, DIAG_DOMINANT -> {
                long seed = spec.seed();
                long rowHash = (long) row * 374761393L;
                double min = spec.min();
                long rangeMod = spec.rangeMod();
                for (int col = 0; col < cols; col++) {
                    long h = (seed ^ (rowHash + (long) col * 668265263L)) & 0xFFFFFFFFL;
                    h = ((h ^ (h >>> 16)) * 2246822519L) & 0xFFFFFFFFL;
                    h = ((h ^ (h >>> 13)) * 3266489917L) & 0xFFFFFFFFL;
                    h = (h ^ (h >>> 16)) & 0xFFFFFFFFL;
                    dest[col] = min + (h % rangeMod);
                }
                if (spec.kind() == Kind.DIAG_DOMINANT && row >= 0 && row < cols) {
                    // Strictly diagonally dominant so inv/det benchmarks are always invertible without sending full A.
                    dest[row] += cols * 10.0;
                }
            }
        }
    }

    public static double generateCellValue(String genType, long seed, int row, int col, double min, double max, double constVal) {
        if ("identity".equalsIgnoreCase(genType) || "identity-v1".equalsIgnoreCase(genType)) {
            return row == col ? 1.0 : 0.0;
        }
        if ("constant".equalsIgnoreCase(genType) || "constant-v1".equalsIgnoreCase(genType)) {
            return constVal;
        }
        if ("sparse".equalsIgnoreCase(genType) || "sparse-v1".equalsIgnoreCase(genType)) {
            long h = ((seed ^ ((long) row * 374761393L + (long) col * 668265263L))) & 0xFFFFFFFFL;
            h = ((h ^ (h >>> 16)) * 2246822519L) & 0xFFFFFFFFL;
            if ((h % 100) < 90) return 0.0; // 90% sparse
        }
        long h = ((seed ^ ((long) row * 374761393L + (long) col * 668265263L))) & 0xFFFFFFFFL;
        h = ((h ^ (h >>> 16)) * 2246822519L) & 0xFFFFFFFFL;
        h = ((h ^ (h >>> 13)) * 3266489917L) & 0xFFFFFFFFL;
        h = (h ^ (h >>> 16)) & 0xFFFFFFFFL;
        double range = max - min;
        if (range <= 0) range = 1.0;
        return min + (h % (long) (range + 1));
    }

    private static long toLong(Object obj, long fallback) {
        if (obj instanceof Number n) return n.longValue();
        if (obj instanceof String s) {
            try { return Long.parseLong(s.trim()); } catch (NumberFormatException ignored) {}
        }
        return fallback;
    }

    private static double toDouble(Object obj, double fallback) {
        if (obj instanceof Number n) return n.doubleValue();
        if (obj instanceof String s) {
            try { return Double.parseDouble(s.trim()); } catch (NumberFormatException ignored) {}
        }
        return fallback;
    }
}
