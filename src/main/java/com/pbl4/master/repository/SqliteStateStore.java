package com.pbl4.master.repository;

import com.pbl4.model.dto.WalEventRecord;
import com.pbl4.model.entity.SolveHistoryEntry;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.pbl4.common.util.JsonUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Relational history store backed by embedded SQLite (with internal SQLite WAL mode).
 * Stores distributed jobs, task attempts, task results, worker aliases, problem-solving history,
 * and a {@code wal_sync_watermark} table to enable conflict-free idempotent catch-up replay
 * from {@code master-state.jsonl}.
 */
public final class SqliteStateStore implements AutoCloseable {
    private final Path dbPath;
    private final String jdbcUrl;
    private Connection connection;
    private boolean manuallyDisconnected = false;
    private String lastError;

    public SqliteStateStore(Path dbPath) throws SQLException {
        this.dbPath = dbPath.toAbsolutePath().normalize();
        this.jdbcUrl = "jdbc:sqlite:" + this.dbPath;
        connectAndInit();
    }

    public Path getDbPath() {
        return dbPath;
    }

    public synchronized boolean isConnected() {
        if (manuallyDisconnected || connection == null) {
            return false;
        }
        try {
            if (connection.isClosed()) {
                return false;
            }
            try (Statement st = connection.createStatement(); ResultSet rs = st.executeQuery("SELECT 1")) {
                return rs.next();
            }
        } catch (SQLException e) {
            lastError = e.getMessage();
            closeQuietly();
            return false;
        }
    }

    public synchronized boolean isManuallyDisconnected() {
        return manuallyDisconnected;
    }

    public synchronized String getLastError() {
        return lastError;
    }

    /**
     * Simulates or performs an intentional SQLite disconnect (forcing the coordinator into WAL_FALLBACK).
     */
    public synchronized void disconnect(String reason) {
        manuallyDisconnected = true;
        lastError = reason == null || reason.isBlank() ? "SQLite connection disconnected" : reason;
        closeQuietly();
    }

    /**
     * Re-opens the SQLite JDBC connection and ensures schema readiness.
     */
    public synchronized void reconnect() throws SQLException {
        manuallyDisconnected = false;
        if (connection != null && !connection.isClosed()) {
            return;
        }
        connectAndInit();
    }

    private void connectAndInit() throws SQLException {
        try {
            if (dbPath.getParent() != null) {
                Files.createDirectories(dbPath.getParent());
            }
        } catch (IOException e) {
            throw new SQLException("Cannot create SQLite directory: " + e.getMessage(), e);
        }
        try {
            Class.forName("org.sqlite.JDBC");
        } catch (ClassNotFoundException e) {
            throw new SQLException("SQLite JDBC driver unavailable: " + e.getMessage(), e);
        }
        Connection conn = DriverManager.getConnection(jdbcUrl);
        try (Statement st = conn.createStatement()) {
            st.execute("PRAGMA journal_mode=WAL");
            st.execute("PRAGMA synchronous=NORMAL");
            st.execute("PRAGMA busy_timeout=5000");
            st.execute("PRAGMA foreign_keys=ON");
        } catch (SQLException e) {
            try {
                conn.close();
            } catch (SQLException ignored) {
            }
            throw e;
        }
        this.connection = conn;
        initSchema();
        this.lastError = null;
    }

