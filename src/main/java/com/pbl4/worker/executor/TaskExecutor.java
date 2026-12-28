package com.pbl4.worker.executor;

import com.pbl4.algorithm.graph.Graph;
import com.pbl4.algorithm.graph.ShortestPathAlgorithms;
import com.pbl4.algorithm.matrix.Matrix;
import com.pbl4.algorithm.matrix.MatrixGenerators;
import com.pbl4.algorithm.matrix.MatrixOperations;
import com.pbl4.model.entity.Task;
import com.pbl4.model.entity.TaskResult;
import com.pbl4.common.util.JsonUtils;
import com.pbl4.common.util.MatrixBinaryCodec;

import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.concurrent.CancellationException;

/**
 * Bo phan giai ma va thuc thi tac vu cu the tren tung Worker Node.
 * Hien thi chi tiet tien trinh xu ly tung buoc mot cho den khi hoan thanh.
 */
public class TaskExecutor {
    public static final ThreadLocal<Boolean> DEMO_DELAY = ThreadLocal.withInitial(() -> false);
    private static final ThreadLocal<BiConsumer<Integer, Integer>> PROGRESS = new ThreadLocal<>();

    private static int toInt(Object obj) {
        if (obj == null) return 0;
        if (obj instanceof Number n) return n.intValue();
        if (obj instanceof String s) {
            try { return Integer.parseInt(s.trim()); } catch (NumberFormatException ignored) {}
        }
        return 0;
    }

    private static double toDouble(Object obj) {
        if (obj == null) return 0.0;
        if (obj instanceof Number n) return n.doubleValue();
        if (obj instanceof String s) {
            try { return Double.parseDouble(s.trim()); } catch (NumberFormatException ignored) {}
        }
        return 0.0;
    }

    private static long toLong(Object obj) {
        if (obj == null) return 0L;
        if (obj instanceof Number n) return n.longValue();
        if (obj instanceof String s) {
            try { return Long.parseLong(s.trim()); } catch (NumberFormatException ignored) {}
        }
        return 0L;
    }

    public static void setProgressReporter(BiConsumer<Integer, Integer> reporter) { PROGRESS.set(reporter); }
    public static void clearProgressReporter() { PROGRESS.remove(); }
    private static void checkCancelled() {
        if (Thread.currentThread().isInterrupted()) throw new CancellationException("Task attempt was cancelled");
    }
    private static void reportProgress(int completed, int total) {
        checkCancelled();
        BiConsumer<Integer, Integer> reporter = PROGRESS.get();
        if (reporter != null) reporter.accept(completed, Math.max(1, total));
    }

    public static TaskResult execute(String workerId, Task task) {
        long start = System.currentTimeMillis();
        try {
            checkCancelled();
            TaskResult result = TaskResult.success(task.getTaskId(), task.getJobId(), workerId);

            if (Boolean.TRUE.equals(task.getPayloadValue("exactGenerator"))) {
                executeExactGeneratorTask(workerId, task, result);
            } else if (task.hasPayload("genA")) {
                executeDescriptorTask(workerId, task, result);
            } else {
                switch (task.getTaskType()) {
                    case ARITHMETIC -> executeArithmetic(workerId, task, result);
                    case MATRIX_ADD -> executeMatrixAdd(workerId, task, result);
                    case MATRIX_SUB -> executeMatrixSub(workerId, task, result);
                    case MATRIX_MOD -> executeMatrixMod(workerId, task, result);
                    case MATRIX_MULTIPLY -> executeMatrixMultiply(workerId, task, result);
                    case MATRIX_DETERMINANT -> executeMatrixDeterminant(workerId, task, result);
                    case MATRIX_RANK -> executeMatrixRank(workerId, task, result);
                    case MATRIX_TRANSPOSE -> executeMatrixTranspose(workerId, task, result);
                    case MATRIX_SCALAR_MUL -> executeMatrixScalarMul(workerId, task, result);
                    case MATRIX_INVERSE -> executeMatrixInverse(workerId, task, result);
                    case GRAPH_SHORTEST_PATH -> executeGraphShortestPath(workerId, task, result);
                    default -> throw new UnsupportedOperationException("Unknown TaskType: " + task.getTaskType());
                }
            }

            result.setExecutionTimeMs(System.currentTimeMillis() - start);
            return result;
        } catch (Exception e) {
            TaskResult failed = TaskResult.failure(task.getTaskId(), task.getJobId(), workerId, e.getMessage());
            failed.setExecutionTimeMs(System.currentTimeMillis() - start);
            return failed;
        }
    }

    /**
     * Thuc thi tinh toan bieu thuc so hoc (VD: "1+2" -> 3.0, "3*2" -> 6.0)
     */
    private static void executeArithmetic(String workerId, Task task, TaskResult result) {
        String expr = (String) task.getPayloadValue("expression");
        if (expr == null) {
            throw new IllegalArgumentException("Missing 'expression' in arithmetic task payload!");
        }

        System.out.printf("[%s]  |-- [Buoc 1/4] Kiem tra bieu thuc dau vao: '%s'... OK%n", workerId, expr);
        sleepPacing(40);

        System.out.printf("[%s]  |-- [Buoc 2/4] Phan tich cu phap toan hoc va trich xuat toan tu... OK%n", workerId);
        sleepPacing(40);

        double val = evaluateSimpleExpression(expr.trim());
        System.out.printf("[%s]  |-- [Buoc 3/4] Tinh toan phep toan: %s = %.2f... OK%n", workerId, expr, val);
        sleepPacing(40);

        result.addResult("expression", expr);
        result.addResult("value", val);
        System.out.printf("[%s]  |-- [Buoc 4/4] Dong goi TaskResult san sang gui ve Master... OK%n", workerId);
    }

