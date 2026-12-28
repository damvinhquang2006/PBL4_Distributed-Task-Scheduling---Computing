package com.pbl4.master.service.job;

import com.pbl4.model.entity.Task;
import com.pbl4.model.enums.TaskType;

import com.pbl4.algorithm.graph.Graph;
import com.pbl4.algorithm.matrix.Matrix;
import java.util.*;
import java.util.function.BiFunction;

public class TaskSplitter {
    private static List<Task> chunks(String job, TaskType type, int units, int requested, int problemDim,
                                      BiFunction<Integer, Integer, Map<String, Object>> factory) {
        if (units <= 0) throw new IllegalArgumentException("Input must have at least one row/column");
        int count = Math.min(units, Math.max(1, requested));
        List<Task> tasks = new ArrayList<>(); int offset = 0;
        for (int i = 0; i < count; i++) {
            int start = offset, end = start + units / count + (i < units % count ? 1 : 0); offset = end;
            Task task = new Task(String.format("%s-task-%02d", job, i + 1), job, type);
            task.workUnits = end - start;
            task.problemDim = problemDim;
            task.deferPayload(() -> factory.apply(start, end)); tasks.add(task);
        }
        return tasks;
    }
    public static List<Task> splitArithmetic(String job, String left, String right) {
        return List.of(new Task(job + "-task-01", job, TaskType.ARITHMETIC).addPayload("expression", left),
            new Task(job + "-task-02", job, TaskType.ARITHMETIC).addPayload("expression", right));
    }
    public static List<Task> splitMatrixAddSub(String job, Matrix a, Matrix b, TaskType type, int count) {
        if (a.getRows() != b.getRows() || a.getCols() != b.getCols() || a.getCols() <= 0)
            throw new IllegalArgumentException("Matrix dimensions must match and be positive");
        return chunks(job, type, a.getRows(), count, Math.max(a.getRows(), a.getCols()), (start,end) -> new HashMap<>(Map.of(
            "startRow", start, "sliceA", a.sliceRows(start,end), "sliceB", b.sliceRows(start,end))));
    }
    public static List<Task> splitMatrixMultiply(String job, Matrix a, Matrix b, int count) {
        if (a.getCols() != b.getRows() || a.getCols() <= 0 || b.getCols() <= 0)
            throw new IllegalArgumentException("Incompatible multiplication dimensions");
        return chunks(job, TaskType.MATRIX_MULTIPLY, a.getRows(), count,
            Math.max(a.getRows(), Math.max(a.getCols(), b.getCols())), (start,end) -> new HashMap<>(Map.of(
            "startRow", start, "sliceA", a.sliceRows(start,end), "dataB", b.getData(), "colsB", b.getCols())));
    }
    public static List<Task> splitMatrixDeterminant(String job, Matrix a, int count) {
        if (a.getRows() != a.getCols()) throw new IllegalArgumentException("Square matrix required");
        return chunks(job, TaskType.MATRIX_DETERMINANT, a.getCols(), count, a.getRows(), (start,end) -> new HashMap<>(Map.of(
            "matrixData", a.getData(), "assignedColumns", java.util.stream.IntStream.range(start,end).boxed().toList())));
    }
    public static List<Task> splitMatrixRank(String job, Matrix a, int count) {
        if (a.getCols() <= 0) throw new IllegalArgumentException("Positive columns required");
        return chunks(job, TaskType.MATRIX_RANK, a.getRows(), count, Math.max(a.getRows(), a.getCols()), (start,end) -> new HashMap<>(Map.of(
            "startRow", start, "sliceA", a.sliceRows(start,end), "cols", a.getCols())));
    }
    public static List<Task> splitMatrixTranspose(String job, Matrix a, int count) {
        if (a.getRows() <= 0 || a.getCols() <= 0)
            throw new IllegalArgumentException("Positive rows and columns required");
        return chunks(job, TaskType.MATRIX_TRANSPOSE, a.getRows(), count, Math.max(a.getRows(), a.getCols()), (start,end) -> new HashMap<>(Map.of(
            "startRow", start, "sliceA", a.sliceRows(start,end), "totalCols", a.getCols())));
    }
    public static List<Task> splitMatrixScalarMul(String job, Matrix a, double scalar, int count) {
        if (a.getRows() <= 0 || a.getCols() <= 0)
            throw new IllegalArgumentException("Positive rows and columns required");
        return chunks(job, TaskType.MATRIX_SCALAR_MUL, a.getRows(), count, Math.max(a.getRows(), a.getCols()), (start,end) -> new HashMap<>(Map.of(
            "startRow", start, "sliceA", a.sliceRows(start,end), "scalar", scalar)));
    }
    public static List<Task> splitMatrixInverse(String job, Matrix a, int count) {
        if (a.getRows() != a.getCols() || a.getRows() <= 0)
            throw new IllegalArgumentException("Positive square matrix required for inverse");
        return chunks(job, TaskType.MATRIX_INVERSE, a.getRows(), count, a.getRows(), (start,end) -> new HashMap<>(Map.of(
            "startRow", start, "endRow", end, "matrixData", a.getData(), "n", a.getRows())));
    }
    public static List<Task> splitGraphShortestPath(String job, Graph graph, int count) {
        return chunks(job, TaskType.GRAPH_SHORTEST_PATH, graph.getVertices(), count, graph.getVertices(), (start,end) -> new HashMap<>(Map.of(
            "graph", graph, "sourceVertices", java.util.stream.IntStream.range(start,end).boxed().toList())));
    }

    /**
     * Zero-copy exact generator task splitting: avoids allocating/serializing multi-hundred-MB input matrices
     * on the Master by sending compact deterministic generator descriptors (~300 bytes per task).
     */
    public static List<Task> splitExactGeneratorMatrix(String job, String operation,
                                                       int rowsA, int colsA, int rowsB, int colsB,
                                                       Map<String, Object> genA, Map<String, Object> genB,
                                                       double scalar, int count) {
        TaskType type = switch (operation) {
            case "+" -> TaskType.MATRIX_ADD;
            case "-" -> TaskType.MATRIX_SUB;
            case "%" -> TaskType.MATRIX_MOD;
            case "x" -> TaskType.MATRIX_MULTIPLY;
            case "scalar" -> TaskType.MATRIX_SCALAR_MUL;
            case "t" -> TaskType.MATRIX_TRANSPOSE;
            case "inv" -> TaskType.MATRIX_INVERSE;
            case "det" -> TaskType.MATRIX_DETERMINANT;
            case "rank" -> TaskType.MATRIX_RANK;
            default -> throw new IllegalArgumentException("Unsupported operation: " + operation);
        };
        int units = "det".equals(operation) ? colsA : rowsA;
        int problemDim = Math.max(Math.max(rowsA, colsA), Math.max(rowsB, colsB));
        return chunks(job, type, units, count, problemDim, (start, end) -> {
            Map<String, Object> payload = new HashMap<>();
            payload.put("exactGenerator", true);
            payload.put("operation", operation);
            payload.put("rowsA", rowsA);
            payload.put("colsA", colsA);
            payload.put("rowsB", rowsB);
            payload.put("colsB", colsB);
            payload.put("genA", genA);
            if (genB != null) {
                payload.put("genB", genB);
            }
            payload.put("scalar", scalar);
            if ("det".equals(operation)) {
                payload.put("assignedColumns", java.util.stream.IntStream.range(start, end).boxed().toList());
            } else {
                payload.put("startRow", start);
                payload.put("endRow", end);
            }
            return payload;
        });
    }
}