    private void initSchema() throws SQLException {
        try (Statement st = connection.createStatement()) {
            st.execute("""
                CREATE TABLE IF NOT EXISTS jobs (
                    job_id TEXT PRIMARY KEY,
                    idempotency_key TEXT UNIQUE,
                    request_hash TEXT,
                    operation TEXT,
                    title TEXT,
                    rows_a INTEGER,
                    cols_a INTEGER,
                    rows_b INTEGER,
                    cols_b INTEGER,
                    request_json TEXT,
                    started_at INTEGER NOT NULL,
                    deadline_at INTEGER NOT NULL,
                    total_tasks INTEGER NOT NULL,
                    completed_tasks INTEGER NOT NULL DEFAULT 0,
                    state TEXT NOT NULL,
                    error TEXT,
                    result_summary_json TEXT,
                    updated_at INTEGER NOT NULL
                )
            """);
            st.execute("""
                CREATE TABLE IF NOT EXISTS task_attempts (
                    attempt_id TEXT PRIMARY KEY,
                    job_id TEXT NOT NULL,
                    task_id TEXT NOT NULL,
                    worker_id TEXT NOT NULL,
                    worker_session TEXT NOT NULL,
                    master_epoch TEXT NOT NULL,
                    assigned_at INTEGER NOT NULL,
                    state TEXT NOT NULL,
                    changed_at INTEGER,
                    reason TEXT,
                    FOREIGN KEY(job_id) REFERENCES jobs(job_id) ON DELETE CASCADE
                )
            """);
            st.execute("""
                CREATE TABLE IF NOT EXISTS task_results (
                    job_id TEXT NOT NULL,
                    task_id TEXT NOT NULL,
                    attempt_id TEXT,
                    worker_id TEXT,
                    artifact_path TEXT,
                    sha256 TEXT,
                    committed_at INTEGER NOT NULL,
                    PRIMARY KEY(job_id, task_id),
                    FOREIGN KEY(job_id) REFERENCES jobs(job_id) ON DELETE CASCADE
                )
            """);
            st.execute("""
                CREATE TABLE IF NOT EXISTS worker_aliases (
                    worker_id TEXT PRIMARY KEY,
                    display_name TEXT NOT NULL,
                    updated_at INTEGER NOT NULL
                )
            """);
            st.execute("""
                CREATE TABLE IF NOT EXISTS solve_history (
                    history_id TEXT PRIMARY KEY,
                    mode TEXT NOT NULL,
                    operation TEXT NOT NULL,
                    title TEXT,
                    rows_a INTEGER,
                    cols_a INTEGER,
                    rows_b INTEGER,
                    cols_b INTEGER,
                    status TEXT NOT NULL,
                    total_tasks INTEGER,
                    workers_used INTEGER,
                    worker_ids_json TEXT,
                    machine_ids_json TEXT,
                    distributed_time_ms REAL,
                    sequential_time_ms REAL,
                    speedup REAL,
                    efficiency REAL,
                    scalar_result REAL,
                    error TEXT,
                    source_master TEXT,
                    recorded_at INTEGER NOT NULL,
                    summary_json TEXT
                )
            """);
            st.execute("""
                CREATE TABLE IF NOT EXISTS wal_sync_watermark (
                    id INTEGER PRIMARY KEY CHECK (id = 1),
                    last_wal_line INTEGER NOT NULL DEFAULT 0,
                    updated_at INTEGER NOT NULL
                )
            """);
            st.execute("CREATE INDEX IF NOT EXISTS idx_jobs_started_at ON jobs(started_at DESC)");
            st.execute("CREATE INDEX IF NOT EXISTS idx_attempts_job ON task_attempts(job_id)");
            st.execute("CREATE INDEX IF NOT EXISTS idx_history_recorded_at ON solve_history(recorded_at DESC)");
            st.execute("INSERT OR IGNORE INTO wal_sync_watermark (id, last_wal_line, updated_at) VALUES (1, 0, 0)");
        }
    }

    public synchronized long getSyncedWalLine() throws SQLException {
        ensureActiveConnection();
        try (PreparedStatement ps = connection.prepareStatement("SELECT last_wal_line FROM wal_sync_watermark WHERE id = 1");
             ResultSet rs = ps.executeQuery()) {
            return rs.next() ? rs.getLong(1) : 0L;
        }
    }

    public synchronized void applyEvent(WalEventRecord event) throws SQLException {
        if (event == null) return;
        applyWalEvents(List.of(event));
    }

    public synchronized int applyWalEvents(List<WalEventRecord> events) throws SQLException {
        if (events == null || events.isEmpty()) return 0;
        ensureActiveConnection();
        boolean prevAutoCommit = connection.getAutoCommit();
        connection.setAutoCommit(false);
        long maxLine = 0L;
        int applied = 0;
        try {
            for (WalEventRecord rec : events) {
                if (rec == null || rec.payload() == null) continue;
                applySingleEvent(rec.type(), rec.payload());
                if (rec.lineNumber() > maxLine) {
                    maxLine = rec.lineNumber();
                }
                applied++;
            }
            if (maxLine > 0) {
                try (PreparedStatement ps = connection.prepareStatement(
                        "UPDATE wal_sync_watermark SET last_wal_line = MAX(last_wal_line, ?), updated_at = ? WHERE id = 1")) {
                    ps.setLong(1, maxLine);
                    ps.setLong(2, System.currentTimeMillis());
                    ps.executeUpdate();
                }
            }
            connection.commit();
            lastError = null;
            return applied;
        } catch (SQLException e) {
            lastError = e.getMessage();
            try {
                connection.rollback();
            } catch (SQLException rollbackEx) {
                e.addSuppressed(rollbackEx);
            }
            throw e;
        } finally {
            try {
                connection.setAutoCommit(prevAutoCommit);
            } catch (SQLException ignored) {
            }
        }
    }

