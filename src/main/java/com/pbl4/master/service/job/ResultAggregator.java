package com.pbl4.master.service.job;

import com.pbl4.algorithm.matrix.Matrix;
import com.pbl4.model.entity.Job;
import com.pbl4.model.entity.TaskResult;
import com.pbl4.common.util.JsonUtils;
import com.pbl4.common.util.MatrixBinaryCodec;

import java.util.Comparator;
import java.util.List;

/**
 * Bo phan tong hop cac ket qua con (sub-results) tu cac Worker gui ve thanh ket qua hoan chinh cua Job.
 */
public class ResultAggregator {

    public static double toDouble(Object obj) {
        if (obj == null) return 0.0;
        if (obj instanceof Number n) return n.doubleValue();
        if (obj instanceof String s) {
            try {
                return Double.parseDouble(s.trim());
            } catch (NumberFormatException ignored) {}
        }
        return 0.0;
    }

    public static int toInt(Object obj) {
        if (obj == null) return 0;
        if (obj instanceof Number n) return n.intValue();
        if (obj instanceof String s) {
            try {
                return Integer.parseInt(s.trim());
            } catch (NumberFormatException ignored) {}
        }
        return 0;
    }

    /**
     * Tong hop bieu thuc khoi dau: Lay ket qua Task 1 (VD: 3) va Task 2 (VD: 6), tinh 3 + 6 = 9.
     */
    public static double aggregateArithmetic(Job job, String topOperator) {
        List<TaskResult> results = job.getResults().values().stream()
                .sorted(Comparator.comparing(TaskResult::getTaskId))
                .toList();

        if (results.size() < 2) {
            throw new IllegalStateException("Can it nhat 2 ket qua de tong hop bieu thuc!");
        }

        double val1 = toDouble(results.get(0).getResultValue("value"));
        double val2 = toDouble(results.get(1).getResultValue("value"));

        double finalRes;
        switch (topOperator) {
            case "+":
                finalRes = val1 + val2;
                break;
            case "-":
                finalRes = val1 - val2;
                break;
            case "*":
                finalRes = val1 * val2;
                break;
            case "/":
                finalRes = val1 / val2;
                break;
            default:
                finalRes = val1 + val2;
        }

        job.setFinalOutput(finalRes);
        return finalRes;
    }

    /**
     * Tong hop cac lat cat ma tran tu cac Worker thanh ma tran ket qua hoan chinh.
     * Xu ly song song cac lat cat dong roi nhau de giam thoi gian gom ket qua tren Master.
     */
    public static Matrix aggregateMatrix(Job job, int totalRows, int totalCols) {
        Matrix resultMatrix = new Matrix(totalRows, totalCols);
        double[][] dest = resultMatrix.getData();
        List<TaskResult> results = List.copyOf(job.getResults().values());
        for (TaskResult taskResult : results) {
            if (!taskResult.isSuccess()) {
                throw new RuntimeException("Task " + taskResult.getTaskId() + " that bai: " + taskResult.getErrorMessage());
            }
        }

        long totalCells = (long) totalRows * totalCols;
        if (results.size() > 1 && totalCells >= 100_000L) {
            results.parallelStream().forEach(taskResult -> copyMatrixSliceInto(dest, taskResult));
        } else {
            for (TaskResult taskResult : results) {
                copyMatrixSliceInto(dest, taskResult);
            }
        }

        job.setFinalOutput(resultMatrix);
        return resultMatrix;
    }

    private static void copyMatrixSliceInto(double[][] dest, TaskResult taskResult) {
        int startRow = toInt(taskResult.getResultValue("startRow"));
        byte[] binarySlice = taskResult.getBinarySlice();
        if (binarySlice != null) {
            MatrixBinaryCodec.decodeInto(binarySlice, dest, startRow);
            return;
        }
        Object rawSlice = taskResult.getResultValue("sliceResult");
        if (rawSlice instanceof double[][] arr) {
            for (int i = 0; i < arr.length; i++) {
                System.arraycopy(arr[i], 0, dest[startRow + i], 0, arr[i].length);
            }
        } else if (rawSlice instanceof List<?> outer) {
            for (int i = 0; i < outer.size(); i++) {
                Object rowObj = outer.get(i);
                double[] targetRow = dest[startRow + i];
                if (rowObj instanceof double[] rowArr) {
                    System.arraycopy(rowArr, 0, targetRow, 0, rowArr.length);
                } else if (rowObj instanceof List<?> inner) {
                    int cols = Math.min(targetRow.length, inner.size());
                    for (int c = 0; c < cols; c++) {
                        Object cell = inner.get(c);
                        targetRow[c] = (cell instanceof Number n) ? n.doubleValue() : toDouble(cell);
                    }
                } else {
                    double[] converted = JsonUtils.getMapper().convertValue(rowObj, double[].class);
                    System.arraycopy(converted, 0, targetRow, 0, converted.length);
                }
            }
        } else {
            double[][] sliceData = parse2DArray(rawSlice);
            for (int i = 0; i < sliceData.length; i++) {
                System.arraycopy(sliceData[i], 0, dest[startRow + i], 0, sliceData[i].length);
            }
        }
    }

