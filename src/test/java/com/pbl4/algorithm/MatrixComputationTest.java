package com.pbl4.algorithm;

import com.pbl4.algorithm.matrix.Matrix;
import com.pbl4.algorithm.matrix.MatrixOperations;
import com.pbl4.model.entity.Job;
import com.pbl4.model.entity.TaskResult;
import com.pbl4.model.enums.TaskType;
import com.pbl4.master.service.job.ResultAggregator;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

public class MatrixComputationTest {

    @Test
    public void testMatrixAdditionAndSubtraction() {
        Matrix A = new Matrix(new double[][]{
                {1, 2, 3},
                {4, 5, 6}
        });
        Matrix B = new Matrix(new double[][]{
                {7, 8, 9},
                {1, 2, 3}
        });

        Matrix C = MatrixOperations.add(A, B);
        assertEquals(8.0, C.get(0, 0));
        assertEquals(10.0, C.get(0, 1));
        assertEquals(12.0, C.get(0, 2));
        assertEquals(5.0, C.get(1, 0));

        Matrix D = MatrixOperations.subtract(C, B);
        assertEquals(A, D);
    }

    @Test
    public void testMatrixMultiplication() {
        Matrix A = new Matrix(new double[][]{
                {1, 2},
                {3, 4}
        });
        Matrix B = new Matrix(new double[][]{
                {5, 6},
                {7, 8}
        });

        // C = A * B = [ [1*5 + 2*7, 1*6 + 2*8], [3*5 + 4*7, 3*6 + 4*8] ] = [ [19, 22], [43, 50] ]
        Matrix C = MatrixOperations.multiply(A, B);
        assertEquals(19.0, C.get(0, 0));
        assertEquals(22.0, C.get(0, 1));
        assertEquals(43.0, C.get(1, 0));
        assertEquals(50.0, C.get(1, 1));
    }

    @Test
    public void testRowSliceMultiplication() {
        Matrix A = new Matrix(new double[][]{
                {1, 2},
                {3, 4}
        });
        Matrix B = new Matrix(new double[][]{
                {5, 6},
                {7, 8}
        });

        double[][] row0 = A.sliceRows(0, 1);
        double[][] sliceRes = MatrixOperations.multiplySlice(row0, B.getData(), B.getCols());

        assertEquals(19.0, sliceRes[0][0]);
        assertEquals(22.0, sliceRes[0][1]);
    }

    @Test
    public void testMatrixChain() {
        Matrix A = Matrix.identity(3);
        Matrix B = Matrix.random(3, 3, 1, 5);
        Matrix C = Matrix.identity(3);

        List<Matrix> chain = Arrays.asList(A, B, C);
        Matrix res = MatrixOperations.multiplyChain(chain);
        assertEquals(B, res);
    }

    @Test
    public void testMatrixModulo() {
        Matrix A = new Matrix(new double[][]{
                {10, 15, 22},
                {7, 9, 13}
        });
        Matrix B = new Matrix(new double[][]{
                {3, 4, 5},
                {2, 3, 4}
        });

        Matrix C = MatrixOperations.modulo(A, B);
        assertEquals(1.0, C.get(0, 0)); // 10 % 3 = 1
        assertEquals(3.0, C.get(0, 1)); // 15 % 4 = 3
        assertEquals(2.0, C.get(0, 2)); // 22 % 5 = 2
        assertEquals(1.0, C.get(1, 0)); // 7 % 2 = 1
        assertEquals(0.0, C.get(1, 1)); // 9 % 3 = 0
        assertEquals(1.0, C.get(1, 2)); // 13 % 4 = 1
    }

    @Test
    public void testMatrixDeterminant() {
        Matrix A = new Matrix(new double[][]{
                {6, 1, 1},
                {4, -2, 5},
                {2, 8, 7}
        });

        assertEquals(-306.0, MatrixOperations.determinant(A), 1e-6);
    }

    @Test
    public void testMatrixDeterminantAggregatorHandlesInfinityString() {
        Job job = new Job("det-job", "Determinant", TaskType.MATRIX_DETERMINANT);
        TaskResult r1 = TaskResult.success("t1", "det-job", "w1");
        r1.addResult("partialDeterminant", "Infinity"); // Deserialized as String from Jackson
        TaskResult r2 = TaskResult.success("t2", "det-job", "w2");
        r2.addResult("partialDeterminant", 123.45);
        job.addResult(r1);
        job.addResult(r2);

        double det = ResultAggregator.aggregateMatrixDeterminant(job);
        assertTrue(Double.isInfinite(det));
    }