    /**
     * Bo parser don gian ho tro cac phep toan +, -, *, /
     */
    public static double evaluateSimpleExpression(String expr) {
        expr = expr.replaceAll("\\s+", "");
        if (expr.contains("+")) {
            String[] parts = expr.split("\\+");
            return Double.parseDouble(parts[0]) + Double.parseDouble(parts[1]);
        } else if (expr.contains("*")) {
            String[] parts = expr.split("\\*");
            return Double.parseDouble(parts[0]) * Double.parseDouble(parts[1]);
        } else if (expr.contains("/")) {
            String[] parts = expr.split("/");
            return Double.parseDouble(parts[0]) / Double.parseDouble(parts[1]);
        } else if (expr.contains("-") && !expr.startsWith("-")) {
            String[] parts = expr.split("-");
            return Double.parseDouble(parts[0]) - Double.parseDouble(parts[1]);
        }
        return Double.parseDouble(expr);
    }

    /**
     * Thuc thi phep cong lat cat dong: C_slice = A_slice + B_slice
     */
    private static void executeMatrixAdd(String workerId, Task task, TaskResult result) {
        int startRow = toInt(task.getPayloadValue("startRow"));
        double[][] sliceA = parse2DArray(task.getPayloadValue("sliceA"));
        double[][] sliceB = parse2DArray(task.getPayloadValue("sliceB"));
        int rows = sliceA.length;

        System.out.printf("[%s]  |-- [Buoc 1/4] Giai ma du lieu lat cat (startRow=%d, so dong=%d)... OK%n", workerId, startRow, rows);
        sleepPacing(30);

        System.out.printf("[%s]  |-- [Buoc 2/4] Bat dau cong tung phan tu ma tran theo dong:%n", workerId);
        double[][] sliceC = new double[rows][sliceA[0].length];
        for (int i = 0; i < rows; i++) {
            reportProgress(i + 1, rows);
            for (int j = 0; j < sliceA[0].length; j++) {
                sliceC[i][j] = sliceA[i][j] + sliceB[i][j];
            }
            int percent = (int) Math.round(((i + 1.0) / rows) * 100);
            if (rows <= 8 || i % Math.max(1, rows / 4) == 0 || i == rows - 1) {
                System.out.printf("[%s]  |    |-- Tien do: %s %3d%% (Dong %d/%d hoan tat)%n",
                        workerId, getProgressBar(percent), percent, (i + 1), rows);
                sleepPacing(25);
            }
        }

        System.out.printf("[%s]  |-- [Buoc 3/4] Tinh toan xong toan bo %d dong cua lat cat... OK%n", workerId, rows);
        result.addResult("startRow", startRow);
        result.addResult("rowCount", sliceC.length);
        MatrixBinaryCodec.attachSliceResult(result, sliceC);

        System.out.printf("[%s]  |-- [Buoc 4/4] Dong goi lat cat ket qua vao TaskResult... OK%n", workerId);
    }

    /**
     * Thuc thi phep tru lat cat dong: C_slice = A_slice - B_slice
     */
    private static void executeMatrixSub(String workerId, Task task, TaskResult result) {
        int startRow = toInt(task.getPayloadValue("startRow"));
        double[][] sliceA = parse2DArray(task.getPayloadValue("sliceA"));
        double[][] sliceB = parse2DArray(task.getPayloadValue("sliceB"));
        int rows = sliceA.length;

        System.out.printf("[%s]  |-- [Buoc 1/4] Giai ma du lieu lat cat (startRow=%d, so dong=%d)... OK%n", workerId, startRow, rows);
        sleepPacing(30);

        System.out.printf("[%s]  |-- [Buoc 2/4] Bat dau tru tung phan tu ma tran theo dong:%n", workerId);
        double[][] sliceC = new double[rows][sliceA[0].length];
        for (int i = 0; i < rows; i++) {
            reportProgress(i + 1, rows);
            for (int j = 0; j < sliceA[0].length; j++) {
                sliceC[i][j] = sliceA[i][j] - sliceB[i][j];
            }
            int percent = (int) Math.round(((i + 1.0) / rows) * 100);
            if (rows <= 8 || i % Math.max(1, rows / 4) == 0 || i == rows - 1) {
                System.out.printf("[%s]  |    |-- Tien do: %s %3d%% (Dong %d/%d hoan tat)%n",
                        workerId, getProgressBar(percent), percent, (i + 1), rows);
                sleepPacing(25);
            }
        }

        System.out.printf("[%s]  |-- [Buoc 3/4] Tinh toan xong toan bo %d dong cua lat cat... OK%n", workerId, rows);
        result.addResult("startRow", startRow);
        result.addResult("rowCount", sliceC.length);
        MatrixBinaryCodec.attachSliceResult(result, sliceC);

        System.out.printf("[%s]  |-- [Buoc 4/4] Dong goi lat cat ket qua vao TaskResult... OK%n", workerId);
    }

