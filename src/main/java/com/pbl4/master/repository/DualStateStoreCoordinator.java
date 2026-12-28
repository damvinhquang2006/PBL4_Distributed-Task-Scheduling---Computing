package com.pbl4.master.repository;

import com.pbl4.common.config.StorageMode;
import com.pbl4.model.dto.WalEventRecord;
import com.pbl4.model.entity.SolveHistoryEntry;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.pbl4.model.entity.TaskResult;
import com.pbl4.common.util.JsonUtils;
import com.pbl4.master.repository.MasterStateStore;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Coordinates crash-safe WAL persistence ({@link MasterStateStore}) and relational SQLite history
 * storage ({@link SqliteStateStore}) with automatic failover to WAL-only mode when SQLite
 * disconnects or is disabled, and deterministic idempotent catch-up synchronization when SQLite
 * reconnects.
 *
 * <p>Because {@code master-state.jsonl} (WAL) is always the authoritative append-only source of truth,
 * laptops running with SQLite enabled and laptops running purely on WAL can share/merge problem-solving
 * history without schema or technology conflicts.</p>
 */
public final class DualStateStoreCoordinator implements AutoCloseable {
    private static final int CATCHUP_BATCH_SIZE = 500;

    private final MasterStateStore walStore;
    private final StorageMode configuredMode;
    private final Path sqlitePath;
    private volatile StorageMode activeMode;
    private volatile SqliteStateStore sqliteStore;

    private final Object sqliteSyncLock = new Object();
    private final ScheduledExecutorService syncScheduler;
    private final AtomicLong fallbackTransitions = new AtomicLong();
    private final AtomicLong catchUpSyncRuns = new AtomicLong();
    private final AtomicLong totalEventsSyncedToSqlite = new AtomicLong();
    private volatile String lastError;
    private volatile long lastSyncAtMillis;
    private volatile boolean closed;

    public DualStateStoreCoordinator(Path dataDirectory) throws IOException {
        this(dataDirectory, resolveConfiguredMode(), resolveConfiguredSqlitePath(dataDirectory));
    }

