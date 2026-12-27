package com.pbl4.master.service.job;

import com.pbl4.model.entity.Job;
import com.pbl4.model.entity.Task;
import com.pbl4.model.enums.TaskType;

import com.pbl4.algorithm.matrix.Matrix;
import com.pbl4.algorithm.matrix.MatrixGenerators;
import com.pbl4.master.service.job.ResultAggregator;
import com.pbl4.master.service.job.TaskSplitter;
import java.util.*;

/** Uses the same concrete task payloads and aggregation for console and web jobs. */
public final class MatrixJobPlan {
    public static final int MAX_MATRIX_DIM = 5000;
    public static final long MAX_MATRIX_CELLS = 25_000_000L;
    public static final long EXACT_GENERATOR_THRESHOLD_CELLS = 65_536L;

    public final String operation;
    public final int rowsA, colsA, rowsB, colsB;
    public final boolean binary;
    public final boolean usesExactGenerator;
    public final MatrixGenerators.Spec specA;
    public final MatrixGenerators.Spec specB;
    public final Matrix a, b;
    public final double scalar;

    public MatrixJobPlan(String operation, int rowsA, int colsA, int rowsB, int colsB,
                  Map<String, Object> genA, Map<String, Object> genB, Double scalar,
                  double[][] inputA, double[][] inputB) {
        this.operation = switch (operation.trim().toLowerCase(Locale.ROOT)) {
            case "+", "-", "%", "x", "scalar", "t", "inv", "det", "rank" -> operation.trim().toLowerCase(Locale.ROOT);
            case "*" -> "x";
            default -> throw new IllegalArgumentException("Phép toán không được hỗ trợ: " + operation);
        };
        validateSize(rowsA, colsA);
        this.binary = Set.of("+", "-", "%", "x").contains(this.operation);
        this.rowsA = rowsA;
        this.colsA = colsA;
        if (this.binary) {
            validateSize(rowsB, colsB);
            if ("x".equals(this.operation)) {
                if (colsA != rowsB) throw new IllegalArgumentException("Nhân ma trận yêu cầu số cột A bằng số dòng B.");
                validateSize(rowsA, colsB);
            } else if (rowsA != rowsB || colsA != colsB) {
                throw new IllegalArgumentException("Hai ma trận phải có cùng kích thước.");
            }
            this.rowsB = rowsB;
            this.colsB = colsB;
        } else {
            this.rowsB = 0;
            this.colsB = 0;
        }
        if (Set.of("inv", "det").contains(this.operation) && rowsA != colsA)
            throw new IllegalArgumentException("Phép toán yêu cầu ma trận vuông.");
        this.scalar = scalar == null ? 2.0 : scalar;
        if (!Double.isFinite(this.scalar)) throw new IllegalArgumentException("Hệ số phải là số hữu hạn.");

        this.specA = inputA == null ? MatrixGenerators.Spec.fromMap(genA) : null;
        this.specB = (this.binary && inputB == null) ? MatrixGenerators.Spec.fromMap(genB) : null;

        long plannedMaxCells = computeMaxCells(this.operation, this.rowsA, this.colsA, this.rowsB, this.colsB, this.binary);
        // For large generator-backed matrices (>= 256x256), avoid allocating/serializing hundreds of MB on the Master:
        // send tiny ~300-byte exact generator descriptors and let Workers materialize only their assigned slices cleanly.
        this.usesExactGenerator = inputA == null && (!this.binary || inputB == null)
                && plannedMaxCells >= EXACT_GENERATOR_THRESHOLD_CELLS;

        if (this.usesExactGenerator) {
            this.a = null;
            this.b = null;
        } else {
            this.a = materialize(rowsA, colsA, this.specA, inputA);
            this.b = this.binary ? materialize(rowsB, colsB, this.specB, inputB) : null;
        }
    }

    private static void validateSize(int rows, int cols) {
        if (rows <= 0 || cols <= 0) throw new IllegalArgumentException("Kích thước ma trận phải lớn hơn 0.");
        if (rows > MAX_MATRIX_DIM || cols > MAX_MATRIX_DIM || (long) rows * cols > MAX_MATRIX_CELLS)
            throw new IllegalArgumentException("Tính toán ma trận hỗ trợ tối đa 5000 × 5000 (25.000.000 phần tử mỗi ma trận); hãy giảm kích thước.");
    }

    private static long computeMaxCells(String op, int rA, int cA, int rB, int cB, boolean bin) {
        long cellsA = (long) rA * cA;
        long cellsB = bin ? (long) rB * cB : 0L;
        long cellsOut = "x".equals(op) && bin ? (long) rA * cB : cellsA;
        return Math.max(cellsA, Math.max(cellsB, cellsOut));
    }

    public long maxCells() {
        return computeMaxCells(operation, rowsA, colsA, rowsB, colsB, binary);
    }

    public long outputCells() {
        if ("det".equals(operation) || "rank".equals(operation)) return 1L;
        if ("x".equals(operation) && binary) return (long) rowsA * colsB;
        return (long) rowsA * colsA;
    }

    public int workUnits() {
        return "det".equals(operation) ? colsA : rowsA;
    }

    private static Matrix materialize(int rows, int cols, MatrixGenerators.Spec spec, double[][] input) {
        if (input != null) {
            if (input.length != rows) throw new IllegalArgumentException("Số dòng dữ liệu ma trận không khớp kích thước.");
            for (double[] row : input) {
                if (row == null || row.length != cols) throw new IllegalArgumentException("Số cột dữ liệu ma trận không khớp kích thước.");
                for (double value : row) if (!Double.isFinite(value))
                    throw new IllegalArgumentException("Phần tử ma trận phải là số hữu hạn.");
            }
            return new Matrix(input);
        }
        return new Matrix(MatrixGenerators.generateFull(rows, cols, spec));
    }

    public List<Task> tasks(String id, int requested) {
        if (usesExactGenerator) {
            return TaskSplitter.splitExactGeneratorMatrix(
                    id, operation, rowsA, colsA, rowsB, colsB,
                    specA.toMap(), binary ? specB.toMap() : null, scalar, requested);
        }
        return switch (operation) {
            case "+", "-", "%" -> TaskSplitter.splitMatrixAddSub(id, a, b,
                operation.equals("+") ? TaskType.MATRIX_ADD : operation.equals("-") ? TaskType.MATRIX_SUB : TaskType.MATRIX_MOD, requested);
            case "x" -> TaskSplitter.splitMatrixMultiply(id, a, b, requested);
            case "scalar" -> TaskSplitter.splitMatrixScalarMul(id, a, scalar, requested);
            case "t" -> TaskSplitter.splitMatrixTranspose(id, a, requested);
            case "inv" -> TaskSplitter.splitMatrixInverse(id, a, requested);
            case "det" -> TaskSplitter.splitMatrixDeterminant(id, a, requested);
            case "rank" -> TaskSplitter.splitMatrixRank(id, a, requested);
            default -> throw new IllegalStateException(operation);
        };
    }

    public Object aggregate(Job job) {
        return switch (operation) {
            case "det" -> ResultAggregator.aggregateMatrixDeterminant(job);
            case "rank" -> ResultAggregator.aggregateMatrixRank(job, colsA);
            case "t" -> ResultAggregator.aggregateMatrixTranspose(job, rowsA, colsA);
            default -> ResultAggregator.aggregateMatrix(job, rowsA, operation.equals("x") ? colsB : colsA);
        };
    }
}
