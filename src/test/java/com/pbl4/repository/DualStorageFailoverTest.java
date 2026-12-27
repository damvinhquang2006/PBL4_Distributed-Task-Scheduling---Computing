package com.pbl4.repository;

import com.pbl4.integration.LanLifecycleTest;

import com.pbl4.model.entity.TaskResult;
import com.pbl4.common.util.JsonUtils;
import com.pbl4.master.controller.MasterServer;
import com.pbl4.master.controller.MasterHttpServer;
import com.pbl4.master.repository.DualStateStoreCoordinator;
import com.pbl4.model.entity.SolveHistoryEntry;
import com.pbl4.common.config.StorageMode;
import com.pbl4.common.config.WorkerConfig;
import com.pbl4.worker.runtime.WorkerNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DualStorageFailoverTest {
    @TempDir
    Path tempDir;

    private static int freePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> httpGet(HttpClient client, int port, String path) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET().build();
        HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
        assertTrue(resp.statusCode() == 200 || resp.statusCode() == 202, resp.body());
        return JsonUtils.fromJson(resp.body(), Map.class);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> httpPost(HttpClient client, int port, String path, Object body) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JsonUtils.toJson(body)))
                .build();
        HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
        assertTrue(resp.statusCode() == 200 || resp.statusCode() == 202, resp.body());
        return JsonUtils.fromJson(resp.body(), Map.class);
    }

    @Test
    void fallsBackToWalWhenSqliteDisconnectsAndCatchesUpOnReconnect() throws Exception {
        Path dataDir = tempDir.resolve("dual-failover");
        try (DualStateStoreCoordinator coordinator = new DualStateStoreCoordinator(dataDir, StorageMode.DUAL, null)) {
            Map<String, Object> initialStatus = coordinator.getStorageStatus();
            assertEquals("DUAL", initialStatus.get("activeMode"));
            assertTrue((Boolean) initialStatus.get("sqliteConnected"));
            assertTrue(Files.exists(dataDir.resolve("master-history.db")));
            assertTrue(Files.exists(dataDir.resolve("master-state.jsonl")));

            // 1. Write Job 1 while SQLite is active
            coordinator.recordWorkerAlias("w-1", "Laptop A Worker 1");
            coordinator.createJob("job-1", Map.of("operation", "+", "rowsA", 2, "colsA", 2), 100L, 5000L, 1, "idem-1", "hash-1");
            coordinator.recordAttempt("job-1", "job-1-task-01", "att-1", "w-1", "ws-1", "ep-1", 110L);
            coordinator.recordResult("job-1", TaskResult.success("job-1-task-01", "job-1", "w-1")
                    .addResult("startRow", 0)
                    .addResult("sliceResult", new double[][]{{1, 2}, {3, 4}}));
            coordinator.complete("job-1", Map.of("distributedTimeMs", 12L));

            SolveHistoryEntry hist1 = new SolveHistoryEntry();
            hist1.historyId = "job-1";
            hist1.mode = "ASYNC_MATRIX";
            hist1.operation = "+";
            hist1.rowsA = 2;
            hist1.colsA = 2;
            hist1.status = "COMPLETED";
            hist1.distributedTimeMs = 12.0;
            hist1.recordedAt = 200L;
            coordinator.recordSolveHistory(hist1);

            Map<String, Object> syncedStatus = coordinator.getStorageStatus();
            assertEquals(0L, ((Number) syncedStatus.get("pendingSyncEvents")).longValue());
            assertEquals(1L, coordinator.getSqliteTableCounts().get("jobs"));
            assertEquals(1L, coordinator.getSqliteTableCounts().get("solve_history"));

            // 2. Disconnect SQLite -> Master must switch cleanly to WAL_FALLBACK
            Map<String, Object> fallbackStatus = coordinator.disconnectSqlite("Simulated SQLite outage");
            assertEquals("WAL_FALLBACK", fallbackStatus.get("activeMode"));
            assertFalse((Boolean) fallbackStatus.get("sqliteConnected"));

            // 3. Perform jobs & history writes while SQLite is disconnected
            coordinator.createJob("job-2", Map.of("operation", "x", "rowsA", 4, "colsA", 4), 300L, 9000L, 1, "idem-2", "hash-2");
            coordinator.recordAttempt("job-2", "job-2-task-01", "att-2", "w-1", "ws-1", "ep-1", 310L);
            coordinator.recordResult("job-2", TaskResult.success("job-2-task-01", "job-2", "w-1")
                    .addResult("startRow", 0)
                    .addResult("sliceResult", new double[][]{{5, 6}, {7, 8}}));
            coordinator.complete("job-2", Map.of("distributedTimeMs", 25L));

            SolveHistoryEntry hist2 = new SolveHistoryEntry();
            hist2.historyId = "sync-during-outage";
            hist2.mode = "SYNC_MATRIX";
            hist2.operation = "x";
            hist2.rowsA = 4;
            hist2.colsA = 4;
            hist2.status = "COMPLETED";
            hist2.distributedTimeMs = 25.0;
            hist2.recordedAt = 400L;
            coordinator.recordSolveHistory(hist2);

            // History query seamlessly falls back to WAL while SQLite is offline
            List<SolveHistoryEntry> walHistory = coordinator.getSolveHistory(10, null, null);
            assertEquals(2, walHistory.size());
            assertTrue(((Number) coordinator.getStorageStatus().get("pendingSyncEvents")).longValue() > 0L);

            // 4. Reconnect SQLite -> automatic catch-up replay from WAL
            Map<String, Object> recoveredStatus = coordinator.reconnectSqlite();
            assertEquals("DUAL", recoveredStatus.get("activeMode"));
            assertTrue((Boolean) recoveredStatus.get("sqliteConnected"));
            assertEquals(0L, ((Number) recoveredStatus.get("pendingSyncEvents")).longValue());
            assertEquals(5, ((Number) recoveredStatus.get("replayedEvents")).intValue());

            Map<String, Long> counts = coordinator.getSqliteTableCounts();
            assertEquals(2L, counts.get("jobs"));
            assertEquals(2L, counts.get("task_results"));
            assertEquals(2L, counts.get("solve_history"));
            assertNotNull(coordinator.getSqliteJobRow("job-2"));
            assertEquals("COMPLETED", coordinator.getSqliteJobRow("job-2").get("state"));
        }
    }

    @Test
    void startsInWalFallbackGracefullyIfSqlitePathIsInvalidDirectory() throws Exception {
        Path dataDir = tempDir.resolve("bad-sqlite");
        Path dirUsedAsFile = tempDir.resolve("existing-directory");
        Files.createDirectories(dirUsedAsFile);

        try (DualStateStoreCoordinator coordinator = new DualStateStoreCoordinator(dataDir, StorageMode.DUAL, dirUsedAsFile)) {
            Map<String, Object> status = coordinator.getStorageStatus();
            assertEquals("WAL_FALLBACK", status.get("activeMode"));
            assertFalse((Boolean) status.get("sqliteConnected"));
            coordinator.createJob("job-wal-safe", Map.of("operation", "+"), 10L, 100L, 1, null, null);
            assertTrue(coordinator.hasJob("job-wal-safe"));
        }
    }

    @SuppressWarnings("unchecked")
    @Test
    void syncsHistoryBetweenSqliteMasterAndWalOnlyLaptopWithoutConflicts() throws Exception {
        Path dirA = tempDir.resolve("laptop-a-sqlite");
        Path dirB = tempDir.resolve("laptop-b-wal-only");

        MasterServer masterA = new MasterServer(0, "127.0.0.1", dirA, StorageMode.DUAL, null);
        MasterServer masterB = new MasterServer(0, "127.0.0.1", dirB, StorageMode.WAL_ONLY, null);
        masterA.setActiveWorkersDirectory(dirA.resolve("active-workers"));
        masterB.setActiveWorkersDirectory(dirB.resolve("active-workers"));
        int httpPortA = freePort();
        int httpPortB = freePort();
        MasterHttpServer httpA = new MasterHttpServer(masterA, httpPortA);
        MasterHttpServer httpB = new MasterHttpServer(masterB, httpPortB);

        masterA.start();
        masterB.start();
        httpA.start();
        httpB.start();

        WorkerConfig cfgA = new WorkerConfig("laptop-a-w1", "127.0.0.1", freePort(), "127.0.0.1", masterA.getActualPort());
        cfgA.setCapacity(2);
        cfgA.setMachineId("laptop-a");
        cfgA.setMachineName("Laptop A (SQLite)");
        cfgA.setHostParallelism(2);
        cfgA.setActiveWorkersDir(dirA.resolve("active-workers"));
        WorkerNode workerA = new WorkerNode(cfgA);

        WorkerConfig cfgB = new WorkerConfig("laptop-b-w1", "127.0.0.1", freePort(), "127.0.0.1", masterB.getActualPort());
        cfgB.setCapacity(2);
        cfgB.setMachineId("laptop-b");
        cfgB.setMachineName("Laptop B (WAL-Only)");
        cfgB.setHostParallelism(2);
        cfgB.setActiveWorkersDir(dirB.resolve("active-workers"));
        WorkerNode workerB = new WorkerNode(cfgB);

        try {
            workerA.start();
            workerB.start();
            LanLifecycleTest.await(() -> masterA.getRegistry().getAvailableWorkers().size() == 1
                    && masterB.getRegistry().getAvailableWorkers().size() == 1, 5000);

            HttpClient client = HttpClient.newHttpClient();

            // Verify Laptop A runs DUAL (SQLite+WAL) and Laptop B runs WAL_ONLY (no SQLite DB file)
            Map<String, Object> statusA = httpGet(client, httpPortA, "/api/storage/status");
            Map<String, Object> statusB = httpGet(client, httpPortB, "/api/storage/status");
            assertEquals("DUAL", statusA.get("activeMode"));
            assertTrue((Boolean) statusA.get("sqliteConnected"));
            assertEquals("WAL_ONLY", statusB.get("activeMode"));
            assertFalse((Boolean) statusB.get("sqliteEnabled"));
            assertFalse(Files.exists(dirB.resolve("master-history.db")));

            // Execute sync compute on Laptop A (SQLite) and Laptop B (WAL-only)
            Map<String, Object> compA = httpPost(client, httpPortA, "/api/compute", Map.of(
                    "operation", "+",
                    "matrixA", List.of(List.of(1, 2), List.of(3, 4)),
                    "matrixB", List.of(List.of(5, 6), List.of(7, 8)),
                    "compareSequential", true
            ));
            assertTrue((Boolean) compA.get("success"));

            Map<String, Object> compB = httpPost(client, httpPortB, "/api/compute", Map.of(
                    "operation", "x",
                    "matrixA", List.of(List.of(2, 0), List.of(1, 3)),
                    "matrixB", List.of(List.of(4, 1), List.of(2, 5)),
                    "compareSequential", true
            ));
            assertTrue((Boolean) compB.get("success"));

            // Also execute an async job on Laptop B (WAL-only)
            Map<String, Object> asyncB = httpPost(client, httpPortB, "/api/compute/async", Map.of(
                    "operation", "scalar",
                    "rowsA", 4, "colsA", 4,
                    "scalar", 3.0,
                    "genA", Map.of("generator", "constant-v1", "val", 2.0)
            ));
            String jobBId = (String) asyncB.get("jobId");
            assertNotNull(jobBId);
            LanLifecycleTest.await(() -> {
                Map<String, Object> p = masterB.getJobProgress(jobBId);
                return p != null && "COMPLETED".equals(p.get("status"));
            }, 8000);

            // Laptop A (SQLite) pulls WAL history from Laptop B (WAL-only)
            Map<String, Object> pullToA = httpPost(client, httpPortA, "/api/storage/sync", Map.of(
                    "peerUrl", "http://127.0.0.1:" + httpPortB
            ));
            assertTrue((Boolean) pullToA.get("success"));
            assertTrue(((Number) pullToA.get("importedCount")).intValue() >= 3);
            assertEquals(0, ((Number) pullToA.get("conflictCount")).intValue());

            Map<String, Object> historyA = httpGet(client, httpPortA, "/api/storage/history");
            List<Map<String, Object>> rowsA = (List<Map<String, Object>>) historyA.get("history");
            assertEquals(3, rowsA.size());
            assertEquals(3L, masterA.getStateStore().getSqliteTableCounts().get("solve_history"));
            assertNotNull(masterA.getStateStore().getSqliteJobRow(jobBId));

            // Laptop B (WAL-only) pulls WAL history from Laptop A (SQLite)
            Map<String, Object> pullToB = httpPost(client, httpPortB, "/api/storage/sync", Map.of(
                    "peerUrl", "http://127.0.0.1:" + httpPortA
            ));
            assertTrue((Boolean) pullToB.get("success"));
            assertEquals(0, ((Number) pullToB.get("conflictCount")).intValue());

            Map<String, Object> historyB = httpGet(client, httpPortB, "/api/storage/history");
            List<Map<String, Object>> rowsB = (List<Map<String, Object>>) historyB.get("history");
            assertEquals(3, rowsB.size());

            // Idempotency check: repeating sync produces 0 new imports and 0 conflicts
            Map<String, Object> repeatSync = httpPost(client, httpPortA, "/api/storage/sync", Map.of(
                    "peerUrl", "http://127.0.0.1:" + httpPortB
            ));
            assertEquals(0, ((Number) repeatSync.get("importedCount")).intValue());
            assertEquals(0, ((Number) repeatSync.get("conflictCount")).intValue());

            // Test HTTP SQLite disconnect -> compute -> reconnect failover on Laptop A
            Map<String, Object> disc = httpPost(client, httpPortA, "/api/storage/sqlite/disconnect", Map.of("reason", "test"));
            assertEquals("WAL_FALLBACK", disc.get("activeMode"));

            Map<String, Object> compWhileFallback = httpPost(client, httpPortA, "/api/compute", Map.of(
                    "operation", "-",
                    "matrixA", List.of(List.of(9, 8), List.of(7, 6)),
                    "matrixB", List.of(List.of(1, 2), List.of(3, 4))
            ));
            assertTrue((Boolean) compWhileFallback.get("success"));

            Map<String, Object> rec = httpPost(client, httpPortA, "/api/storage/sqlite/reconnect", Map.of());
            assertEquals("DUAL", rec.get("activeMode"));
            assertEquals(0L, ((Number) rec.get("pendingSyncEvents")).longValue());
            assertEquals(4L, masterA.getStateStore().getSqliteTableCounts().get("solve_history"));
        } finally {
            workerA.stop();
            workerB.stop();
            httpA.stop();
            httpB.stop();
            masterA.stop();
            masterB.stop();
        }
    }
}
