package com.pbl4.master;

import com.pbl4.master.controller.MasterServer;

import com.fasterxml.jackson.databind.JsonNode;
import com.pbl4.algorithm.matrix.Matrix;
import com.pbl4.algorithm.matrix.MatrixOperations;
import com.pbl4.model.enums.WorkerStatus;
import com.pbl4.common.util.JsonUtils;
import com.pbl4.master.controller.MasterHttpServer;
import com.pbl4.common.config.WorkerConfig;
import com.pbl4.worker.runtime.WorkerNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

class ClusterLinkServiceTest {
    @TempDir Path tempDir;

    @Test
    void pushAndPullBidirectionalLinkingAcrossTwoMasters() throws Exception {
        int httpPortA = freePort();
        int httpPortB = freePort();
        Path activeDirA = tempDir.resolve("active-a");
        Path activeDirB = tempDir.resolve("active-b");

        MasterServer masterA = new MasterServer(0, "127.0.0.1", tempDir.resolve("master-a"));
        masterA.setActiveWorkersDirectory(activeDirA);
        MasterHttpServer httpA = new MasterHttpServer(masterA, httpPortA);

        MasterServer masterB = new MasterServer(0, "127.0.0.1", tempDir.resolve("master-b"));
        masterB.setActiveWorkersDirectory(activeDirB);
        MasterHttpServer httpB = new MasterHttpServer(masterB, httpPortB);

        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
        String apiA = "http://127.0.0.1:" + httpPortA + "/api";
        String apiB = "http://127.0.0.1:" + httpPortB + "/api";

        WorkerNode a1 = null, a2 = null, b1 = null, b2 = null;
        try {
            masterA.start();
            httpA.start();
            masterB.start();
            httpB.start();

            int portA = masterA.getActualPort();
            int portB = masterB.getActualPort();

            a1 = createWorker("laptop-a-worker-01", "laptop-a", "Laptop A", portA, activeDirA);
            a2 = createWorker("laptop-a-worker-02", "laptop-a", "Laptop A", portA, activeDirA);
            b1 = createWorker("laptop-b-worker-01", "laptop-b", "Laptop B", portB, activeDirB);
            b2 = createWorker("laptop-b-worker-02", "laptop-b", "Laptop B", portB, activeDirB);
            a1.start(); a2.start(); b1.start(); b2.start();

            await(() -> masterA.getRegistry().getAvailableWorkers().size() == 2, 8_000);
            await(() -> masterB.getRegistry().getAvailableWorkers().size() == 2, 8_000);

            // Check /api/network-info
            HttpResponse<String> netInfoResp = request(client, apiA + "/network-info", "GET", null);
            assertEquals(200, netInfoResp.statusCode(), netInfoResp.body());
            JsonNode netInfo = JsonUtils.getMapper().readTree(netInfoResp.body());
            assertEquals(2, netInfo.path("activeLocalWorkerCount").asInt());
            assertEquals(portA, netInfo.path("masterPort").asInt());
            assertEquals(httpPortA, netInfo.path("httpPort").asInt());
            assertTrue(netInfo.path("interfaces").isArray());

            // 1. Direction B -> A (Push ALL active workers of B to Master A in 1 request)
            HttpResponse<String> pushResp = request(client, apiB + "/workers/retarget", "POST", Map.of(
                    "masterHost", "127.0.0.1",
                    "masterPort", portA,
                    "workerHost", "127.0.0.1"
            ));
            assertEquals(200, pushResp.statusCode(), pushResp.body());
            JsonNode pushJson = JsonUtils.getMapper().readTree(pushResp.body());
            assertTrue(pushJson.path("success").asBoolean());
            assertEquals(2, pushJson.path("retargetedCount").asInt());
            assertEquals(WorkerStatus.OFFLINE, masterB.getRegistry().getWorker("laptop-b-worker-01").getStatus());
            assertEquals(WorkerStatus.OFFLINE, masterB.getRegistry().getWorker("laptop-b-worker-02").getStatus());

            await(() -> masterA.getRegistry().getAvailableWorkers().size() == 4, 8_000);

            // Verify merged 2-machine cluster computes accurately
            Matrix m1 = Matrix.random(6, 6, 1.0, 5.0);
            Matrix m2 = Matrix.random(6, 6, 1.0, 5.0);
            assertEquals(MatrixOperations.multiply(m1, m2), masterA.runMatrixMultiplication(m1, m2));

            // 2. Return B's workers back to local Master B (discovered from activeDirB even while attached to Master A!)
            HttpResponse<String> backLocalResp = request(client, apiB + "/workers/retarget", "POST", Map.of("toLocal", true));
            assertEquals(200, backLocalResp.statusCode(), backLocalResp.body());
            JsonNode backLocalJson = JsonUtils.getMapper().readTree(backLocalResp.body());
            assertTrue(backLocalJson.path("success").asBoolean());
            assertEquals(2, backLocalJson.path("connectedCount").asInt());
            assertEquals(2, masterB.getRegistry().getAvailableWorkers().size());

            // 3. Reverse direction A -> B (Master A pulls ALL active workers from Machine B in 1 request)
            HttpResponse<String> pullResp = request(client, apiA + "/peer/connect", "POST", Map.of(
                    "peerHost", "127.0.0.1",
                    "peerHttpPort", httpPortB,
                    "masterHost", "127.0.0.1"
            ));
            assertEquals(200, pullResp.statusCode(), pullResp.body());
            JsonNode pullJson = JsonUtils.getMapper().readTree(pullResp.body());
            assertTrue(pullJson.path("success").asBoolean(), pullResp.body());
            assertTrue(pullJson.path("allConnected").asBoolean(), pullResp.body());
            assertEquals("PEER_HTTP_API", pullJson.path("discoveryMode").asText());
            assertEquals(2, pullJson.path("connectedCount").asInt());
            assertEquals(4, masterA.getRegistry().getAvailableWorkers().size());

            // 4. Idempotent second pull when B's workers are already attached to Master A
            HttpResponse<String> pullAgainResp = request(client, apiA + "/peer/connect", "POST", Map.of(
                    "peerHost", "127.0.0.1",
                    "peerHttpPort", httpPortB,
                    "masterHost", "127.0.0.1"
            ));
            assertEquals(200, pullAgainResp.statusCode(), pullAgainResp.body());
            JsonNode pullAgainJson = JsonUtils.getMapper().readTree(pullAgainResp.body());
            assertTrue(pullAgainJson.path("success").asBoolean());
            assertEquals(2, pullAgainJson.path("connectedCount").asInt());
            assertEquals(4, masterA.getRegistry().getAvailableWorkers().size());

            // 5. Reverse roles: Master B pulls ALL active workers from Machine A
            HttpResponse<String> reversePull = request(client, apiB + "/peer/connect", "POST", Map.of(
                    "peerHost", "127.0.0.1",
                    "peerHttpPort", httpPortA,
                    "masterHost", "127.0.0.1"
            ));
            assertEquals(200, reversePull.statusCode(), reversePull.body());
            JsonNode reverseJson = JsonUtils.getMapper().readTree(reversePull.body());
            assertTrue(reverseJson.path("success").asBoolean(), reversePull.body());
            assertEquals(2, reverseJson.path("connectedCount").asInt());
            assertNotNull(masterB.getRegistry().getWorker("laptop-a-worker-01"));
            assertEquals(WorkerStatus.ONLINE, masterB.getRegistry().getWorker("laptop-a-worker-01").getStatus());
        } finally {
            stopQuietly(a1, a2, b1, b2);
            httpA.stop();
            httpB.stop();
            masterA.stop();
            masterB.stop();
        }
    }

