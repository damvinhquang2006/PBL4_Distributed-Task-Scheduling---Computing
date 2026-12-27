package com.pbl4.integration;

import com.pbl4.algorithm.graph.Graph;
import com.pbl4.algorithm.graph.ShortestPathAlgorithms;
import com.pbl4.algorithm.matrix.Matrix;
import com.pbl4.algorithm.matrix.MatrixOperations;
import com.pbl4.master.controller.MasterServer;
import com.pbl4.common.config.WorkerConfig;
import com.pbl4.worker.runtime.WorkerNode;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

public class DistributedComputingIntegrationTest {
    private static final int MASTER_PORT = 5050;
    private static final int[] WORKER_PORTS = {5051, 5052, 5053};

    private static MasterServer masterServer;
    private static final List<WorkerNode> workers = new ArrayList<>();

    @BeforeAll
    public static void setupCluster() throws Exception {
        // Khởi động Master
        masterServer = new MasterServer(MASTER_PORT);
        masterServer.start();
        Thread.sleep(300);

        // Khởi động 3 Workers
        for (int i = 0; i < WORKER_PORTS.length; i++) {
            WorkerConfig cfg = new WorkerConfig("test-worker-0" + (i + 1), "127.0.0.1", WORKER_PORTS[i], "127.0.0.1", MASTER_PORT);
            WorkerNode node = new WorkerNode(cfg);
            node.start();
            workers.add(node);
        }

        // Đợi đăng ký
        long start = System.currentTimeMillis();
        while (System.currentTimeMillis() - start < 5000) {
            if (masterServer.getRegistry().getAvailableWorkers().size() >= 3) {
                break;
            }
            Thread.sleep(200);
        }
        assertEquals(3, masterServer.getRegistry().getAvailableWorkers().size(), "Can dung 3 Worker truc tuyen de chay test!");
    }

    @AfterAll
    public static void teardownCluster() {
        for (WorkerNode w : workers) {
            w.stop();
        }
        if (masterServer != null) {
            masterServer.stop();
        }
    }

    @Test
    public void testStarterArithmeticCalculation() {
        // Đề bài yêu cầu: Gửi 1+2 đến client01, 3*2 đến client02 -> Master tổng hợp xuất ra 9
        Double result = masterServer.runArithmeticStarter("1+2", "3*2", "+");
        assertNotNull(result);
        assertEquals(9.0, result, 1e-6);
    }

    @Test
    public void testDistributedMatrixAddition() {
        Matrix A = Matrix.random(12, 12, 1.0, 10.0);
        Matrix B = Matrix.random(12, 12, 1.0, 10.0);

        Matrix distributedResult = masterServer.runMatrixAddOrSub(A, B, true);
        assertNotNull(distributedResult);

        Matrix expected = MatrixOperations.add(A, B);
        assertEquals(expected, distributedResult);
    }

    @Test
    public void testDistributedMatrixMultiplication() {
        Matrix A = Matrix.random(15, 12, 1.0, 5.0);
        Matrix B = Matrix.random(12, 15, 1.0, 5.0);

        Matrix distributedResult = masterServer.runMatrixMultiplication(A, B);
        assertNotNull(distributedResult);

        Matrix expected = MatrixOperations.multiply(A, B);
        assertEquals(expected, distributedResult);
    }

    @Test
    public void testDistributedGraphShortestPath() {
        Graph g = Graph.randomGraph(10, 0.4, 20.0);

        double[][] distributedDist = masterServer.runGraphShortestPath(g);
        assertNotNull(distributedDist);

        double[][] expectedDist = ShortestPathAlgorithms.allPairsDijkstraSequential(g);

        for (int i = 0; i < 10; i++) {
            assertArrayEquals(expectedDist[i], distributedDist[i], 1e-5);
        }
    }

    @Test
    public void testDistributedMatrixModulo() {
        Matrix A = Matrix.random(12, 12, 10.0, 50.0);
        Matrix B = Matrix.random(12, 12, 2.0, 9.0);

        Matrix distributedResult = masterServer.runMatrixModulo(A, B);
        assertNotNull(distributedResult);

        Matrix expected = MatrixOperations.modulo(A, B);
        assertEquals(expected, distributedResult);
    }

    @Test
    public void testDistributedMatrixDeterminantAndRank() {
        Matrix squareMatrix = new Matrix(new double[][]{
                {6, 1, 1},
                {4, -2, 5},
                {2, 8, 7}
        });
        Matrix rectangularMatrix = new Matrix(new double[][]{
                {1, 2, 3, 4},
                {2, 4, 6, 8},
                {0, 1, 0, 1}
        });

        assertEquals(-306.0, masterServer.runMatrixDeterminant(squareMatrix), 1e-6);
        assertEquals(MatrixOperations.rank(squareMatrix), masterServer.runMatrixRank(squareMatrix));
        assertEquals(MatrixOperations.rank(rectangularMatrix), masterServer.runMatrixRank(rectangularMatrix));
    }

    @Test
    public void testDistributedMatrixTranspose() {
        Matrix A = Matrix.random(12, 9, 1.0, 20.0);

        Matrix distributedResult = masterServer.runMatrixTranspose(A);
        assertNotNull(distributedResult);

        Matrix expected = MatrixOperations.transpose(A);
        assertEquals(expected, distributedResult);
    }

    @Test
    public void testDistributedMatrixScalarMultiplication() {
        Matrix A = Matrix.random(12, 12, 1.0, 15.0);
        double scalar = 3.5;

        Matrix distributedResult = masterServer.runMatrixScalarMultiplication(A, scalar);
        assertNotNull(distributedResult);

        Matrix expected = MatrixOperations.multiplyScalar(A, scalar);
        assertEquals(expected, distributedResult);
    }

    @Test
    public void testDistributedMatrixInverse() {
        Matrix A = new Matrix(new double[][]{
                {4, 7, 2},
                {2, 6, 1},
                {1, 3, 5}
        });

        Matrix distributedResult = masterServer.runMatrixInverse(A);
        assertNotNull(distributedResult);

        Matrix expected = MatrixOperations.inverse(A);
        assertEquals(expected, distributedResult);

        // Verify A * A^-1 == I
        Matrix prod = MatrixOperations.multiply(A, distributedResult);
        Matrix id = Matrix.identity(3);
        for (int i = 0; i < 3; i++) {
            for (int j = 0; j < 3; j++) {
                assertEquals(id.get(i, j), prod.get(i, j), 1e-5);
            }
        }
    }
}