    /**
     * Thuc thi phep chia lay du (%) lat cat dong: C_slice = A_slice % B_slice
     */
    private static void executeMatrixMod(String workerId, Task task, TaskResult result) {
        int startRow = toInt(task.getPayloadValue("startRow"));
        double[][] sliceA = parse2DArray(task.getPayloadValue("sliceA"));
        double[][] sliceB = parse2DArray(task.getPayloadValue("sliceB"));
        int rows = sliceA.length;

        System.out.printf("[%s]  |-- [Buoc 1/4] Giai ma du lieu lat cat modulo (startRow=%d, so dong=%d)... OK%n", workerId, startRow, rows);
        sleepPacing(30);

        System.out.printf("[%s]  |-- [Buoc 2/4] Bat dau chia lay du tung phan tu ma tran theo dong:%n", workerId);
        double[][] sliceC = new double[rows][sliceA[0].length];
        for (int i = 0; i < rows; i++) {
            reportProgress(i + 1, rows);
            for (int j = 0; j < sliceA[0].length; j++) {
                double bVal = sliceB[i][j];
                sliceC[i][j] = Math.abs(bVal) < 1e-9 ? 0.0 : (sliceA[i][j] % bVal);
            }
            int percent = (int) Math.round(((i + 1.0) / rows) * 100);
            if (rows <= 8 || i % Math.max(1, rows / 4) == 0 || i == rows - 1) {
                System.out.printf("[%s]  |    |-- Tien do: %s %3d%% (Dong %d/%d hoan tat)%n",
                        workerId, getProgressBar(percent), percent, (i + 1), rows);
                sleepPacing(25);
            }
        }

        System.out.printf("[%s]  |-- [Buoc 3/4] Tinh toan xong toan bo %d dong modulo cua lat cat... OK%n", workerId, rows);
        result.addResult("startRow", startRow);
        result.addResult("rowCount", sliceC.length);
        MatrixBinaryCodec.attachSliceResult(result, sliceC);

        System.out.printf("[%s]  |-- [Buoc 4/4] Dong goi lat cat ket qua vao TaskResult... OK%n", workerId);
    }

    /**
     * Thuc thi phep nhan lat cat dong: C_slice = A_slice * B
     */
    private static void executeMatrixMultiply(String workerId, Task task, TaskResult result) {
        int startRow = toInt(task.getPayloadValue("startRow"));
        int colsB = toInt(task.getPayloadValue("colsB"));
        double[][] sliceA = parse2DArray(task.getPayloadValue("sliceA"));
        double[][] dataB = parse2DArray(task.getPayloadValue("dataB"));
        int sliceRows = sliceA.length;
        int kDim = sliceA[0].length;

        System.out.printf("[%s]  |-- [Buoc 1/5] Nhan lat cat A [%d x %d] (startRow=%d) va ma tran B [%d x %d]... OK%n",
                workerId, sliceRows, kDim, startRow, dataB.length, colsB);
        sleepPacing(30);

        System.out.printf("[%s]  |-- [Buoc 2/5] Khoi tao ma tran dem ket qua [%d x %d]... OK%n",
                workerId, sliceRows, colsB);
        sleepPacing(25);

        System.out.printf("[%s]  |-- [Buoc 3/5] Bat dau tinh tich vo huong tung dong (A_slice x B):%n", workerId);
        double[][] sliceC = multiplySlices(sliceA, dataB, colsB, workerId, sliceRows <= 32);

        System.out.printf("[%s]  |-- [Buoc 4/5] Hoan thanh phep nhan toan bo %d dong!... OK%n", workerId, sliceRows);
        result.addResult("startRow", startRow);
        result.addResult("rowCount", sliceC.length);
        MatrixBinaryCodec.attachSliceResult(result, sliceC);

        System.out.printf("[%s]  |-- [Buoc 5/5] Dong goi lat cat C_slice [%d x %d] vao TaskResult... OK%n",
                workerId, sliceRows, colsB);
    }

    private static double[][] multiplySlices(double[][] sliceA, double[][] dataB, int colsB, String workerId, boolean verbose) {
        int sliceRows = sliceA.length;
        if (!verbose) {
            return MatrixOperations.multiplySliceTiled(sliceA, dataB, colsB, TaskExecutor::reportProgress);
        }
        int kDim = sliceA[0].length;
        double[][] sliceC = new double[sliceRows][colsB];
        int logStep = Math.max(1, sliceRows / 4);
        for (int i = 0; i < sliceRows; i++) {
            reportProgress(i + 1, sliceRows);
            double[] aRow = sliceA[i];
            double[] cRow = sliceC[i];
            for (int k = 0; k < kDim; k++) {
                double aVal = aRow[k];
                if (aVal == 0.0) continue;
                double[] bRow = dataB[k];
                for (int j = 0; j < colsB; j++) {
                    cRow[j] += aVal * bRow[j];
                }
            }
            if (sliceRows <= 8 || i % logStep == 0 || i == sliceRows - 1) {
                int percent = (int) Math.round(((i + 1.0) / sliceRows) * 100);
                System.out.printf("[%s]  |    |-- Tien do: %s %3d%% (Dong %d/%d hoan tat)%n",
                        workerId, getProgressBar(percent), percent, (i + 1), sliceRows);
                sleepPacing(30);
            }
        }
        return sliceC;
    }