    private void applySingleEvent(String type, JsonNode e) throws SQLException {
        if (type == null || e == null) return;
        long now = System.currentTimeMillis();
        switch (type) {
            case "WORKER_ALIAS" -> {
                String workerId = e.path("workerId").asText("");
                String displayName = e.path("displayName").asText("");
                if (workerId.isBlank() || displayName.isBlank()) return;
                long updatedAt = e.path("updatedAt").asLong(now);
                try (PreparedStatement ps = connection.prepareStatement("""
                        INSERT INTO worker_aliases (worker_id, display_name, updated_at)
                        VALUES (?, ?, ?)
                        ON CONFLICT(worker_id) DO UPDATE SET
                            display_name = excluded.display_name,
                            updated_at = excluded.updated_at
                        """)) {
                    ps.setString(1, workerId);
                    ps.setString(2, displayName);
                    ps.setLong(3, updatedAt);
                    ps.executeUpdate();
                }
            }
            case "SOLVE_HISTORY" -> {
                JsonNode entryNode = e.get("entry");
                if (entryNode == null || entryNode.isNull()) return;
                SolveHistoryEntry entry;
                try {
                    entry = JsonUtils.getMapper().treeToValue(entryNode, SolveHistoryEntry.class);
                } catch (Exception ex) {
                    throw new SQLException("Invalid SOLVE_HISTORY JSON: " + ex.getMessage(), ex);
                }
                upsertSolveHistory(entry);
            }
            case "CREATE" -> {
                String jobId = e.path("jobId").asText("");
                if (jobId.isBlank()) return;
                JsonNode req = e.get("request");
                String op = req != null ? req.path("operation").asText(null) : null;
                int rowsA = req != null ? req.path("rowsA").asInt(0) : 0;
                int colsA = req != null ? req.path("colsA").asInt(0) : 0;
                int rowsB = req != null ? req.path("rowsB").asInt(0) : 0;
                int colsB = req != null ? req.path("colsB").asInt(0) : 0;
                String title = op == null ? jobId : ("Tinh toan ma tran phan tan [" + op + "]: A [" + rowsA + " x " + colsA + "]");
                String reqJson = req != null && !req.isNull() ? JsonUtils.toJson(req) : null;
                String idemKey = e.hasNonNull("idempotencyKey") ? e.path("idempotencyKey").asText() : null;
                String reqHash = e.hasNonNull("requestHash") ? e.path("requestHash").asText() : null;
                long startedAt = e.path("startedAt").asLong(now);
                long deadlineAt = e.path("deadlineAt").asLong(startedAt);
                int totalTasks = Math.max(1, e.path("totalTasks").asInt(1));

                try (PreparedStatement ps = connection.prepareStatement("""
                        INSERT INTO jobs (
                            job_id, idempotency_key, request_hash, operation, title,
                            rows_a, cols_a, rows_b, cols_b, request_json,
                            started_at, deadline_at, total_tasks, completed_tasks, state, updated_at
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, 'RUNNING', ?)
                        ON CONFLICT(job_id) DO NOTHING
                        """)) {
                    ps.setString(1, jobId);
                    setNullableString(ps, 2, idemKey);
                    setNullableString(ps, 3, reqHash);
                    setNullableString(ps, 4, op);
                    setNullableString(ps, 5, title);
                    ps.setInt(6, rowsA);
                    ps.setInt(7, colsA);
                    ps.setInt(8, rowsB);
                    ps.setInt(9, colsB);
                    setNullableString(ps, 10, reqJson);
                    ps.setLong(11, startedAt);
                    ps.setLong(12, deadlineAt);
                    ps.setInt(13, totalTasks);
                    ps.setLong(14, startedAt);
                    ps.executeUpdate();
                }
            }
            case "ATTEMPT" -> {
                String jobId = e.path("jobId").asText("");
                String taskId = e.path("taskId").asText("");
                String attemptId = e.path("attemptId").asText("");
                if (jobId.isBlank() || taskId.isBlank() || attemptId.isBlank()) return;
                try (PreparedStatement ps = connection.prepareStatement("""
                        INSERT INTO task_attempts (
                            attempt_id, job_id, task_id, worker_id, worker_session, master_epoch, assigned_at, state
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, 'ASSIGNED')
                        ON CONFLICT(attempt_id) DO NOTHING
                        """)) {
                    ps.setString(1, attemptId);
                    ps.setString(2, jobId);
                    ps.setString(3, taskId);
                    ps.setString(4, e.path("workerId").asText(""));
                    ps.setString(5, e.path("workerSession").asText(""));
                    ps.setString(6, e.path("masterEpoch").asText(""));
                    ps.setLong(7, e.path("assignedAt").asLong(now));
                    ps.executeUpdate();
                }
            }
            case "ATTEMPT_STATE" -> {
                String attemptId = e.path("attemptId").asText("");
                String state = e.path("state").asText("");
                if (attemptId.isBlank() || state.isBlank()) return;
                try (PreparedStatement ps = connection.prepareStatement("""
                        UPDATE task_attempts SET state = ?, changed_at = ?, reason = ? WHERE attempt_id = ?
                        """)) {
                    ps.setString(1, state);
                    ps.setLong(2, e.path("changedAt").asLong(now));
                    setNullableString(ps, 3, e.hasNonNull("reason") ? e.path("reason").asText() : null);
                    ps.setString(4, attemptId);
                    ps.executeUpdate();
                }
            }
            case "RESULT" -> {
                String jobId = e.path("jobId").asText("");
                String taskId = e.path("taskId").asText("");
                if (jobId.isBlank() || taskId.isBlank()) return;
                String attemptId = e.hasNonNull("attemptId") ? e.path("attemptId").asText() : null;
                String workerId = e.hasNonNull("workerId") ? e.path("workerId").asText() : null;
                String artifact = e.hasNonNull("artifact") ? e.path("artifact").asText() : null;
                String sha256 = e.hasNonNull("sha256") ? e.path("sha256").asText() : null;
                long committedAt = e.path("committedAt").asLong(now);
                try (PreparedStatement ps = connection.prepareStatement("""
                        INSERT INTO task_results (job_id, task_id, attempt_id, worker_id, artifact_path, sha256, committed_at)
                        VALUES (?, ?, ?, ?, ?, ?, ?)
                        ON CONFLICT(job_id, task_id) DO NOTHING
                        """)) {
                    ps.setString(1, jobId);
                    ps.setString(2, taskId);
                    setNullableString(ps, 3, attemptId);
                    setNullableString(ps, 4, workerId);
                    setNullableString(ps, 5, artifact);
                    setNullableString(ps, 6, sha256);
                    ps.setLong(7, committedAt);
                    ps.executeUpdate();
                }
                if (attemptId != null && !attemptId.isBlank()) {
                    try (PreparedStatement ps = connection.prepareStatement(
                            "UPDATE task_attempts SET state = 'SUCCEEDED', changed_at = ? WHERE attempt_id = ?")) {
                        ps.setLong(1, committedAt);
                        ps.setString(2, attemptId);
                        ps.executeUpdate();
                    }
                }
                try (PreparedStatement ps = connection.prepareStatement("""
                        UPDATE jobs SET completed_tasks = (SELECT COUNT(*) FROM task_results WHERE job_id = ?), updated_at = ? WHERE job_id = ?
                        """)) {
                    ps.setString(1, jobId);
                    ps.setLong(2, committedAt);
                    ps.setString(3, jobId);
                    ps.executeUpdate();
                }
            }
            case "STATE" -> {
                String jobId = e.path("jobId").asText("");
                String state = e.path("state").asText("RUNNING");
                if (jobId.isBlank()) return;
                String error = e.hasNonNull("error") ? e.path("error").asText() : null;
                long updatedAt = e.path("updatedAt").asLong(now);
                try (PreparedStatement ps = connection.prepareStatement(
                        "UPDATE jobs SET state = ?, error = ?, updated_at = ? WHERE job_id = ?")) {
                    ps.setString(1, state);
                    setNullableString(ps, 2, error);
                    ps.setLong(3, updatedAt);
                    ps.setString(4, jobId);
                    ps.executeUpdate();
                }
            }
            case "COMPLETE" -> {
                String jobId = e.path("jobId").asText("");
                if (jobId.isBlank()) return;
                JsonNode summary = e.get("summary");
                String summaryJson = summary != null && !summary.isNull() ? JsonUtils.toJson(summary) : null;
                long updatedAt = e.path("updatedAt").asLong(now);
                try (PreparedStatement ps = connection.prepareStatement("""
                        UPDATE jobs SET state = 'COMPLETED', error = NULL, result_summary_json = ?,
                            completed_tasks = total_tasks, updated_at = ? WHERE job_id = ?
                        """)) {
                    setNullableString(ps, 1, summaryJson);
                    ps.setLong(2, updatedAt);
                    ps.setString(3, jobId);
                    ps.executeUpdate();
                }
            }
            default -> {
                // Unknown event types are safely ignored
            }
        }
    }