    public DualStateStoreCoordinator(Path dataDirectory, StorageMode requestedMode, Path customSqlitePath) throws IOException {
        Path normalizedDir = dataDirectory.toAbsolutePath().normalize();
        this.walStore = new MasterStateStore(normalizedDir);
        this.configuredMode = requestedMode == StorageMode.WAL_ONLY ? StorageMode.WAL_ONLY : StorageMode.DUAL;
        this.sqlitePath = (customSqlitePath != null
                ? customSqlitePath
                : normalizedDir.resolve("master-history.db")).toAbsolutePath().normalize();

        if (this.configuredMode == StorageMode.WAL_ONLY) {
            this.activeMode = StorageMode.WAL_ONLY;
            this.sqliteStore = null;
        } else {
            initializeSqliteWithFallback();
        }

        this.syncScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "dual-storage-sync");
            t.setDaemon(true);
            return t;
        });
        if (this.configuredMode == StorageMode.DUAL) {
            this.syncScheduler.scheduleWithFixedDelay(this::backgroundSyncTick, 5, 5, TimeUnit.SECONDS);
        }
    }

    private static StorageMode resolveConfiguredMode() {
        String prop = System.getProperty("pbl4.storage.mode");
        if (prop == null || prop.isBlank()) {
            prop = System.getenv("PBL4_STORAGE_MODE");
        }
        return StorageMode.fromConfig(prop);
    }

    private static Path resolveConfiguredSqlitePath(Path dataDirectory) {
        String prop = System.getProperty("pbl4.sqlite.path");
        if (prop == null || prop.isBlank()) {
            prop = System.getenv("PBL4_SQLITE_PATH");
        }
        return (prop != null && !prop.isBlank()) ? Path.of(prop) : dataDirectory.resolve("master-history.db");
    }

    private void initializeSqliteWithFallback() {
        synchronized (sqliteSyncLock) {
            try {
                this.sqliteStore = new SqliteStateStore(this.sqlitePath);
                this.activeMode = StorageMode.DUAL;
                this.lastError = null;
                catchUpLocked();
            } catch (SQLException | IOException | RuntimeException e) {
                this.activeMode = StorageMode.WAL_FALLBACK;
                this.lastError = "SQLite init failed (" + e.getMessage() + "); running on WAL fallback";
                this.fallbackTransitions.incrementAndGet();
                System.err.println("[DualStorage] " + this.lastError);
            }
        }
    }

    private void backgroundSyncTick() {
        if (closed || configuredMode != StorageMode.DUAL) return;
        synchronized (sqliteSyncLock) {
            if (closed) return;
            try {
                if (activeMode == StorageMode.WAL_FALLBACK) {
                    if (sqliteStore != null && sqliteStore.isManuallyDisconnected()) {
                        return;
                    }
                    if (sqliteStore == null) {
                        sqliteStore = new SqliteStateStore(sqlitePath);
                    } else {
                        sqliteStore.reconnect();
                    }
                    activeMode = StorageMode.DUAL;
                    lastError = null;
                    catchUpLocked();
                } else if (activeMode == StorageMode.DUAL && sqliteStore != null) {
                    long walLine = walStore.getWalLineCount();
                    long synced = sqliteStore.getSyncedWalLine();
                    if (walLine > synced) {
                        catchUpLocked();
                    }
                }
            } catch (SQLException | IOException | RuntimeException e) {
                transitionToFallback(e.getMessage());
            }
        }
    }

    // =========================================================
    // Write Operations (WAL First -> Replicate to SQLite)
    // =========================================================

    public Collection<MasterStateStore.StoredJob> jobs() {
        return walStore.jobs();
    }

    public boolean hasJob(String id) {
        return walStore.hasJob(id);
    }

    public Map<String, String> aliases() {
        return walStore.aliases();
    }

    public Map<String, TaskResult> loadJobResults(String jobId) throws IOException {
        return walStore.loadJobResults(jobId);
    }

    public MasterStateStore.StoredJob findIdempotent(String key, String requestHash) throws IOException {
        return walStore.findIdempotent(key, requestHash);
    }

    public void recordWorkerAlias(String workerId, String displayName) throws IOException {
        WalEventRecord rec = walStore.recordWorkerAliasWithEvent(workerId, displayName);
        replicateEvent(rec);
    }

    public void createJob(String id, Map<String, Object> request, long startedAt, long deadlineAt, int totalTasks,
                          String idempotencyKey, String requestHash) throws IOException {
        WalEventRecord rec = walStore.createJobWithEvent(id, request, startedAt, deadlineAt, totalTasks, idempotencyKey, requestHash);
        replicateEvent(rec);
    }

    public void recordResult(String jobId, TaskResult result) throws IOException {
        WalEventRecord rec = walStore.recordResultWithEvent(jobId, result);
        replicateEvent(rec);
    }

    public void recordAttempt(String jobId, String taskId, String attemptId, String workerId,
                              String workerSession, String masterEpoch, long assignedAt) throws IOException {
        WalEventRecord rec = walStore.recordAttemptWithEvent(jobId, taskId, attemptId, workerId, workerSession, masterEpoch, assignedAt);
        replicateEvent(rec);
    }

    public void updateAttemptState(String jobId, String taskId, String attemptId, String state,
                                   long changedAt, String reason) throws IOException {
        WalEventRecord rec = walStore.updateAttemptStateWithEvent(jobId, taskId, attemptId, state, changedAt, reason);
        replicateEvent(rec);
    }

    public void updateState(String jobId, String state, String error) throws IOException {
        WalEventRecord rec = walStore.updateStateWithEvent(jobId, state, error);
        replicateEvent(rec);
    }

    public void complete(String jobId, Map<String, Object> summary) throws IOException {
        WalEventRecord rec = walStore.completeWithEvent(jobId, summary);
        replicateEvent(rec);
    }

    public void recordSolveHistory(SolveHistoryEntry entry) throws IOException {
        WalEventRecord rec = walStore.recordSolveHistoryWithEvent(entry);
        replicateEvent(rec);
    }

    private void replicateEvent(WalEventRecord rec) {
        if (rec == null || configuredMode == StorageMode.WAL_ONLY) {
            return;
        }
        synchronized (sqliteSyncLock) {
            if (activeMode != StorageMode.DUAL || sqliteStore == null) {
                return;
            }
            try {
                long syncedLine = sqliteStore.getSyncedWalLine();
                if (rec.lineNumber() <= syncedLine) {
                    return;
                }
                if (rec.lineNumber() == syncedLine + 1) {
                    sqliteStore.applyEvent(rec);
                    totalEventsSyncedToSqlite.incrementAndGet();
                    lastSyncAtMillis = System.currentTimeMillis();
                    lastError = null;
                } else {
                    catchUpLocked();
                }
            } catch (SQLException | IOException | RuntimeException e) {
                transitionToFallback(e.getMessage());
            }
        }
    }

    private int catchUpLocked() throws SQLException, IOException {
        if (sqliteStore == null || !sqliteStore.isConnected()) {
            return 0;
        }
        int totalApplied = 0;
        long synced = sqliteStore.getSyncedWalLine();
        long walTotal = walStore.getWalLineCount();
        while (synced < walTotal) {
            List<WalEventRecord> batch = walStore.readWalEventsAfter(synced, CATCHUP_BATCH_SIZE);
            if (batch.isEmpty()) break;
            int applied = sqliteStore.applyWalEvents(batch);
            totalApplied += applied;
            totalEventsSyncedToSqlite.addAndGet(applied);
            synced = sqliteStore.getSyncedWalLine();
            walTotal = walStore.getWalLineCount();
        }
        if (totalApplied > 0) {
            catchUpSyncRuns.incrementAndGet();
            lastSyncAtMillis = System.currentTimeMillis();
        }
        lastError = null;
        return totalApplied;
    }

    private void transitionToFallback(String reason) {
        boolean changed = activeMode != StorageMode.WAL_FALLBACK;
        activeMode = StorageMode.WAL_FALLBACK;
        lastError = reason == null || reason.isBlank() ? "SQLite connection lost" : reason;
        if (changed) {
            fallbackTransitions.incrementAndGet();
            System.err.println("[DualStorage] SQLite unavailable (" + lastError + "); switched cleanly to WAL fallback mode.");
        }
        if (sqliteStore != null && !sqliteStore.isManuallyDisconnected()) {
            sqliteStore.close();
        }
    }

    // =========================================================
    // Failover Control, Catch-up Sync & Cross-Laptop Sync
    // =========================================================

    /**
     * Intentionally disconnects SQLite so Master runs in pure WAL fallback mode until reconnected.
     */
    public Map<String, Object> disconnectSqlite(String reason) {
        synchronized (sqliteSyncLock) {
            if (configuredMode == StorageMode.WAL_ONLY) {
                return getStorageStatus();
            }
            if (sqliteStore != null) {
                sqliteStore.disconnect(reason);
            }
            transitionToFallback(reason == null || reason.isBlank() ? "Disconnected by operator" : reason);
            return getStorageStatus();
        }
    }

    /**
     * Reconnects SQLite and replays all missed WAL events from {@code master-state.jsonl}.
     */
    public Map<String, Object> reconnectSqlite() throws IOException {
        if (configuredMode == StorageMode.WAL_ONLY) {
            throw new IllegalStateException("Master is configured in WAL_ONLY mode; SQLite is disabled.");
        }
        synchronized (sqliteSyncLock) {
            try {
                if (sqliteStore == null) {
                    sqliteStore = new SqliteStateStore(sqlitePath);
                } else {
                    sqliteStore.reconnect();
                }
                activeMode = StorageMode.DUAL;
                int replayed = catchUpLocked();
                Map<String, Object> status = getStorageStatus();
                status.put("replayedEvents", replayed);
                status.put("message", replayed > 0
                        ? "Đã kết nối lại SQLite và đồng bộ bù " + replayed + " sự kiện từ nhật ký WAL."
                        : "Đã kết nối lại SQLite (dữ liệu đã đồng bộ hoàn toàn với WAL).");
                return status;
            } catch (SQLException e) {
                transitionToFallback(e.getMessage());
                throw new IOException("Không thể kết nối lại SQLite: " + e.getMessage(), e);
            }
        }
    }

    /**
     * Runs an immediate catch-up sync from WAL to SQLite if SQLite is connected.
     */
    public Map<String, Object> syncNow() throws IOException {
        if (configuredMode == StorageMode.WAL_ONLY) {
            Map<String, Object> status = getStorageStatus();
            status.put("replayedEvents", 0);
            status.put("message", "Hệ thống đang chạy ở chế độ thuần WAL (không bật SQLite).");
            return status;
        }
        synchronized (sqliteSyncLock) {
            if (activeMode == StorageMode.WAL_FALLBACK) {
                return reconnectSqlite();
            }
            try {
                int replayed = catchUpLocked();
                Map<String, Object> status = getStorageStatus();
                status.put("replayedEvents", replayed);
                status.put("message", "Đã đồng bộ " + replayed + " sự kiện từ WAL sang SQLite.");
                return status;
            } catch (SQLException e) {
                transitionToFallback(e.getMessage());
                throw new IOException("Lỗi đồng bộ WAL -> SQLite: " + e.getMessage(), e);
            }
        }
    }

    public List<WalEventRecord> readWalEventsAfter(long afterLine, int maxEvents) throws IOException {
        return walStore.readWalEventsAfter(afterLine, maxEvents);
    }

    /**
     * Imports WAL events from a peer laptop into the local WAL and catches up SQLite if active.
     */
    public Map<String, Object> importPeerEvents(List<JsonNode> externalEvents) throws IOException {
        MasterStateStore.ImportReport report = walStore.importExternalEvents(externalEvents);
        int sqliteSynced = 0;
        if (configuredMode == StorageMode.DUAL && activeMode == StorageMode.DUAL && !report.importedEvents().isEmpty()) {
            synchronized (sqliteSyncLock) {
                try {
                    sqliteSynced = catchUpLocked();
                } catch (SQLException e) {
                    transitionToFallback(e.getMessage());
                }
            }
        }
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("success", true);
        resp.put("importedCount", report.importedCount());
        resp.put("skippedDuplicates", report.skippedDuplicates());
        resp.put("conflictCount", report.conflictCount());
        resp.put("sqliteSyncedEvents", sqliteSynced);
        resp.put("notes", report.notes());
        resp.put("storage", getStorageStatus());
        return resp;
    }

    /**
     * Pulls WAL events from a remote Master/laptop HTTP API and merges them idempotently locally.
     */
    public Map<String, Object> pullFromPeer(String peerBaseUrl, long afterLine) throws IOException {
        if (peerBaseUrl == null || peerBaseUrl.isBlank()) {
            throw new IllegalArgumentException("peerUrl is required");
        }
        String normalized = peerBaseUrl.strip();
        if (!normalized.startsWith("http://") && !normalized.startsWith("https://")) {
            normalized = "http://" + normalized;
        }
        if (normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        String targetUrl = normalized + "/api/storage/wal/events?afterLine=" + Math.max(0L, afterLine);
        try {
            HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
            HttpRequest req = HttpRequest.newBuilder(URI.create(targetUrl))
                    .timeout(Duration.ofSeconds(15))
                    .GET()
                    .build();
            HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                throw new IOException("Peer Master HTTP " + resp.statusCode() + ": " + resp.body());
            }
            Map<String, Object> payload = JsonUtils.getMapper().readValue(resp.body(), new TypeReference<>() {});
            Object eventsObj = payload.get("events");
            List<JsonNode> nodes = JsonUtils.getMapper().convertValue(
                    eventsObj == null ? List.of() : eventsObj,
                    new TypeReference<>() {}
            );
            Map<String, Object> result = importPeerEvents(nodes);
            result.put("peerUrl", normalized);
            return result;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while pulling WAL from peer " + normalized, e);
        }
    }

    // =========================================================
    // Queries & Status Telemetry
    // =========================================================

    public List<SolveHistoryEntry> getSolveHistory(int limit, String modeFilter, String statusFilter) {
        if (activeMode == StorageMode.DUAL && sqliteStore != null) {
            synchronized (sqliteSyncLock) {
                if (activeMode == StorageMode.DUAL && sqliteStore != null && sqliteStore.isConnected()) {
                    try {
                        long walLine = walStore.getWalLineCount();
                        if (walLine > sqliteStore.getSyncedWalLine()) {
                            catchUpLocked();
                        }
                        return sqliteStore.querySolveHistory(limit, modeFilter, statusFilter);
                    } catch (SQLException | IOException e) {
                        transitionToFallback(e.getMessage());
                    }
                }
            }
        }
        return walStore.getSolveHistory(limit, modeFilter, statusFilter);
    }

    public Map<String, Object> getStorageStatus() {
        Map<String, Object> status = new LinkedHashMap<>();
        long walLines = walStore.getWalLineCount();
        long sqliteSyncedLine = 0L;
        boolean sqliteConnected = false;
        Map<String, Long> tableCounts = null;

        if (configuredMode == StorageMode.DUAL && sqliteStore != null && activeMode == StorageMode.DUAL) {
            synchronized (sqliteSyncLock) {
                if (sqliteStore != null && sqliteStore.isConnected()) {
                    try {
                        sqliteConnected = true;
                        sqliteSyncedLine = sqliteStore.getSyncedWalLine();
                        tableCounts = sqliteStore.getTableCounts();
                    } catch (SQLException e) {
                        transitionToFallback(e.getMessage());
                    }
                }
            }
        }

        status.put("configuredMode", configuredMode.name());
        status.put("activeMode", activeMode.name());
        status.put("sqliteEnabled", configuredMode == StorageMode.DUAL);
        status.put("sqliteConnected", sqliteConnected);
        status.put("walLineCount", walLines);
        status.put("sqliteSyncedLine", sqliteSyncedLine);
        status.put("pendingSyncEvents", sqliteConnected ? Math.max(0L, walLines - sqliteSyncedLine) : walLines);
        status.put("walPath", walStore.getJournalPath().toString());
        status.put("sqlitePath", configuredMode == StorageMode.DUAL ? sqlitePath.toString() : null);
        status.put("fallbackTransitions", fallbackTransitions.get());
        status.put("catchUpSyncRuns", catchUpSyncRuns.get());
        status.put("totalEventsSyncedToSqlite", totalEventsSyncedToSqlite.get());
        status.put("lastSyncAt", lastSyncAtMillis > 0 ? lastSyncAtMillis : null);
        status.put("lastError", lastError);
        status.put("historyCount", walStore.getSolveHistory(0, null, null).size());
        if (tableCounts != null) {
            status.put("sqliteTables", tableCounts);
        }
        return status;
    }

    public Map<String, Long> getSqliteTableCounts() throws SQLException {
        synchronized (sqliteSyncLock) {
            if (sqliteStore == null || !sqliteStore.isConnected()) {
                throw new SQLException("SQLite is not connected");
            }
            return sqliteStore.getTableCounts();
        }
    }

    public Map<String, Object> getSqliteJobRow(String jobId) throws SQLException {
        synchronized (sqliteSyncLock) {
            if (sqliteStore == null || !sqliteStore.isConnected()) {
                return null;
            }
            return sqliteStore.getJobRow(jobId);
        }
    }

    public MasterStateStore getWalStore() {
        return walStore;
    }

    @Override
    public void close() throws IOException {
        closed = true;
        syncScheduler.shutdownNow();
        synchronized (sqliteSyncLock) {
            if (sqliteStore != null) {
                sqliteStore.close();
            }
        }
        walStore.close();
    }
}