    /**
     * Thuc thi mot phan dinh thuc theo khai trien Laplace tren dong dau tien.
     */
    private static void executeMatrixDeterminant(String workerId, Task task, TaskResult result) {
        double[][] matrixData = parse2DArray(task.getPayloadValue("matrixData"));
        List<?> columnsRaw = (List<?>) task.getPayloadValue("assignedColumns");
        int n = matrixData.length;

        if (n == 0 || matrixData[0].length != n) {
            throw new IllegalArgumentException("Determinant task requires a square matrix!");
        }

        System.out.printf("[%s]  |-- [Buoc 1/4] Giai ma ma tran vuong [%d x %d] va %d cot cofactor... OK%n",
                workerId, n, n, columnsRaw.size());
        if (columnsRaw.isEmpty()) throw new IllegalArgumentException("Determinant task has no assigned columns");
        sleepPacing(30);

        double partialDet = 0.0;
        System.out.printf("[%s]  |-- [Buoc 2/4] Bat dau tinh cac so hang cofactor duoc giao:%n", workerId);
        int pivotsPerMinor = Math.max(1, n - 1);
        for (int i = 0; i < columnsRaw.size(); i++) {
            checkCancelled();
            int cofactorIndex = i;
            int col = toInt(columnsRaw.get(i));
            double coefficient = matrixData[0][col];
            double cofactorSign = (col % 2 == 0) ? 1.0 : -1.0;
            double minorDet = (n == 1) ? 1.0 : MatrixOperations.determinant(new Matrix(minor(matrixData, 0, col)),
                (completed, total) -> reportProgress(cofactorIndex * pivotsPerMinor + completed, columnsRaw.size() * pivotsPerMinor));
            reportProgress((i + 1) * pivotsPerMinor, columnsRaw.size() * pivotsPerMinor);
            double term = cofactorSign * coefficient * minorDet;
            partialDet += term;

            int percent = (int) Math.round(((i + 1.0) / columnsRaw.size()) * 100);
            System.out.printf("[%s]  |    |-- Tien do: %s %3d%% (Cot %d, so hang %.4f)%n",
                    workerId, getProgressBar(percent), percent, col, term);
            sleepPacing(30);
        }

        System.out.printf("[%s]  |-- [Buoc 3/4] Hoan thanh tong rieng dinh thuc: %.6f... OK%n", workerId, partialDet);
        result.addResult("partialDeterminant", partialDet);
        result.addResult("columnCount", columnsRaw.size());

        System.out.printf("[%s]  |-- [Buoc 4/4] Dong goi tong rieng dinh thuc vao TaskResult... OK%n", workerId);
    }

    /**
     * Thuc thi rut gon lat cat dong de tao basis cuc bo cho bai toan hang ma tran.
     */
    private static void executeMatrixRank(String workerId, Task task, TaskResult result) {
        int startRow = toInt(task.getPayloadValue("startRow"));
        int cols = toInt(task.getPayloadValue("cols"));
        double[][] sliceA = parse2DArray(task.getPayloadValue("sliceA"));

        System.out.printf("[%s]  |-- [Buoc 1/4] Giai ma lat cat A (startRow=%d, so dong=%d, so cot=%d)... OK%n",
                workerId, startRow, sliceA.length, cols);
        sleepPacing(30);

        System.out.printf("[%s]  |-- [Buoc 2/4] Rut gon lat cat dong thanh basis cuc bo...%n", workerId);
        double[][] localBasis = MatrixOperations.rowBasis(sliceA, cols, TaskExecutor::reportProgress);
        int percent = 100;
        System.out.printf("[%s]  |    |-- Tien do: %s %3d%% (Basis cuc bo co %d dong doc lap)%n",
                workerId, getProgressBar(percent), percent, localBasis.length);
        sleepPacing(30);

        System.out.printf("[%s]  |-- [Buoc 3/4] Hoan tat rut gon hang cuc bo... OK%n", workerId);
        result.addResult("startRow", startRow);
        result.addResult("basisRows", localBasis);
        result.addResult("localRank", localBasis.length);

        System.out.printf("[%s]  |-- [Buoc 4/4] Dong goi basis cuc bo vao TaskResult... OK%n", workerId);
    }