    private void upsertSolveHistory(SolveHistoryEntry entry) throws SQLException {
        if (entry == null || entry.historyId == null || entry.historyId.isBlank()) return;
        String workerIdsJson = JsonUtils.toJson(entry.workerIds == null ? List.of() : entry.workerIds);
        String machineIdsJson = JsonUtils.toJson(entry.machineIds == null ? List.of() : entry.machineIds);
        String summaryJson = entry.summary == null || entry.summary.isEmpty() ? null : JsonUtils.toJson(entry.summary);

        try (PreparedStatement ps = connection.prepareStatement("""
                INSERT INTO solve_history (
                    history_id, mode, operation, title, rows_a, cols_a, rows_b, cols_b,
                    status, total_tasks, workers_used, worker_ids_json, machine_ids_json,
                    distributed_time_ms, sequential_time_ms, speedup, efficiency, scalar_result,
                    error, source_master, recorded_at, summary_json
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(history_id) DO UPDATE SET
                    status = excluded.status,
                    total_tasks = excluded.total_tasks,
                    workers_used = excluded.workers_used,
                    worker_ids_json = excluded.worker_ids_json,
                    machine_ids_json = excluded.machine_ids_json,
                    distributed_time_ms = excluded.distributed_time_ms,
                    sequential_time_ms = excluded.sequential_time_ms,
                    speedup = excluded.speedup,
                    efficiency = excluded.efficiency,
                    scalar_result = excluded.scalar_result,
                    error = excluded.error,
                    summary_json = excluded.summary_json
                """)) {
            ps.setString(1, entry.historyId);
            ps.setString(2, entry.mode == null ? "ASYNC_MATRIX" : entry.mode);
            ps.setString(3, entry.operation == null ? "unknown" : entry.operation);
            setNullableString(ps, 4, entry.title);
            ps.setInt(5, entry.rowsA);
            ps.setInt(6, entry.colsA);
            ps.setInt(7, entry.rowsB);
            ps.setInt(8, entry.colsB);
            ps.setString(9, entry.status == null ? "COMPLETED" : entry.status);
            ps.setInt(10, entry.totalTasks);
            ps.setInt(11, entry.workersUsed);
            ps.setString(12, workerIdsJson);
            ps.setString(13, machineIdsJson);
            setNullableDouble(ps, 14, entry.distributedTimeMs);
            setNullableDouble(ps, 15, entry.sequentialTimeMs);
            setNullableDouble(ps, 16, entry.speedup);
            setNullableDouble(ps, 17, entry.efficiency);
            setNullableDouble(ps, 18, entry.scalarResult);
            setNullableString(ps, 19, entry.error);
            setNullableString(ps, 20, entry.sourceMaster);
            ps.setLong(21, entry.recordedAt > 0 ? entry.recordedAt : System.currentTimeMillis());
            setNullableString(ps, 22, summaryJson);
            ps.executeUpdate();
        }
    }