    @Test
    void directTcpFallbackWhenPeerHasNoMasterHttpApi() throws Exception {
        int httpPortA = freePort();
        int unusedPeerHttpPort = freePort();
        int unusedOldMasterPort = freePort();
        Path activeDirA = tempDir.resolve("active-a-only");
        Path activeDirB = tempDir.resolve("active-b-only");

        MasterServer masterA = new MasterServer(0, "127.0.0.1", tempDir.resolve("master-a-fallback"));
        masterA.setActiveWorkersDirectory(activeDirA);
        MasterHttpServer httpA = new MasterHttpServer(masterA, httpPortA);

        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
        String apiA = "http://127.0.0.1:" + httpPortA + "/api";

        WorkerNode b1 = null, b2 = null;
        try {
            masterA.start();
            httpA.start();

            // Standalone workers on B with no Master B running on unusedPeerHttpPort
            b1 = createWorker("standalone-b-01", "standalone-b", "Laptop B Standalone", unusedOldMasterPort, activeDirB);
            b2 = createWorker("standalone-b-02", "standalone-b", "Laptop B Standalone", unusedOldMasterPort, activeDirB);
            b1.start();
            b2.start();

            HttpResponse<String> pullResp = request(client, apiA + "/peer/connect", "POST", Map.of(
                    "peerHost", "127.0.0.1",
                    "peerHttpPort", unusedPeerHttpPort,
                    "masterHost", "127.0.0.1",
                    "peerWorkerPorts", List.of(b1.getConfig().getPort(), b2.getConfig().getPort())
            ));
            assertEquals(200, pullResp.statusCode(), pullResp.body());
            JsonNode json = JsonUtils.getMapper().readTree(pullResp.body());
            assertTrue(json.path("success").asBoolean(), pullResp.body());
            assertTrue(json.path("allConnected").asBoolean(), pullResp.body());
            assertEquals("DIRECT_WORKER_TCP", json.path("discoveryMode").asText());
            assertEquals(2, json.path("connectedCount").asInt());
            assertEquals(2, masterA.getRegistry().getAvailableWorkers().size());

            assertEquals(9.0, masterA.runArithmeticStarter("1+2", "3*2", "+"));
        } finally {
            stopQuietly(b1, b2);
            httpA.stop();
            masterA.stop();
        }
    }

    private static WorkerNode createWorker(String id, String machineId, String machineName, int masterPort, Path activeDir) {
        WorkerConfig cfg = new WorkerConfig(id, "127.0.0.1", freePort(), "127.0.0.1", masterPort);
        cfg.setMachineId(machineId);
        cfg.setMachineName(machineName);
        cfg.setHostParallelism(2);
        cfg.setGroupParallelism(2);
        cfg.setCapacity(1);
        cfg.setHeartbeatIntervalSeconds(1);
        cfg.setActiveWorkersDir(activeDir);
        return new WorkerNode(cfg);
    }

    private static void stopQuietly(WorkerNode... nodes) {
        for (WorkerNode n : nodes) {
            if (n != null) n.stop();
        }
    }

    private static HttpResponse<String> request(HttpClient client, String url, String method, Object body) throws Exception {
        HttpRequest.Builder req = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(15));
        if (body == null) req.method(method, HttpRequest.BodyPublishers.noBody());
        else req.header("Content-Type", "application/json")
                .method(method, HttpRequest.BodyPublishers.ofString(JsonUtils.toJson(body)));
        return client.send(req.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static int freePort() {
        try (ServerSocket socket = new ServerSocket(0)) { return socket.getLocalPort(); }
        catch (Exception e) { throw new IllegalStateException(e); }
    }

    private static void await(BooleanSupplier condition, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) return;
            Thread.sleep(50);
        }
        assertTrue(condition.getAsBoolean(), "Condition not satisfied within " + timeoutMs + " ms");
    }
}
