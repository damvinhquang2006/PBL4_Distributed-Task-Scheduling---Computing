package com.pbl4.master;

import com.pbl4.integration.LanLifecycleTest;

import com.pbl4.app.WorkerClusterLauncher;
import com.pbl4.algorithm.matrix.Matrix;
import com.pbl4.algorithm.matrix.MatrixGenerators;
import com.pbl4.algorithm.matrix.MatrixOperations;
import com.pbl4.model.entity.Job;
import com.pbl4.model.entity.Task;
import com.pbl4.model.entity.TaskResult;
import com.pbl4.master.service.scheduler.AdaptivePartitionPlanner;
import com.pbl4.master.controller.MasterServer;
import com.pbl4.master.service.job.ResultAggregator;
import com.pbl4.master.service.job.TaskSplitter;
import com.pbl4.worker.executor.TaskExecutor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class AdaptivePartitioningAndPerformanceTest {

    private int sharedPortRange(int count) throws Exception {
        for (int base = 31000; base + count < 60000; base += count) {
            List<ServerSocket> sockets = new ArrayList<>();
            try {
                for (String host : List.of("127.0.0.1", "127.0.0.2")) {
                    for (int i = 0; i < count; i++) {
                        ServerSocket socket = new ServerSocket();
                        sockets.add(socket);
                        socket.bind(new InetSocketAddress(host, base + i));
                    }
                }
                return base;
            } catch (java.io.IOException ignored) {
            } finally {
                for (ServerSocket socket : sockets) {
                    socket.close();
                }
            }
        }
        throw new IllegalStateException("No free test port range");
    }

    @Test
    void boundedOptimalPartitioningAvoidsOverSplittingOnLargeTwoMachineCluster() {
        // 2 laptops, 50 + 50 = 100 logical workers, 15 + 15 = 30 real physical slots
        var hugeMul = AdaptivePartitionPlanner.plan(new AdaptivePartitionPlanner.PlanInput(
                "x", 7071, 50_000_000L, 50_000_000L, 30, 2, 100, 0, true));
        assertTrue(hugeMul.taskCount() >= 8 && hugeMul.taskCount() <= AdaptivePartitionPlanner.MAX_AUTO_TASKS_MULTIPLY,
                "7071x7071 multiply must stay bounded <= 24, got " + hugeMul.taskCount());
        assertEquals("ADAPTIVE_BOUNDED_ZERO_COPY", hugeMul.strategy());

        var hugeAdd = AdaptivePartitionPlanner.plan(new AdaptivePartitionPlanner.PlanInput(
                "+", 7071, 50_000_000L, 50_000_000L, 30, 2, 100, 0, true));
        assertTrue(hugeAdd.taskCount() >= 10 && hugeAdd.taskCount() <= AdaptivePartitionPlanner.MAX_AUTO_TASKS_LIGHT,
                "7071x7071 add must stay bounded <= 20, got " + hugeAdd.taskCount());
        assertEquals("ADAPTIVE_BOUNDED_LINEAR", hugeAdd.strategy());

        var midMul = AdaptivePartitionPlanner.plan(new AdaptivePartitionPlanner.PlanInput(
                "x", 1000, 1_000_000L, 1_000_000L, 30, 2, 100, 0, true));
        assertTrue(midMul.taskCount() >= 8 && midMul.taskCount() <= AdaptivePartitionPlanner.MAX_AUTO_TASKS_MULTIPLY);

        var smallMulOnHugeCluster = AdaptivePartitionPlanner.plan(new AdaptivePartitionPlanner.PlanInput(
                "x", 100, 10_000L, 10_000L, 30, 2, 100, 0, false));
        assertTrue(smallMulOnHugeCluster.taskCount() <= 12,
                "Small 100x100 matrix must not be shredded across 100 workers, got " + smallMulOnHugeCluster.taskCount());

        var smallAddOnHugeCluster = AdaptivePartitionPlanner.plan(new AdaptivePartitionPlanner.PlanInput(
                "+", 100, 10_000L, 10_000L, 30, 2, 100, 0, false));
        assertTrue(smallAddOnHugeCluster.taskCount() <= 8,
                "Small 100x100 add must remain compact, got " + smallAddOnHugeCluster.taskCount());

        var rankPlan = AdaptivePartitionPlanner.plan(new AdaptivePartitionPlanner.PlanInput(
                "rank", 300, 1L, 90_000L, 30, 2, 100, 0, true));
        assertTrue(rankPlan.taskCount() <= AdaptivePartitionPlanner.MAX_AUTO_TASKS_RANK);

        var invPlan = AdaptivePartitionPlanner.plan(new AdaptivePartitionPlanner.PlanInput(
                "inv", 300, 90_000L, 90_000L, 30, 2, 100, 0, true));
        assertTrue(invPlan.taskCount() <= AdaptivePartitionPlanner.MAX_AUTO_TASKS_INVERSE);

        var detPlan = AdaptivePartitionPlanner.plan(new AdaptivePartitionPlanner.PlanInput(
                "det", 300, 1L, 90_000L, 30, 2, 100, 0, true));
        assertTrue(detPlan.taskCount() <= AdaptivePartitionPlanner.MAX_AUTO_TASKS_DETERMINANT);

        // Preserve small-cluster contract (effCap = 2 + 3 = 5 across 100 workers -> 10 tasks)
        var smallCluster = AdaptivePartitionPlanner.plan(new AdaptivePartitionPlanner.PlanInput(
                "x", 100, 10_000L, 10_000L, 5, 2, 100, 0, false));
        assertEquals(10, smallCluster.taskCount());

        // Explicit user override is safely clamped to MAX_EXPLICIT_TASKS (128)
        var explicitClamped = AdaptivePartitionPlanner.plan(new AdaptivePartitionPlanner.PlanInput(
                "x", 1000, 1_000_000L, 1_000_000L, 30, 2, 100, 500, true));
        assertEquals(AdaptivePartitionPlanner.MAX_EXPLICIT_TASKS, explicitClamped.taskCount());
        assertEquals("USER_EXPLICIT", explicitClamped.strategy());
    }

    @Test
    void exactGeneratorInverseAndDeterminantMatchSequential() {
        Map<String, Object> genRandom = Map.of("generator", "random-v1", "seed", 7, "min", 1, "max", 9, "val", 0);
        MatrixGenerators.Spec spec = MatrixGenerators.Spec.fromMap(genRandom);

        // 1. Determinant on 6x6 exact generator tasks
        int detN = 6;
        Matrix detMat = new Matrix(MatrixGenerators.generateFull(detN, detN, spec));
        double expectedDet = MatrixOperations.determinant(detMat);
        List<Task> detTasks = TaskSplitter.splitExactGeneratorMatrix(
                "job-det", "det", detN, detN, 0, 0, spec.toMap(), null, 1.0, 4);
        Job detJob = new Job("job-det", "det", detTasks.get(0).getTaskType());
        detJob.setTasks(detTasks);
        for (Task t : detTasks) {
            t.materializePayload();
            TaskResult r = TaskExecutor.execute("w1", t);
            assertTrue(r.isSuccess(), "det task failed: " + r.getErrorMessage());
            detJob.addResult(r);
        }
        double actualDet = ResultAggregator.aggregateMatrixDeterminant(detJob);
        assertEquals(expectedDet, actualDet, Math.max(1e-6, Math.abs(expectedDet) * 1e-9));

        // 2. Inverse on 16x16 invertible random matrix
        int invN = 16;
        Matrix invMat = new Matrix(MatrixGenerators.generateFull(invN, invN, spec));
        Matrix expectedInv = MatrixOperations.inverse(invMat);
        List<Task> invTasks = TaskSplitter.splitExactGeneratorMatrix(
                "job-inv", "inv", invN, invN, 0, 0, spec.toMap(), null, 1.0, 4);
        Job invJob = new Job("job-inv", "inv", invTasks.get(0).getTaskType());
        invJob.setTasks(invTasks);
        for (Task t : invTasks) {
            t.materializePayload();
            TaskResult r = TaskExecutor.execute("w1", t);
            assertTrue(r.isSuccess(), "inv task failed: " + r.getErrorMessage());
            invJob.addResult(r);
        }
        Matrix actualInv = ResultAggregator.aggregateMatrix(invJob, invN, invN);
        for (int r = 0; r < invN; r++) {
            for (int c = 0; c < invN; c++) {
                assertEquals(expectedInv.get(r, c), actualInv.get(r, c), 1e-6,
                        "Mismatch at inv(" + r + "," + c + ")");
            }
        }
    }

    @SuppressWarnings("unchecked")
    @Test
    void zeroCopyExactGeneratorMatchesSequentialAcrossTwoMachines(@TempDir Path tempDir) throws Exception {
        int mp = LanLifecycleTest.port();
        int basePort = sharedPortRange(4);
        MasterServer master = new MasterServer(mp, "127.0.0.1", tempDir.resolve("master"));
        master.setJobTimeoutMs(30_000);
        WorkerClusterLauncher.Cluster a = null;
        WorkerClusterLauncher.Cluster b = null;
        try {
            master.start();
            a = WorkerClusterLauncher.launch(4, basePort, "127.0.0.1", "127.0.0.1", mp,
                    1, "worker-", "laptop-a", "Laptop A", "127.0.0.1", 4);
            b = WorkerClusterLauncher.launch(4, basePort, "127.0.0.2", "127.0.0.1", mp,
                    1, "worker-", "laptop-b", "Laptop B", "127.0.0.2", 4);
            WorkerClusterLauncher.Cluster ca = a;
            WorkerClusterLauncher.Cluster cb = b;
            LanLifecycleTest.await(() -> ca.registeredCount() == 4 && cb.registeredCount() == 4, 15_000);

            int n = 260; // 260x260 = 67,600 >= 65,536 -> automatically triggers EXACT_GENERATOR_ZERO_COPY
            Map<String, Object> genA = Map.of("generator", "random-v1", "seed", 42, "min", 1, "max", 6, "val", 0);
            Map<String, Object> genB = Map.of("generator", "sparse-v1", "seed", 99, "min", 1, "max", 6, "val", 0);
            Matrix matA = new Matrix(MatrixGenerators.generateFull(n, n, MatrixGenerators.Spec.fromMap(genA)));
            Matrix matB = new Matrix(MatrixGenerators.generateFull(n, n, MatrixGenerators.Spec.fromMap(genB)));

            // Test multiply, add, sub, mod, scalar, transpose, rank
            List<String> ops = List.of("x", "+", "-", "%", "scalar", "t", "rank");
            for (String op : ops) {
                MasterServer.AsyncJobRecord rec = master.submitAsyncMatrixJob(
                        op, n, n, n, n, genA, genB, 3.5, 0, null, null, null, false);
                assertNotNull(rec.partitionPlan);
                assertTrue(rec.totalTasks <= AdaptivePartitionPlanner.maxAutoCapFor(op),
                        "Op " + op + " exceeded auto cap: " + rec.totalTasks);

                LanLifecycleTest.await(() -> !"RUNNING".equals(master.getJobProgress(rec.jobId).get("status")), 25_000);
                Map<String, Object> progress = master.getJobProgress(rec.jobId);
                assertEquals("COMPLETED", progress.get("status"), "Op " + op + " failed: " + progress);
                Map<String, Object> summary = (Map<String, Object>) progress.get("resultSummary");
                assertEquals("EXACT_GENERATOR_ZERO_COPY", summary.get("transportMode"));
                assertNotNull(summary.get("partitionPlan"));

                if ("rank".equals(op)) {
                    int expectedRank = MatrixOperations.rank(matA);
                    assertEquals(expectedRank, ((Number) summary.get("resultScalar")).intValue());
                } else {
                    Matrix expected = switch (op) {
                        case "x" -> MatrixOperations.multiply(matA, matB);
                        case "+" -> MatrixOperations.add(matA, matB);
                        case "-" -> MatrixOperations.subtract(matA, matB);
                        case "%" -> MatrixOperations.modulo(matA, matB);
                        case "scalar" -> MatrixOperations.multiplyScalar(matA, 3.5);
                        case "t" -> MatrixOperations.transpose(matA);
                        default -> throw new IllegalStateException(op);
                    };
                    Matrix actual = rec.resultMatrix;
                    assertNotNull(actual, "Op " + op + " did not store resultMatrix");
                    assertEquals(expected.getRows(), actual.getRows());
                    assertEquals(expected.getCols(), actual.getCols());
                    for (int r = 0; r < expected.getRows(); r++) {
                        for (int c = 0; c < expected.getCols(); c++) {
                            assertEquals(expected.get(r, c), actual.get(r, c), 1e-9,
                                    "Op " + op + " mismatch at (" + r + "," + c + ")");
                        }
                    }
                    if ("x".equals(op)) {
                        assertEquals(List.of("laptop-a", "laptop-b"), summary.get("machineIds"),
                                "Both laptops should compute chunks of 260x260 multiply");
                    }
                }
            }
        } finally {
            if (a != null) a.close();
            if (b != null) b.close();
            master.stop();
        }
    }

    @SuppressWarnings("unchecked")
    @Test
    void largeMatrixSubmissionAndBaselineWorkWithoutMasterStall(@TempDir Path tempDir) throws Exception {
        int mp = LanLifecycleTest.port();
        int basePort = sharedPortRange(6);
        MasterServer master = new MasterServer(mp, "127.0.0.1", tempDir.resolve("master-large"));
        master.setJobTimeoutMs(45_000);
        WorkerClusterLauncher.Cluster a = null;
        WorkerClusterLauncher.Cluster b = null;
        try {
            master.start();
            a = WorkerClusterLauncher.launch(6, basePort, "127.0.0.1", "127.0.0.1", mp,
                    1, "worker-", "laptop-a", "Laptop A", "127.0.0.1", 4);
            b = WorkerClusterLauncher.launch(6, basePort, "127.0.0.2", "127.0.0.1", mp,
                    1, "worker-", "laptop-b", "Laptop B", "127.0.0.2", 4);
            WorkerClusterLauncher.Cluster ca = a;
            WorkerClusterLauncher.Cluster cb = b;
            LanLifecycleTest.await(() -> ca.registeredCount() == 6 && cb.registeredCount() == 6, 15_000);

            Map<String, Object> genA = Map.of("generator", "random-v1", "seed", 11, "min", 1, "max", 5, "val", 0);
            Map<String, Object> genB = Map.of("generator", "random-v1", "seed", 29, "min", 1, "max", 5, "val", 0);

            // 1. 1500x1500 add (> 1M cells, exercises zero-copy + sampled sequential baseline when plan.a == null)
            long submitStart = System.currentTimeMillis();
            MasterServer.AsyncJobRecord addRec = master.submitAsyncMatrixJob(
                    "+", 1500, 1500, 1500, 1500, genA, genB, 2.0, 0, null, null, null, true);
            long submitElapsedMs = System.currentTimeMillis() - submitStart;
            assertTrue(submitElapsedMs < 2000, "Zero-copy submit should return promptly, took " + submitElapsedMs + "ms");
            assertTrue(addRec.totalTasks <= AdaptivePartitionPlanner.MAX_AUTO_TASKS_LIGHT);

            LanLifecycleTest.await(() -> !"RUNNING".equals(master.getJobProgress(addRec.jobId).get("status")), 30_000);
            Map<String, Object> addProgress = master.getJobProgress(addRec.jobId);
            assertEquals("COMPLETED", addProgress.get("status"), addProgress.toString());
            Map<String, Object> addSummary = (Map<String, Object>) addProgress.get("resultSummary");
            assertEquals("EXACT_GENERATOR_ZERO_COPY", addSummary.get("transportMode"));
            assertNotNull(addSummary.get("sequentialTimeMs"), "Sampled sequential baseline should succeed on zero-copy >1M matrix");
            assertEquals(List.of("laptop-a", "laptop-b"), addSummary.get("machineIds"));

            // Spot-check exact values at corners and center
            double[][] row0A = MatrixGenerators.generateSlice(0, 1, 1500, MatrixGenerators.Spec.fromMap(genA));
            double[][] row0B = MatrixGenerators.generateSlice(0, 1, 1500, MatrixGenerators.Spec.fromMap(genB));
            assertEquals(row0A[0][0] + row0B[0][0], addRec.resultMatrix.get(0, 0), 1e-9);
            assertEquals(row0A[0][1499] + row0B[0][1499], addRec.resultMatrix.get(0, 1499), 1e-9);

            // 2. 600x600 multiply with compareSequential=true (exercises zero-copy multiply + exact <=1M baseline)
            long mulSubmitStart = System.currentTimeMillis();
            MasterServer.AsyncJobRecord mulRec = master.submitAsyncMatrixJob(
                    "x", 600, 600, 600, 600, genA, genB, 2.0, 0, null, null, null, true);
            long mulSubmitMs = System.currentTimeMillis() - mulSubmitStart;
            assertTrue(mulSubmitMs < 2000, "Zero-copy multiply submit should return promptly, took " + mulSubmitMs + "ms");
            assertTrue(mulRec.totalTasks <= AdaptivePartitionPlanner.MAX_AUTO_TASKS_MULTIPLY);

            LanLifecycleTest.await(() -> !"RUNNING".equals(master.getJobProgress(mulRec.jobId).get("status")), 30_000);
            Map<String, Object> mulProgress = master.getJobProgress(mulRec.jobId);
            assertEquals("COMPLETED", mulProgress.get("status"), mulProgress.toString());
            Map<String, Object> mulSummary = (Map<String, Object>) mulProgress.get("resultSummary");
            assertEquals("EXACT_GENERATOR_ZERO_COPY", mulSummary.get("transportMode"));
            assertNotNull(mulSummary.get("sequentialTimeMs"));
            assertEquals(List.of("laptop-a", "laptop-b"), mulSummary.get("machineIds"));
        } finally {
            if (a != null) a.close();
            if (b != null) b.close();
            master.stop();
        }
    }
}