    @Test
    public void testResultAggregatorToDoubleAndToInt() {
        assertEquals(Double.POSITIVE_INFINITY, ResultAggregator.toDouble("Infinity"));
        assertEquals(Double.NEGATIVE_INFINITY, ResultAggregator.toDouble("-Infinity"));
        assertTrue(Double.isNaN(ResultAggregator.toDouble("NaN")));
        assertEquals(42.5, ResultAggregator.toDouble(42.5));
        assertEquals(42.5, ResultAggregator.toDouble("42.5"));
        assertEquals(0.0, ResultAggregator.toDouble(null));
        assertEquals(0.0, ResultAggregator.toDouble("not-a-number"));

        assertEquals(10, ResultAggregator.toInt(10));
        assertEquals(10, ResultAggregator.toInt("10"));
        assertEquals(0, ResultAggregator.toInt(null));
        assertEquals(0, ResultAggregator.toInt("abc"));
    }

    @Test
    public void testMatrixRank() {
        Matrix A = new Matrix(new double[][]{
                {1, 2, 3},
                {2, 4, 6},
                {1, 1, 1}
        });

        assertEquals(2, MatrixOperations.rank(A));
    }

    @Test
    public void testMatrixRankForRectangularMatrix() {
        Matrix A = new Matrix(new double[][]{
                {1, 2, 3, 4},
                {2, 4, 6, 8},
                {0, 1, 0, 1}
        });

        assertEquals(2, MatrixOperations.rank(A));
    }

    @Test
    public void testMatrixTranspose() {
        Matrix A = new Matrix(new double[][]{
                {1, 2, 3},
                {4, 5, 6}
        });

        Matrix T = MatrixOperations.transpose(A);
        assertEquals(3, T.getRows());
        assertEquals(2, T.getCols());

        assertEquals(1.0, T.get(0, 0));
        assertEquals(4.0, T.get(0, 1));
        assertEquals(2.0, T.get(1, 0));
        assertEquals(5.0, T.get(1, 1));
        assertEquals(3.0, T.get(2, 0));
        assertEquals(6.0, T.get(2, 1));

        // (A^T)^T == A
        assertEquals(A, MatrixOperations.transpose(T));
    }

    @Test
    public void testMatrixScalarMultiplication() {
        Matrix A = new Matrix(new double[][]{
                {2, -4, 6},
                {1, 0, -3}
        });

        Matrix scaled = MatrixOperations.multiplyScalar(A, 2.5);
        assertEquals(5.0, scaled.get(0, 0), 1e-6);
        assertEquals(-10.0, scaled.get(0, 1), 1e-6);
        assertEquals(15.0, scaled.get(0, 2), 1e-6);
        assertEquals(2.5, scaled.get(1, 0), 1e-6);
        assertEquals(0.0, scaled.get(1, 1), 1e-6);
        assertEquals(-7.5, scaled.get(1, 2), 1e-6);
    }

    @Test
    public void testMatrixInverse() {
        Matrix A = new Matrix(new double[][]{
                {4, 7},
                {2, 6}
        });

        // det(A) = 24 - 14 = 10
        // A^-1 = 1/10 * [[6, -7], [-2, 4]] = [[0.6, -0.7], [-0.2, 0.4]]
        Matrix invA = MatrixOperations.inverse(A);
        assertEquals(0.6, invA.get(0, 0), 1e-6);
        assertEquals(-0.7, invA.get(0, 1), 1e-6);
        assertEquals(-0.2, invA.get(1, 0), 1e-6);
        assertEquals(0.4, invA.get(1, 1), 1e-6);

        // A * A^-1 == I
        Matrix prod = MatrixOperations.multiply(A, invA);
        Matrix identity = Matrix.identity(2);
        for (int i = 0; i < 2; i++) {
            for (int j = 0; j < 2; j++) {
                assertEquals(identity.get(i, j), prod.get(i, j), 1e-5);
            }
        }
    }

    @Test
    public void testMatrixInverseSingularThrowsException() {
        Matrix singular = new Matrix(new double[][]{
                {1, 2},
                {2, 4}
        });

        assertThrows(ArithmeticException.class, () -> MatrixOperations.inverse(singular));
    }