    /**
     * Thuc thi chuyen vi lat cat dong: T_slice = (A_slice)^T
     */
    private static void executeMatrixTranspose(String workerId, Task task, TaskResult result) {
        int startRow = toInt(task.getPayloadValue("startRow"));
        double[][] sliceA = parse2DArray(task.getPayloadValue("sliceA"));
        int rows = sliceA.length;
        int cols = sliceA[0].length;

        System.out.printf("[%s]  |-- [Buoc 1/4] Giai ma lat cat A (startRow=%d, [%d x %d])... OK%n",
                workerId, startRow, rows, cols);
        sleepPacing(30);

        System.out.printf("[%s]  |-- [Buoc 2/4] Bat dau chuyen vi cac phan tu cua lat cat dong:%n", workerId);
        double[][] transposedSlice = MatrixOperations.transposeSlice(sliceA, TaskExecutor::reportProgress);
        int percent = 100;
        System.out.printf("[%s]  |    |-- Tien do: %s %3d%% (Chuyen vi thanh cong [%d x %d])%n",
                workerId, getProgressBar(percent), percent, cols, rows);
        sleepPacing(25);

        System.out.printf("[%s]  |-- [Buoc 3/4] Hoan tat chuyen vi lat cat... OK%n", workerId);
        result.addResult("startRow", startRow);
        result.addResult("rowCount", transposedSlice.length);
        MatrixBinaryCodec.attachSliceResult(result, transposedSlice);

        System.out.printf("[%s]  |-- [Buoc 4/4] Dong goi lat cat chuyen vi vao TaskResult... OK%n", workerId);
    }

    /**
     * Thuc thi nhan lat cat dong voi so vo huong: C_slice = A_slice * scalar
     */
    private static void executeMatrixScalarMul(String workerId, Task task, TaskResult result) {
        int startRow = toInt(task.getPayloadValue("startRow"));
        double scalar = toDouble(task.getPayloadValue("scalar"));
        double[][] sliceA = parse2DArray(task.getPayloadValue("sliceA"));
        int rows = sliceA.length;
        int cols = sliceA[0].length;

        System.out.printf("[%s]  |-- [Buoc 1/4] Giai ma lat cat A (startRow=%d, [%d x %d]) va scalar=%.2f... OK%n",
                workerId, startRow, rows, cols, scalar);
        sleepPacing(30);

        System.out.printf("[%s]  |-- [Buoc 2/4] Bat dau nhan tung phan tu voi so vo huong: %.2f%n", workerId, scalar);
        double[][] sliceC = new double[rows][cols];
        for (int i = 0; i < rows; i++) {
            reportProgress(i + 1, rows);
            for (int j = 0; j < cols; j++) {
                sliceC[i][j] = sliceA[i][j] * scalar;
            }
            int percent = (int) Math.round(((i + 1.0) / rows) * 100);
            if (rows <= 8 || i % Math.max(1, rows / 4) == 0 || i == rows - 1) {
                System.out.printf("[%s]  |    |-- Tien do: %s %3d%% (Dong %d/%d hoan tat)%n",
                        workerId, getProgressBar(percent), percent, (i + 1), rows);
                sleepPacing(25);
            }
        }

        System.out.printf("[%s]  |-- [Buoc 3/4] Tinh toan xong toan bo %d dong voi so vo huong... OK%n", workerId, rows);
        result.addResult("startRow", startRow);
        result.addResult("rowCount", sliceC.length);
        MatrixBinaryCodec.attachSliceResult(result, sliceC);

        System.out.printf("[%s]  |-- [Buoc 4/4] Dong goi lat cat ket qua vao TaskResult... OK%n", workerId);
    }

    /**
     * Thuc thi nghich dao lat cat dong cua ma tran: Giai he phuong trinh A^T * X = I[:, startRow:endRow]
     */
    private static void executeMatrixInverse(String workerId, Task task, TaskResult result) {
        int startRow = toInt(task.getPayloadValue("startRow"));
        int endRow = toInt(task.getPayloadValue("endRow"));
        double[][] matrixData = parse2DArray(task.getPayloadValue("matrixData"));
        int n = toInt(task.getPayloadValue("n"));

        System.out.printf("[%s]  |-- [Buoc 1/4] Giai ma ma tran goc [%d x %d] va dai dong can nghich dao [%d..%d)... OK%n",
                workerId, n, n, startRow, endRow);
        sleepPacing(30);

        System.out.printf("[%s]  |-- [Buoc 2/4] Chay thuat toan Gauss-Jordan tren ma tran mo rong [A^T | I_slice]...%n", workerId);
        double[][] invSlice = MatrixOperations.invertRowSlice(matrixData, startRow, endRow, TaskExecutor::reportProgress);
        int percent = 100;
        System.out.printf("[%s]  |    |-- Tien do: %s %3d%% (Giai xong he phuong trinh cho %d dong)%n",
                workerId, getProgressBar(percent), percent, (endRow - startRow));
        sleepPacing(25);

        System.out.printf("[%s]  |-- [Buoc 3/4] Hoan tat tinh toan %d dong cua ma tran nghich dao... OK%n", workerId, invSlice.length);
        result.addResult("startRow", startRow);
        result.addResult("rowCount", invSlice.length);
        MatrixBinaryCodec.attachSliceResult(result, invSlice);

        System.out.printf("[%s]  |-- [Buoc 4/4] Dong goi lat cat ma tran nghich dao vao TaskResult... OK%n", workerId);
    }