    public synchronized List<SolveHistoryEntry> querySolveHistory(int limit, String modeFilter, String statusFilter) throws SQLException {
        ensureActiveConnection();
        StringBuilder sql = new StringBuilder("SELECT * FROM solve_history WHERE 1=1");
        List<Object> params = new ArrayList<>();
        if (modeFilter != null && !modeFilter.isBlank()) {
            sql.append(" AND UPPER(mode) = UPPER(?)");
            params.add(modeFilter.strip());
        }
        if (statusFilter != null && !statusFilter.isBlank()) {
            sql.append(" AND UPPER(status) = UPPER(?)");
            params.add(statusFilter.strip());
        }
        sql.append(" ORDER BY recorded_at DESC");
        if (limit > 0) {
            sql.append(" LIMIT ?");
            params.add(limit);
        }
        List<SolveHistoryEntry> rows = new ArrayList<>();
        try (PreparedStatement ps = connection.prepareStatement(sql.toString())) {
            for (int i = 0; i < params.size(); i++) {
                Object val = params.get(i);
                if (val instanceof Integer idx) ps.setInt(i + 1, idx);
                else ps.setString(i + 1, String.valueOf(val));
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    SolveHistoryEntry entry = new SolveHistoryEntry();
                    entry.historyId = rs.getString("history_id");
                    entry.mode = rs.getString("mode");
                    entry.operation = rs.getString("operation");
                    entry.title = rs.getString("title");
                    entry.rowsA = rs.getInt("rows_a");
                    entry.colsA = rs.getInt("cols_a");
                    entry.rowsB = rs.getInt("rows_b");
                    entry.colsB = rs.getInt("cols_b");
                    entry.status = rs.getString("status");
                    entry.totalTasks = rs.getInt("total_tasks");
                    entry.workersUsed = rs.getInt("workers_used");
                    entry.workerIds = parseJsonList(rs.getString("worker_ids_json"));
                    entry.machineIds = parseJsonList(rs.getString("machine_ids_json"));
                    entry.distributedTimeMs = getNullableDouble(rs, "distributed_time_ms");
                    entry.sequentialTimeMs = getNullableDouble(rs, "sequential_time_ms");
                    entry.speedup = getNullableDouble(rs, "speedup");
                    entry.efficiency = getNullableDouble(rs, "efficiency");
                    entry.scalarResult = getNullableDouble(rs, "scalar_result");
                    entry.error = rs.getString("error");
                    entry.sourceMaster = rs.getString("source_master");
                    entry.recordedAt = rs.getLong("recorded_at");
                    entry.summary = parseJsonMap(rs.getString("summary_json"));
                    rows.add(entry);
                }
            }
        }
        return rows;
    }

    public synchronized Map<String, Long> getTableCounts() throws SQLException {
        ensureActiveConnection();
        Map<String, Long> counts = new LinkedHashMap<>();
        for (String table : List.of("jobs", "task_attempts", "task_results", "worker_aliases", "solve_history")) {
            try (Statement st = connection.createStatement();
                 ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + table)) {
                counts.put(table, rs.next() ? rs.getLong(1) : 0L);
            }
        }
        return counts;
    }

    public synchronized Map<String, Object> getJobRow(String jobId) throws SQLException {
        ensureActiveConnection();
        try (PreparedStatement ps = connection.prepareStatement("SELECT * FROM jobs WHERE job_id = ?")) {
            ps.setString(1, jobId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return null;
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("jobId", rs.getString("job_id"));
                row.put("operation", rs.getString("operation"));
                row.put("title", rs.getString("title"));
                row.put("rowsA", rs.getInt("rows_a"));
                row.put("colsA", rs.getInt("cols_a"));
                row.put("rowsB", rs.getInt("rows_b"));
                row.put("colsB", rs.getInt("cols_b"));
                row.put("startedAt", rs.getLong("started_at"));
                row.put("deadlineAt", rs.getLong("deadline_at"));
                row.put("totalTasks", rs.getInt("total_tasks"));
                row.put("completedTasks", rs.getInt("completed_tasks"));
                row.put("state", rs.getString("state"));
                row.put("error", rs.getString("error"));
                row.put("updatedAt", rs.getLong("updated_at"));
                return row;
            }
        }
    }

    private void ensureActiveConnection() throws SQLException {
        if (manuallyDisconnected) {
            throw new SQLException("SQLite store is disconnected");
        }
        if (connection == null || connection.isClosed()) {
            throw new SQLException("SQLite connection is closed");
        }
    }

    private static void setNullableString(PreparedStatement ps, int idx, String value) throws SQLException {
        if (value == null) ps.setNull(idx, Types.VARCHAR);
        else ps.setString(idx, value);
    }

    private static void setNullableDouble(PreparedStatement ps, int idx, Double value) throws SQLException {
        if (value == null || !Double.isFinite(value)) ps.setNull(idx, Types.REAL);
        else ps.setDouble(idx, value);
    }

    private static Double getNullableDouble(ResultSet rs, String col) throws SQLException {
        double v = rs.getDouble(col);
        return rs.wasNull() ? null : v;
    }

    private static List<String> parseJsonList(String json) {
        if (json == null || json.isBlank()) return List.of();
        try {
            return JsonUtils.getMapper().readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return List.of();
        }
    }

    private static Map<String, Object> parseJsonMap(String json) {
        if (json == null || json.isBlank()) return Map.of();
        try {
            return JsonUtils.getMapper().readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return Map.of();
        }
    }

    private void closeQuietly() {
        if (connection != null) {
            try {
                connection.close();
            } catch (SQLException ignored) {
            }
            connection = null;
        }
    }

    @Override
    public synchronized void close() {
        closeQuietly();
    }
}
