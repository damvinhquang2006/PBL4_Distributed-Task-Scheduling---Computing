package com.pbl4.model.entity;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Unified problem-solving history entry recorded in both WAL (master-state.jsonl)
 * and SQLite (solve_history table) across sync, async, benchmark, and graph computations.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public final class SolveHistoryEntry {
    public String historyId;
    public String mode;          // SYNC_MATRIX | ASYNC_MATRIX | BENCHMARK | GRAPH
    public String operation;     // +, -, %, x, scalar, t, inv, det, rank, matrix_multiply, graph_dijkstra, ...
    public String title;
    public int rowsA;
    public int colsA;
    public int rowsB;
    public int colsB;
    public String status;        // COMPLETED | FAILED | CANCELLED
    public int totalTasks;
    public int workersUsed;
    public List<String> workerIds = new ArrayList<>();
    public List<String> machineIds = new ArrayList<>();
    public Double distributedTimeMs;
    public Double sequentialTimeMs;
    public Double speedup;
    public Double efficiency;
    public Double scalarResult;
    public String error;
    public String sourceMaster;
    public long recordedAt;
    public Map<String, Object> summary = new LinkedHashMap<>();

    public SolveHistoryEntry() {
    }

    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("historyId", historyId);
        m.put("mode", mode);
        m.put("operation", operation);
        m.put("title", title);
        m.put("rowsA", rowsA);
        m.put("colsA", colsA);
        m.put("rowsB", rowsB);
        m.put("colsB", colsB);
        m.put("status", status);
        m.put("totalTasks", totalTasks);
        m.put("workersUsed", workersUsed);
        m.put("workerIds", workerIds == null ? List.of() : workerIds);
        m.put("machineIds", machineIds == null ? List.of() : machineIds);
        m.put("distributedTimeMs", distributedTimeMs);
        m.put("sequentialTimeMs", sequentialTimeMs);
        m.put("speedup", speedup);
        m.put("efficiency", efficiency);
        m.put("scalarResult", scalarResult);
        m.put("error", error);
        m.put("sourceMaster", sourceMaster);
        m.put("recordedAt", recordedAt);
        m.put("summary", summary == null ? Map.of() : summary);
        return m;
    }
}