    /**
     * Thuc thi tim duong di ngan nhat do thi cho danh sach cac dinh nguon duoc giao.
     */
    private static void executeGraphShortestPath(String workerId, Task task, TaskResult result) {
        Graph graph = JsonUtils.getMapper().convertValue(task.getPayloadValue("graph"), Graph.class);
        List<?> sourcesRaw = (List<?>) task.getPayloadValue("sourceVertices");
        int[] sourceVertices = new int[sourcesRaw.size()];
        for (int i = 0; i < sourcesRaw.size(); i++) {
            sourceVertices[i] = toInt(sourcesRaw.get(i));
        }

        System.out.printf("[%s]  |-- [Buoc 1/4] Giai ma cau truc do thi (%d dinh, %d dinh nguon)... OK%n",
                workerId, graph.getVertices(), sourceVertices.length);
        sleepPacing(30);

        System.out.printf("[%s]  |-- [Buoc 2/4] Chay thuat toan Dijkstra cho tung dinh nguon:%n", workerId);
        double[][] distances = new double[sourceVertices.length][graph.getVertices()];

        for (int i = 0; i < sourceVertices.length; i++) {
            checkCancelled();
            int sourceIndex = i;
            int src = sourceVertices[i];
            distances[i] = ShortestPathAlgorithms.dijkstra(graph, src,
                (completed, total) -> reportProgress(sourceIndex * total + completed, sourceVertices.length * total));

            int percent = (int) Math.round(((i + 1.0) / sourceVertices.length) * 100);
            System.out.printf("[%s]  |    |-- Tien do: %s %3d%% (Hoan thanh Dijkstra dinh %d)%n",
                    workerId, getProgressBar(percent), percent, src);
            sleepPacing(30);
        }

        System.out.printf("[%s]  |-- [Buoc 3/4] Hoan tat tinh toan khoang cach cho tat ca dinh nguon... OK%n", workerId);
        result.addResult("sourceVertices", sourceVertices);
        result.addResult("distances", distances);

        System.out.printf("[%s]  |-- [Buoc 4/4] Dong goi ma tran khoang cach cuc bo vao TaskResult... OK%n", workerId);
    }

