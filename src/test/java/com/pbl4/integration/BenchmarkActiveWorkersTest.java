package com.pbl4.integration;

import com.pbl4.algorithm.matrix.MatrixGenerators;
import com.pbl4.app.WorkerClusterLauncher;
import com.pbl4.common.util.JsonUtils;
import com.pbl4.master.controller.MasterHttpServer;
import com.pbl4.master.controller.MasterServer;
import com.pbl4.model.entity.WorkerInfo;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class BenchmarkActiveWorkersTest {

    private WorkerInfo createWorker(String id, int port) {
        WorkerInfo w = new WorkerInfo(id, "127.0.0.1", port, 2);
        w.sessionId = id;
        w.machineId = "laptop-1";
        w.machineName = "Test Laptop";
        w.hostParallelism = 4;
        return w;
    }

    @Test
    void testActiveWorkerLimit() {
        MasterServer master = new MasterServer(19876);
        try {
            // Register 4 workers
            WorkerInfo w1 = createWorker("worker-01", 19877);
            WorkerInfo w2 = createWorker("worker-02", 19878);
            WorkerInfo w3 = createWorker("worker-03", 19879);
            WorkerInfo w4 = createWorker("worker-04", 19880);

            master.getRegistry().register(w1);
            master.getRegistry().register(w2);
            master.getRegistry().register(w3);
            master.getRegistry().register(w4);

            assertEquals(4, master.getRegistry().getAvailableWorkers().size());

            // Limit to 1 worker for baseline benchmark
            List<String> active1 = master.setActiveWorkerLimit(1);
            assertEquals(1, active1.size());
            assertEquals("worker-01", active1.get(0));
            assertFalse(w1.paused);
            assertTrue(w2.paused);
            assertTrue(w3.paused);
            assertTrue(w4.paused);
            assertEquals(1, master.getRegistry().getAvailableWorkers().size());

            // Limit to 3 workers
            List<String> active3 = master.setActiveWorkerLimit(3);
            assertEquals(3, active3.size());
            assertFalse(w1.paused);
            assertFalse(w2.paused);
            assertFalse(w3.paused);
            assertTrue(w4.paused);
            assertEquals(3, master.getRegistry().getAvailableWorkers().size());

            // Unpause all (count = 0 or count >= total)
            List<String> activeAll = master.setActiveWorkerLimit(0);
            assertEquals(4, activeAll.size());
            assertFalse(w1.paused);
            assertFalse(w2.paused);
            assertFalse(w3.paused);
            assertFalse(w4.paused);
            assertEquals(4, master.getRegistry().getAvailableWorkers().size());

        } finally {
            master.stop();
        }
    }

    @Test
    void testDiagDominantGeneratorMatchesOldFormula() {
        int n = 16;
        Map<String, Object> randDesc = Map.of("generator", "random-v1", "seed", 42L, "min", 1.0, "max", 10.0, "val", 0.0);
        Map<String, Object> ddDesc = Map.of("generator", "diag-dominant-v1", "seed", 42L, "min", 1.0, "max", 10.0, "val", 0.0);
        double[][] rand = MatrixGenerators.generateFull(n, n, MatrixGenerators.Spec.fromMap(randDesc));
        double[][] dd = MatrixGenerators.generateFull(n, n, MatrixGenerators.Spec.fromMap(ddDesc));
        for (int r = 0; r < n; r++) {
            for (int c = 0; c < n; c++) {
                double expected = rand[r][c] + (r == c ? n * 10.0 : 0.0);
                assertEquals(expected, dd[r][c], 0.0);
            }
        }
    }

    @SuppressWarnings("unchecked")
    @Test
    void testBenchmarkEndpointUsesZeroCopyAndCachesWarmedSequentialBaseline(@TempDir Path tempDir) throws Exception {
        int tcpPort;
        int httpPort;
        try (ServerSocket s1 = new ServerSocket(0); ServerSocket s2 = new ServerSocket(0)) {
            tcpPort = s1.getLocalPort();
            httpPort = s2.getLocalPort();
        }
        int workerStartPort = findConsecutiveFreePorts(2, tcpPort, httpPort);
        MasterServer master = new MasterServer(tcpPort, "127.0.0.1", tempDir.resolve("bench-master"));
        MasterHttpServer http = new MasterHttpServer(master, httpPort);
        WorkerClusterLauncher.Cluster cluster = null;
        try {
            master.start();
            http.start();
            cluster = WorkerClusterLauncher.launch(2, workerStartPort, "127.0.0.1", "127.0.0.1", tcpPort,
                    1, "worker-", "bench-a", "Bench A", "127.0.0.1", 2);
            WorkerClusterLauncher.Cluster c = cluster;
            LanLifecycleTest.await(() -> c.registeredCount() == 2, 10_000);

            HttpClient client = HttpClient.newHttpClient();
            String url = "http://127.0.0.1:" + httpPort + "/api/benchmark/run";

            HttpResponse<String> r1 = client.send(HttpRequest.newBuilder(URI.create(url))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(
                            "{\"problemType\":\"matrix_multiply\",\"size\":300,\"workerCount\":1,\"compareSequential\":true}"))
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, r1.statusCode(), r1.body());
            Map<String, Object> m1 = JsonUtils.fromJson(r1.body(), Map.class);
            assertEquals("EXACT_GENERATOR_ZERO_COPY", m1.get("transportMode"));
            assertEquals(false, m1.get("sequentialCached"));
            assertTrue(((Number) m1.get("sequentialSamples")).intValue() >= 1);
            assertTrue(((Number) m1.get("taskCount")).intValue() >= 1);
            double seq1 = ((Number) m1.get("sequentialTimeMs")).doubleValue();
            assertTrue(seq1 > 0.0);

            HttpResponse<String> r2 = client.send(HttpRequest.newBuilder(URI.create(url))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(
                            "{\"problemType\":\"matrix_multiply\",\"size\":300,\"workerCount\":2,\"compareSequential\":true}"))
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, r2.statusCode(), r2.body());
            Map<String, Object> m2 = JsonUtils.fromJson(r2.body(), Map.class);
            assertEquals("EXACT_GENERATOR_ZERO_COPY", m2.get("transportMode"));
            assertEquals(true, m2.get("sequentialCached"));
            assertEquals(seq1, ((Number) m2.get("sequentialTimeMs")).doubleValue(), 0.0);
        } finally {
            if (cluster != null) cluster.close();
            http.stop();
            master.stop();
        }
    }

    private static int findConsecutiveFreePorts(int count, int... excluded) {
        for (int base = 31000; base + count < 60000; base += count) {
            boolean skip = false;
            for (int ex : excluded) {
                if (ex >= base && ex < base + count) {
                    skip = true;
                    break;
                }
            }
            if (skip) continue;
            java.util.List<ServerSocket> sockets = new java.util.ArrayList<>(count);
            try {
                for (int i = 0; i < count; i++) {
                    ServerSocket s = new ServerSocket();
                    sockets.add(s);
                    s.bind(new java.net.InetSocketAddress("127.0.0.1", base + i));
                }
                return base;
            } catch (java.io.IOException ignored) {
            } finally {
                for (ServerSocket s : sockets) {
                    try { s.close(); } catch (java.io.IOException ignored) {}
                }
            }
        }
        throw new IllegalStateException("No free consecutive port range of size " + count);
    }
}