    /**
     * Tong hop cac lat cat ma tran chuyen vi tu cac Worker thanh ma tran chuyen vi hoan chinh A^T.
     * Ma tran goc co kich thuoc origRows x origCols, ma tran ket qua co kich thuoc origCols x origRows.
     */
    public static Matrix aggregateMatrixTranspose(Job job, int origRows, int origCols) {
        Matrix resultMatrix = new Matrix(origCols, origRows);
        double[][] data = resultMatrix.getData();
        List<TaskResult> results = List.copyOf(job.getResults().values());
        for (TaskResult taskResult : results) {
            if (!taskResult.isSuccess()) {
                throw new RuntimeException("Task " + taskResult.getTaskId() + " that bai: " + taskResult.getErrorMessage());
            }
        }

        long totalCells = (long) origRows * origCols;
        if (results.size() > 1 && totalCells >= 100_000L) {
            results.parallelStream().forEach(taskResult -> copyTransposeSliceInto(data, taskResult));
        } else {
            for (TaskResult taskResult : results) {
                copyTransposeSliceInto(data, taskResult);
            }
        }

        job.setFinalOutput(resultMatrix);
        return resultMatrix;
    }

    private static void copyTransposeSliceInto(double[][] data, TaskResult taskResult) {
        int startRow = toInt(taskResult.getResultValue("startRow"));
        byte[] binarySlice = taskResult.getBinarySlice();
        if (binarySlice != null) {
            MatrixBinaryCodec.decodeTransposeInto(binarySlice, data, startRow);
            return;
        }
        double[][] sliceData = parse2DArray(taskResult.getResultValue("sliceResult"));
        int sliceRows = sliceData.length;
        int sliceCols = sliceData[0].length;
        for (int i = 0; i < sliceRows; i++) {
            System.arraycopy(sliceData[i], 0, data[i], startRow, sliceCols);
        }
    }

    /**
     * Tong hop ket qua tim duong di ngan nhat cua cac nhom dinh thanh ma tran khoang cach toan the.
     */
    public static double[][] aggregateGraphShortestPath(Job job, int totalVertices) {
        double[][] allDist = new double[totalVertices][totalVertices];

        for (TaskResult taskResult : job.getResults().values()) {
            if (!taskResult.isSuccess()) {
                throw new RuntimeException("Task " + taskResult.getTaskId() + " that bai: " + taskResult.getErrorMessage());
            }

            List<?> sources = (List<?>) taskResult.getResultValue("sourceVertices");
            double[][] distances = parse2DArray(taskResult.getResultValue("distances"));

            for (int i = 0; i < sources.size(); i++) {
                int src = toInt(sources.get(i));
                System.arraycopy(distances[i], 0, allDist[src], 0, totalVertices);
            }
        }

        job.setFinalOutput(allDist);
        return allDist;
    }

    /**
     * Tong hop cac tong rieng cofactor thanh dinh thuc cuoi cung.
     */
    public static double aggregateMatrixDeterminant(Job job) {
        double determinant = 0.0;
        for (TaskResult taskResult : job.getResults().values()) {
            if (!taskResult.isSuccess()) {
                throw new RuntimeException("Task " + taskResult.getTaskId() + " that bai: " + taskResult.getErrorMessage());
            }
            determinant += toDouble(taskResult.getResultValue("partialDeterminant"));
        }

        job.setFinalOutput(determinant);
        return determinant;
    }

    /**
     * Tong hop basis cuc bo tu cac Worker roi tinh hang toan cuc.
     */
    public static int aggregateMatrixRank(Job job, int cols) {
        int totalBasisRows = 0;
        List<TaskResult> results = job.getResults().values().stream()
                .sorted(Comparator.comparing(TaskResult::getTaskId))
                .toList();

        for (TaskResult taskResult : results) {
            if (!taskResult.isSuccess()) {
                throw new RuntimeException("Task " + taskResult.getTaskId() + " that bai: " + taskResult.getErrorMessage());
            }
            double[][] basisRows = parse2DArray(taskResult.getResultValue("basisRows"));
            totalBasisRows += basisRows.length;
        }

        double[][] combinedBasis = new double[totalBasisRows][cols];
        int rowOffset = 0;
        for (TaskResult taskResult : results) {
            double[][] basisRows = parse2DArray(taskResult.getResultValue("basisRows"));
            for (double[] basisRow : basisRows) {
                System.arraycopy(basisRow, 0, combinedBasis[rowOffset++], 0, cols);
            }
        }

        int rank = com.pbl4.algorithm.matrix.MatrixOperations.rank(combinedBasis);
        job.setFinalOutput(rank);
        return rank;
    }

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
}