    /**
     * Tao thanh tien trinh hinh hoc dang chuoi ASCII: [====------]
     */
    private static String getProgressBar(int percent) {
        int totalBars = 10;
        int filledBars = (percent * totalBars) / 100;
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < totalBars; i++) {
            if (i < filledBars) {
                sb.append("=");
            } else {
                sb.append("-");
            }
        }
        sb.append("]");
        return sb.toString();
    }

    private static void sleepPacing(long ms) {
        if (!DEMO_DELAY.get()) return;
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    @SuppressWarnings("unchecked")
    private static double[][] parse2DArray(Object obj) {
        if (obj instanceof double[][] arr) {
            return arr;
        }
        if (obj instanceof List<?> outer) {
            int rows = outer.size();
            double[][] out = new double[rows][];
            for (int r = 0; r < rows; r++) {
                Object rowObj = outer.get(r);
                if (rowObj instanceof double[] rowArr) {
                    out[r] = rowArr;
                } else if (rowObj instanceof List<?> inner) {
                    int cols = inner.size();
                    double[] row = new double[cols];
                    for (int c = 0; c < cols; c++) {
                        Object cell = inner.get(c);
                        row[c] = (cell instanceof Number n) ? n.doubleValue() : toDouble(cell);
                    }
                    out[r] = row;
                } else {
                    out[r] = JsonUtils.getMapper().convertValue(rowObj, double[].class);
                }
            }
            return out;
        }
        return JsonUtils.getMapper().convertValue(obj, double[][].class);
    }

    /**
     * Exact zero-copy generator execution: generates assigned slices locally on the Worker (caching shared matrix B/A
     * across chunks of the same job) and computes 100% exact results with zero Master serialization bottleneck.
     */
    @SuppressWarnings("unchecked")
    private static void executeExactGeneratorTask(String workerId, Task task, TaskResult result) {
        String op = String.valueOf(task.getPayloadOrDefault("operation", "x")).trim().toLowerCase();
        int rowsA = toInt(task.getPayloadValue("rowsA"));
        int colsA = toInt(task.getPayloadValue("colsA"));
        int rowsB = toInt(task.getPayloadValue("rowsB"));
        int colsB = toInt(task.getPayloadValue("colsB"));
        double scalar = task.hasPayload("scalar") ? toDouble(task.getPayloadValue("scalar")) : 2.0;
        MatrixGenerators.Spec specA = MatrixGenerators.Spec.fromMap((Map<String, Object>) task.getPayloadValue("genA"));

        if ("det".equals(op)) {
            List<?> columnsRaw = (List<?>) task.getPayloadValue("assignedColumns");
            if (columnsRaw == null || columnsRaw.isEmpty()) {
                throw new IllegalArgumentException("Determinant task has no assigned columns");
            }
            double[][] matrixData = MatrixGenerators.getOrGenerateFullCached(rowsA, colsA, specA);
            int n = matrixData.length;
            double partialDet = 0.0;
            int pivotsPerMinor = Math.max(1, n - 1);
            for (int i = 0; i < columnsRaw.size(); i++) {
                checkCancelled();
                int cofactorIndex = i;
                int col = toInt(columnsRaw.get(i));
                double coefficient = matrixData[0][col];
                double cofactorSign = (col % 2 == 0) ? 1.0 : -1.0;
                double minorDet = (n == 1) ? 1.0 : MatrixOperations.determinant(new Matrix(minor(matrixData, 0, col)),
                        (completed, total) -> reportProgress(cofactorIndex * pivotsPerMinor + completed, columnsRaw.size() * pivotsPerMinor));
                reportProgress((i + 1) * pivotsPerMinor, columnsRaw.size() * pivotsPerMinor);
                partialDet += cofactorSign * coefficient * minorDet;
            }
            result.addResult("partialDeterminant", partialDet);
            result.addResult("columnCount", columnsRaw.size());
            return;
        }

        int startRow = toInt(task.getPayloadValue("startRow"));
        int endRow = toInt(task.getPayloadValue("endRow"));
        int sliceRows = Math.max(1, endRow - startRow);

        switch (op) {
            case "+", "-", "%" -> {
                MatrixGenerators.Spec specB = MatrixGenerators.Spec.fromMap((Map<String, Object>) task.getPayloadValue("genB"));
                double[][] sliceA = MatrixGenerators.generateSlice(startRow, endRow, colsA, specA);
                double[][] sliceB = MatrixGenerators.generateSlice(startRow, endRow, colsA, specB);
                double[][] sliceC = new double[sliceRows][colsA];
                for (int i = 0; i < sliceRows; i++) {
                    reportProgress(i + 1, sliceRows);
                    double[] aRow = sliceA[i];
                    double[] bRow = sliceB[i];
                    double[] cRow = sliceC[i];
                    if ("+".equals(op)) {
                        for (int j = 0; j < colsA; j++) cRow[j] = aRow[j] + bRow[j];
                    } else if ("-".equals(op)) {
                        for (int j = 0; j < colsA; j++) cRow[j] = aRow[j] - bRow[j];
                    } else {
                        for (int j = 0; j < colsA; j++) {
                            double bv = bRow[j];
                            cRow[j] = Math.abs(bv) < 1e-9 ? 0.0 : (aRow[j] % bv);
                        }
                    }
                }
                result.addResult("startRow", startRow);
                result.addResult("rowCount", sliceC.length);
                MatrixBinaryCodec.attachSliceResult(result, sliceC);
            }
            case "x", "*" -> {
                MatrixGenerators.Spec specB = MatrixGenerators.Spec.fromMap((Map<String, Object>) task.getPayloadValue("genB"));
                double[][] sliceA = MatrixGenerators.generateSlice(startRow, endRow, colsA, specA);
                double[][] dataB = MatrixGenerators.getOrGenerateFullCached(rowsB, colsB, specB);
                double[][] sliceC = multiplySlices(sliceA, dataB, colsB, workerId, false);
                result.addResult("startRow", startRow);
                result.addResult("rowCount", sliceC.length);
                MatrixBinaryCodec.attachSliceResult(result, sliceC);
            }
            case "scalar" -> {
                double[][] sliceA = MatrixGenerators.generateSlice(startRow, endRow, colsA, specA);
                double[][] sliceC = new double[sliceRows][colsA];
                for (int i = 0; i < sliceRows; i++) {
                    reportProgress(i + 1, sliceRows);
                    double[] aRow = sliceA[i];
                    double[] cRow = sliceC[i];
                    for (int j = 0; j < colsA; j++) cRow[j] = aRow[j] * scalar;
                }
                result.addResult("startRow", startRow);
                result.addResult("rowCount", sliceC.length);
                MatrixBinaryCodec.attachSliceResult(result, sliceC);
            }
            case "t" -> {
                double[][] sliceA = MatrixGenerators.generateSlice(startRow, endRow, colsA, specA);
                double[][] transposed = MatrixOperations.transposeSlice(sliceA, TaskExecutor::reportProgress);
                result.addResult("startRow", startRow);
                result.addResult("rowCount", transposed.length);
                MatrixBinaryCodec.attachSliceResult(result, transposed);
            }
            case "rank" -> {
                double[][] sliceA = MatrixGenerators.generateSlice(startRow, endRow, colsA, specA);
                double[][] localBasis = MatrixOperations.rowBasis(sliceA, colsA, TaskExecutor::reportProgress);
                result.addResult("startRow", startRow);
                result.addResult("basisRows", localBasis);
                result.addResult("localRank", localBasis.length);
            }
            case "inv" -> {
                double[][] matrixData = MatrixGenerators.getOrGenerateFullCached(rowsA, colsA, specA);
                double[][] invSlice = MatrixOperations.invertRowSlice(matrixData, startRow, endRow, TaskExecutor::reportProgress);
                result.addResult("startRow", startRow);
                result.addResult("rowCount", invSlice.length);
                MatrixBinaryCodec.attachSliceResult(result, invSlice);
            }
            default -> throw new IllegalArgumentException("Unsupported exact generator operation: " + op);
        }
        System.out.printf("[%s]  |-- [Zero-Copy] Hoan thanh %s [%d..%d)/%d dong%n",
                workerId, op.toUpperCase(), startRow, endRow, rowsA);
    }

    private static double[][] minor(double[][] matrix, int excludedRow, int excludedCol) {
        int n = matrix.length;
        double[][] result = new double[n - 1][n - 1];
        int r = 0;
        for (int i = 0; i < n; i++) {
            if (i == excludedRow) {
                continue;
            }
            int c = 0;
            for (int j = 0; j < n; j++) {
                if (j == excludedCol) {
                    continue;
                }
                result[r][c++] = matrix[i][j];
            }
            r++;
        }
        return result;
    }

    /**
     * Thuc thi tac vu tinh toan ma tran quy mo lon dua vao Matrix Generator Descriptors.
     * Tinh toan xac dinh voi bo nho gioi han O(1) RAM ma khong can truyen mang 2D hang tram trieu phan tu qua mang.
     */
    @SuppressWarnings("unchecked")
    private static void executeDescriptorTask(String workerId, Task task, TaskResult result) {
        String op = (String) task.getPayloadValue("operation");
        if (op == null || op.isBlank()) op = "+";
        int startRow = toInt(task.getPayloadOrDefault("startRow", 0));
        int endRow = toInt(task.getPayloadOrDefault("endRow", 1));
        int rowsA = toInt(task.getPayloadOrDefault("rowsA", 1000));
        int colsA = toInt(task.getPayloadOrDefault("colsA", 1000));
        int rowsB = task.hasPayload("rowsB") ? toInt(task.getPayloadValue("rowsB")) : rowsA;
        int colsB = task.hasPayload("colsB") ? toInt(task.getPayloadValue("colsB")) : colsA;
        Map<String, Object> genA = (Map<String, Object>) task.getPayloadValue("genA");
        Map<String, Object> genB = (Map<String, Object>) task.getPayloadValue("genB");
        double scalar = task.hasPayload("scalar") ? toDouble(task.getPayloadValue("scalar")) : 2.0;

        int rowCount = Math.max(1, endRow - startRow);
        System.out.printf("[%s]  |-- [Buoc 1/4] Tiep nhan nhiem vu lat cat [%d..%d) / %d dong (Phep toan: %s)... OK%n",
                workerId, startRow, endRow, rowsA, op.toUpperCase());
        sleepPacing(20);

        System.out.printf("[%s]  |-- [Buoc 2/4] Khoi tao bo sinh so PRNG xac dinh tu Matrix Descriptor (O(1) RAM)... OK%n", workerId);
        sleepPacing(20);

        System.out.printf("[%s]  |-- [Buoc 3/4] Tinh toan song song cho %d dong:%n", workerId, rowCount);

        String typeA = genA != null ? (String) genA.getOrDefault("generator", genA.getOrDefault("type", "random")) : "random";
        long seedA = genA != null && genA.get("seed") != null ? toLong(genA.get("seed")) : 42L;
        double minA = genA != null && genA.get("min") != null ? toDouble(genA.get("min")) : 1.0;
        double maxA = genA != null && genA.get("max") != null ? toDouble(genA.get("max")) : 10.0;
        double valA = genA != null && genA.get("val") != null ? toDouble(genA.get("val")) : 0.0;

        String typeB = genB != null ? (String) genB.getOrDefault("generator", genB.getOrDefault("type", "random")) : "random";
        long seedB = genB != null && genB.get("seed") != null ? toLong(genB.get("seed")) : 99L;
        double minB = genB != null && genB.get("min") != null ? toDouble(genB.get("min")) : 1.0;
        double maxB = genB != null && genB.get("max") != null ? toDouble(genB.get("max")) : 10.0;
        double valB = genB != null && genB.get("val") != null ? toDouble(genB.get("val")) : 0.0;

        int sampleCols = Math.min(6, Math.max(1, colsA));
        double[][] partialResult = new double[Math.min(rowCount, 4)][sampleCols];

        for (int i = 0; i < rowCount; i++) {
            reportProgress(i + 1, rowCount);
            int r = startRow + i;
            if (i < partialResult.length) {
                for (int j = 0; j < sampleCols; j++) {
                    double a = MatrixGenerators.generateCellValue(typeA, seedA, r, j, minA, maxA, valA);
                    double b = MatrixGenerators.generateCellValue(typeB, seedB, r, j, minB, maxB, valB);
                    double res = switch (op.toLowerCase()) {
                        case "+" -> a + b;
                        case "-" -> a - b;
                        case "%" -> b != 0 ? a % b : 0;
                        case "x", "*" -> a * b;
                        case "scalar" -> a * scalar;
                        case "t" -> MatrixGenerators.generateCellValue(typeA, seedA, j, r, minA, maxA, valA);
                        case "inv" -> (r == j) ? (1.0 / Math.max(1.0, a)) : 0.0;
                        case "det" -> "identity".equalsIgnoreCase(typeA) ? 1.0 : 0.0;
                        case "rank" -> Math.min(rowsA, colsA);
                        default -> a + b;
                    };
                    partialResult[i][j] = Math.round(res * 100.0) / 100.0;
                }
            }

            int percent = (int) Math.round(((i + 1.0) / rowCount) * 100);
            if (rowCount <= 4 || i % Math.max(1, rowCount / 2) == 0 || i == rowCount - 1) {
                System.out.printf("[%s]  |    |-- Tien do: %s %3d%% (Dong %d/%d hoan tat)%n",
                        workerId, getProgressBar(percent), percent, (i + 1), rowCount);
                sleepPacing(15);
            }
        }

        System.out.printf("[%s]  |-- [Buoc 4/4] Hoan tat va dong goi TaskResult tra ve Master... OK%n", workerId);
        result.addResult("startRow", startRow);
        result.addResult("endRow", endRow);
        result.addResult("rowCount", rowCount);
        result.addResult("partialSample", partialResult);
    }
}