    @Test
    public void testTiledMultiplyMatchesNaiveBitForBit() {
        int r = 73, kDim = 139, c = 211;
        java.util.Map<String, Object> descA = java.util.Map.of("generator", "random-v1", "seed", 13L, "min", -5.0, "max", 12.0, "val", 0.0);
        java.util.Map<String, Object> descB = java.util.Map.of("generator", "random-v1", "seed", 29L, "min", 0.0, "max", 9.0, "val", 0.0);
        double[][] a = com.pbl4.algorithm.matrix.MatrixGenerators.generateFull(r, kDim, com.pbl4.algorithm.matrix.MatrixGenerators.Spec.fromMap(descA));
        double[][] b = com.pbl4.algorithm.matrix.MatrixGenerators.generateFull(kDim, c, com.pbl4.algorithm.matrix.MatrixGenerators.Spec.fromMap(descB));

        double[][] naive = new double[r][c];
        for (int i = 0; i < r; i++) {
            for (int k = 0; k < kDim; k++) {
                double av = a[i][k];
                for (int j = 0; j < c; j++) {
                    naive[i][j] += av * b[k][j];
                }
            }
        }

        double[][] tiled = MatrixOperations.multiplySlice(a, b, c);
        for (int i = 0; i < r; i++) {
            assertArrayEquals(naive[i], tiled[i], 0.0, "Row " + i + " differs");
        }
    }

    @Test
    public void testGetOrGenerateFullCachedPreventsStampede() throws Exception {
        var spec = com.pbl4.algorithm.matrix.MatrixGenerators.Spec.fromMap(
                java.util.Map.of("generator", "random-v1", "seed", 777123L, "min", 1.0, "max", 10.0, "val", 0.0));
        int n = 400;
        int threads = 8;
        java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(threads);
        try {
            java.util.List<java.util.concurrent.Future<double[][]>> futures = new java.util.ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return com.pbl4.algorithm.matrix.MatrixGenerators.getOrGenerateFullCached(n, n, spec);
                }));
            }
            start.countDown();
            double[][] first = futures.get(0).get();
            for (int i = 1; i < threads; i++) {
                assertSame(first, futures.get(i).get(), "Thread " + i + " generated a duplicate matrix instance!");
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    public void testTiledMultiplySpeedOn3000Slice() {
        int sliceRows = 250, n = 3000;
        var specA = com.pbl4.algorithm.matrix.MatrixGenerators.Spec.fromMap(
                java.util.Map.of("generator", "random-v1", "seed", 42L, "min", 1.0, "max", 10.0, "val", 0.0));
        var specB = com.pbl4.algorithm.matrix.MatrixGenerators.Spec.fromMap(
                java.util.Map.of("generator", "random-v1", "seed", 99L, "min", 1.0, "max", 10.0, "val", 0.0));
        double[][] sliceA = com.pbl4.algorithm.matrix.MatrixGenerators.generateSlice(0, sliceRows, n, specA);
        double[][] b = com.pbl4.algorithm.matrix.MatrixGenerators.generateFull(n, n, specB);

        // Short warmup
        double[][] warmA = java.util.Arrays.copyOfRange(sliceA, 0, 8);
        MatrixOperations.multiplySlice(warmA, b, n);

        long t0 = System.nanoTime();
        double[][] tiled = MatrixOperations.multiplySlice(sliceA, b, n);
        long tiledMs = (System.nanoTime() - t0) / 1_000_000L;

        double[][] naive = new double[sliceRows][n];
        long t1 = System.nanoTime();
        for (int i = 0; i < sliceRows; i++) {
            double[] aRow = sliceA[i];
            double[] cRow = naive[i];
            for (int k = 0; k < n; k++) {
                double av = aRow[k];
                if (av == 0.0) continue;
                double[] bRow = b[k];
                for (int j = 0; j < n; j++) {
                    cRow[j] += av * bRow[j];
                }
            }
        }
        long naiveMs = (System.nanoTime() - t1) / 1_000_000L;

        System.out.printf("[TileBench] 250x3000 * 3000x3000 | naive=%dms | tiled(%dx%dx%d)=%dms | speedup=%.2fx%n",
                naiveMs, MatrixOperations.MUL_BLOCK_I, MatrixOperations.MUL_BLOCK_K, MatrixOperations.MUL_BLOCK_J,
                tiledMs, naiveMs / (double) Math.max(1L, tiledMs));

        assertEquals(naive[0][0], tiled[0][0], 0.0);
        assertEquals(naive[sliceRows - 1][n - 1], tiled[sliceRows - 1][n - 1], 0.0);
    }
}
