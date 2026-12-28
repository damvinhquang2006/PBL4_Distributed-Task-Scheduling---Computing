package com.pbl4.master.controller;

import com.pbl4.algorithm.graph.Graph;
import com.pbl4.algorithm.graph.ShortestPathAlgorithms;
import com.pbl4.algorithm.matrix.Matrix;
import com.pbl4.algorithm.matrix.MatrixOperations;
import com.pbl4.model.enums.LoadBalancingPolicy;
import com.pbl4.model.entity.WorkerInfo;
import com.pbl4.model.enums.WorkerStatus;
import com.pbl4.common.util.JsonUtils;
import com.pbl4.master.service.cluster.LocalWorkerManager;
import com.pbl4.master.controller.MasterServer;
import com.pbl4.master.service.job.MatrixJobPlan;
import com.pbl4.model.entity.SolveHistoryEntry;
import com.pbl4.model.dto.WalEventRecord;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.Executors;

/**
 * Embedded HTTP REST API Server cho Master de ket noi voi Frontend ReactJS.
 * Cung cap cac endpoint giam sat cum, can bang tai va giai ma tran truc quan.
 */
public class MasterHttpServer {
    private static final int MAX_HTTP_BODY_BYTES = 32 * 1024 * 1024;
    private static final long BENCH_SEQ_CACHE_TTL_MS = 5 * 60 * 1000L;
    private static final int BENCH_SEQ_CACHE_MAX = 32;
    private record CachedSeqBaseline(double timeMs, boolean estimated, int samples, String note, long storedAtMs) {}
    private final Map<String, CachedSeqBaseline> benchmarkSeqCache = Collections.synchronizedMap(
            new LinkedHashMap<>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, CachedSeqBaseline> eldest) {
                    return size() > BENCH_SEQ_CACHE_MAX;
                }
            });
    private final MasterServer masterServer;
    private final int port;
    private HttpServer server;
    private java.util.concurrent.ExecutorService executor;

    public MasterHttpServer(MasterServer masterServer, int port) {
        this.masterServer = masterServer;
        this.port = port;
    }

    public void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress(port), 0);
        int cpus = Math.max(1, Runtime.getRuntime().availableProcessors());
        int corePoolSize = Math.max(4, Math.min(8, cpus));
        int maxPoolSize = Math.max(12, Math.min(24, cpus * 2));
        java.util.concurrent.ThreadPoolExecutor httpPool = new java.util.concurrent.ThreadPoolExecutor(
                corePoolSize,
                maxPoolSize,
                60L,
                java.util.concurrent.TimeUnit.SECONDS,
                new java.util.concurrent.ArrayBlockingQueue<>(128),
                runnable -> {
                    Thread t = new Thread(runnable, "master-http");
                    t.setDaemon(true);
                    return t;
                },
                new java.util.concurrent.ThreadPoolExecutor.CallerRunsPolicy());
        httpPool.allowCoreThreadTimeOut(true);
        executor = httpPool;
        server.setExecutor(executor);

        // Dang ky cac endpoint API
        server.createContext("/api/status", this::handleStatus);
        server.createContext("/api/cluster", this::handleCluster);
        server.createContext("/api/workers", this::handleWorkers);
        server.createContext("/api/workers/toggle", this::handleToggleWorker);
        server.createContext("/api/workers/rename", this::handleRenameWorker);
        server.createContext("/api/workers/state", this::handleWorkersState);
        server.createContext("/api/local-workers", this::handleLocalWorkers);
        server.createContext("/api/local-workers/start", this::handleLocalWorkersStart);
        server.createContext("/api/local-workers/stop", this::handleLocalWorkersStop);
        server.createContext("/api/policy", this::handlePolicy);
        server.createContext("/api/compute", this::handleCompute);
        server.createContext("/api/compute/async", this::handleComputeAsync);
        server.createContext("/api/jobs/progress", this::handleJobProgress);
        server.createContext("/api/jobs/cancel", this::handleJobCancel);
        server.createContext("/api/jobs/result", this::handleJobResult);
        server.createContext("/api/jobs", this::handleJobList);
        server.createContext("/api/cluster/scale50", this::handleScale50);
        server.createContext("/api/cluster/jar", this::handleClusterJar);
        server.createContext("/api/cluster/failover-test", this::handleFailoverTest);
        server.createContext("/api/starter", this::handleStarter);
        server.createContext("/api/workers/limit", this::handleWorkersLimit);
        server.createContext("/api/benchmark/run", this::handleBenchmarkRun);
        server.createContext("/api/network-info", this::handleNetworkInfo);
        server.createContext("/api/workers/retarget", this::handleWorkersRetarget);
        server.createContext("/api/peer/connect", this::handlePeerConnect);
        server.createContext("/api/storage/status", this::handleStorageStatus);
        server.createContext("/api/storage/history", this::handleStorageHistory);
        server.createContext("/api/storage/sqlite/disconnect", this::handleStorageSqliteDisconnect);
        server.createContext("/api/storage/sqlite/reconnect", this::handleStorageSqliteReconnect);
        server.createContext("/api/storage/sync", this::handleStorageSync);
        server.createContext("/api/storage/wal/events", this::handleStorageWalEvents);
        server.createContext("/api/storage/wal/import", this::handleStorageWalImport);

        server.start();
        System.out.printf("[MasterHttpServer] REST API Server san sang tai: http://localhost:%d/api/%n", port);
    }

    private void handleJobList(HttpExchange exchange) throws IOException {
        if (handleCors(exchange)) return;
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendResponse(exchange, 405, Map.of("error", "Method Not Allowed")); return;
        }
        sendResponse(exchange, 200, Map.of("jobs", masterServer.getAsyncJobList()));
    }

    private void handleJobResult(HttpExchange exchange) throws IOException {
        if (handleCors(exchange)) return;
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendResponse(exchange, 405, Map.of("error", "Method Not Allowed")); return;
        }
        String jobId = queryValue(exchange, "jobId");
        if (jobId == null || jobId.isBlank()) { sendResponse(exchange, 400, Map.of("error", "jobId is required")); return; }
        try {
            int startRow = Integer.parseInt(Optional.ofNullable(queryValue(exchange, "startRow")).orElse("0"));
            int rowCount = Integer.parseInt(Optional.ofNullable(queryValue(exchange, "rowCount")).orElse("64"));
            int startCol = Integer.parseInt(Optional.ofNullable(queryValue(exchange, "startCol")).orElse("0"));
            int colCount = Integer.parseInt(Optional.ofNullable(queryValue(exchange, "colCount")).orElse("256"));
            Map<String, Object> page = masterServer.getAsyncResultPage(jobId, startRow, rowCount, startCol, colCount);
            if (page == null) sendResponse(exchange, 404, Map.of("error", "Job not found"));
            else sendResponse(exchange, 200, page);
        } catch (NumberFormatException e) {
            sendResponse(exchange, 400, Map.of("error", "Invalid startRow or rowCount"));
        } catch (IllegalArgumentException e) {
            sendResponse(exchange, 400, Map.of("error", e.getMessage() != null ? e.getMessage() : "Invalid result page request"));
        }
    }

    private String queryValue(HttpExchange exchange, String key) {
        String query = exchange.getRequestURI().getRawQuery();
        if (query == null) return null;
        for (String part : query.split("&")) {
            int equals = part.indexOf('=');
            if (equals > 0 && key.equals(part.substring(0, equals)))
                return java.net.URLDecoder.decode(part.substring(equals + 1), StandardCharsets.UTF_8);
        }
        return null;
    }

    public void stop() {
        if (server != null) {
            server.stop(1);
            executor.shutdownNow();
            System.out.println("[MasterHttpServer] Da dung HTTP Server an toan.");
        }
    }

    private void handleCluster(HttpExchange exchange) throws IOException {
        if (handleCors(exchange)) return;
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) { sendResponse(exchange, 405, Map.of("error", "Method Not Allowed")); return; }
        Map<String, Object> snapshot = masterServer.getClusterSnapshot();
        snapshot.put("httpPort", port);
        sendResponse(exchange, 200, snapshot);
    }

    private void handleStatus(HttpExchange exchange) throws IOException {
        if (handleCors(exchange)) return;
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) { sendResponse(exchange, 405, Map.of("error", "Method Not Allowed")); return; }
        Map<String, Object> snapshot = masterServer.getClusterSnapshot();
        snapshot.remove("workers"); snapshot.remove("machines"); snapshot.put("httpPort", port);
        sendResponse(exchange, 200, snapshot);
    }

    private void handleWorkers(HttpExchange exchange) throws IOException {
        if (handleCors(exchange)) return;
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) { sendResponse(exchange, 405, Map.of("error", "Method Not Allowed")); return; }
        sendResponse(exchange, 200, masterServer.getClusterSnapshot().get("workers"));
    }
    private void handleToggleWorker(HttpExchange exchange) throws IOException {
        if (handleCors(exchange)) return;
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendResponse(exchange, 405, Map.of("error", "Method Not Allowed"));
            return;
        }

        Map<String, Object> body = parseBody(exchange);
        String workerId = (String) body.get("workerId");
        if (workerId == null || workerId.isBlank()) {
            sendResponse(exchange, 400, Map.of("error", "workerId is required"));
            return;
        }

        boolean success = masterServer.toggleWorkerState(workerId);
        WorkerInfo w = masterServer.getRegistry().getWorker(workerId);
        sendResponse(exchange, 200, Map.of(
                "success", success,
                "workerId", workerId,
                "paused", w != null && w.paused
        ));
    }

    private void handleRenameWorker(HttpExchange exchange) throws IOException {
        if (handleCors(exchange)) return;
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendResponse(exchange, 405, Map.of("error", "Method Not Allowed"));
            return;
        }

        Map<String, Object> body = parseBody(exchange);
        Object workerIdValue = body.get("workerId");
        Object displayNameValue = body.get("displayName");
        if (!(workerIdValue instanceof String workerId) || workerId.isBlank()) {
            sendResponse(exchange, 400, Map.of("error", "workerId is required"));
            return;
        }
        if (!(displayNameValue instanceof String rawName)) {
            sendResponse(exchange, 400, Map.of("error", "displayName is required"));
            return;
        }
        String displayName = rawName.strip();
        if (displayName.isEmpty() || displayName.length() > 64 || displayName.chars().anyMatch(Character::isISOControl)) {
            sendResponse(exchange, 400, Map.of("error", "displayName must contain 1-64 visible characters"));
            return;
        }
        try {
            if (!masterServer.renameWorker(workerId, displayName)) {
                sendResponse(exchange, 404, Map.of("error", "Worker not found: " + workerId));
                return;
            }
            sendResponse(exchange, 200, Map.of("success", true, "workerId", workerId, "displayName", displayName));
        } catch (IllegalArgumentException e) {
            sendResponse(exchange, 400, Map.of("error", e.getMessage() == null ? "Invalid displayName" : e.getMessage()));
        }
    }

    private void handleWorkersState(HttpExchange exchange) throws IOException {
        if (handleCors(exchange)) return;
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendResponse(exchange, 405, Map.of("error", "Method Not Allowed"));
            return;
        }
        try {
            Map<String, Object> body = parseBody(exchange);
            Object actionObj = body.get("action");
            if (!(actionObj instanceof String action) || action.isBlank()) {
                sendResponse(exchange, 400, Map.of("error", "action is required"));
                return;
            }
            List<String> workerIds = null;
            Object rawIds = body.get("workerIds");
            if (rawIds != null) {
                if (!(rawIds instanceof Collection<?> col)) {
                    sendResponse(exchange, 400, Map.of("error", "workerIds must be an array of strings"));
                    return;
                }
                workerIds = new ArrayList<>();
                for (Object item : col) {
                    if (!(item instanceof String s)) {
                        sendResponse(exchange, 400, Map.of("error", "workerIds must contain strings only"));
                        return;
                    }
                    workerIds.add(s);
                }
            }
            Object machineObj = body.get("machineId");
            if (machineObj != null && !(machineObj instanceof String)) {
                sendResponse(exchange, 400, Map.of("error", "machineId must be a string"));
                return;
            }
            String machineId = (String) machineObj;
            sendResponse(exchange, 200, masterServer.setWorkersState(action, workerIds, machineId));
        } catch (IllegalArgumentException e) {
            sendResponse(exchange, 400, Map.of("error", e.getMessage() == null ? "Invalid request" : e.getMessage()));
        } catch (Exception e) {
            sendResponse(exchange, 500, Map.of("error", "Failed to update worker states: " + e.getMessage()));
        }
    }

    private void handleLocalWorkers(HttpExchange exchange) throws IOException {
        if (handleCors(exchange)) return;
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendResponse(exchange, 405, Map.of("error", "Method Not Allowed"));
            return;
        }
        sendResponse(exchange, 200, masterServer.getLocalWorkerManager().getStatusSnapshot());
    }

    private void handleLocalWorkersStart(HttpExchange exchange) throws IOException {
        if (handleCors(exchange)) return;
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendResponse(exchange, 405, Map.of("error", "Method Not Allowed"));
            return;
        }
        try {
            Map<String, Object> body = parseBody(exchange);
            Object countObj = body.get("count");
            if (!(countObj instanceof Number countNum)) {
                sendResponse(exchange, 400, Map.of("error", "count is required (1..32)"));
                return;
            }
            Integer startPort = optionalInt(body, "startPort");
            Integer capacity = optionalInt(body, "capacity");
            String machineId = optionalString(body, "machineId");
            String machineName = optionalString(body, "machineName");
            String displayNamePrefix = optionalString(body, "displayNamePrefix");
            boolean startPaused = Boolean.TRUE.equals(body.get("startPaused"));

            LocalWorkerManager.StartRequest req = new LocalWorkerManager.StartRequest(
                    countNum.intValue(), startPort, machineId, machineName, capacity, displayNamePrefix, startPaused);
            sendResponse(exchange, 200, masterServer.getLocalWorkerManager().startBatch(req));
        } catch (LocalWorkerManager.MasterNotRunningException e) {
            sendResponse(exchange, 409, Map.of("error", e.getMessage()));
        } catch (IllegalArgumentException e) {
            sendResponse(exchange, 400, Map.of("error", e.getMessage() == null ? "Invalid start request" : e.getMessage()));
        } catch (Exception e) {
            sendResponse(exchange, 500, Map.of("error", e.getMessage() == null ? "Failed to start local workers" : e.getMessage()));
        }
    }

    private void handleLocalWorkersStop(HttpExchange exchange) throws IOException {
        if (handleCors(exchange)) return;
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendResponse(exchange, 405, Map.of("error", "Method Not Allowed"));
            return;
        }
        try {
            Map<String, Object> body = parseBody(exchange);
            String batchId = optionalString(body, "batchId");
            boolean all = Boolean.TRUE.equals(body.get("all"));
            sendResponse(exchange, 200, masterServer.getLocalWorkerManager().stopBatch(batchId, all));
        } catch (NoSuchElementException e) {
            sendResponse(exchange, 404, Map.of("error", e.getMessage()));
        } catch (IllegalArgumentException e) {
            sendResponse(exchange, 400, Map.of("error", e.getMessage() == null ? "Invalid stop request" : e.getMessage()));
        } catch (Exception e) {
            sendResponse(exchange, 500, Map.of("error", e.getMessage() == null ? "Failed to stop local workers" : e.getMessage()));
        }
    }

    private static Integer optionalInt(Map<String, Object> body, String key) {
        Object value = body.get(key);
        if (value == null) return null;
        if (!(value instanceof Number n)) throw new IllegalArgumentException(key + " must be a number");
        return n.intValue();
    }

    private static String optionalString(Map<String, Object> body, String key) {
        Object value = body.get(key);
        if (value == null) return null;
        if (!(value instanceof String s)) throw new IllegalArgumentException(key + " must be a string");
        return s;
    }

    private static List<Integer> optionalPortList(Map<String, Object> body, String key) {
        Object value = body.get(key);
        if (value == null) return List.of();
        if (!(value instanceof Collection<?> col)) {
            throw new IllegalArgumentException(key + " must be an array of port numbers");
        }
        List<Integer> ports = new ArrayList<>();
        for (Object item : col) {
            if (!(item instanceof Number n)) {
                throw new IllegalArgumentException(key + " must contain integers only");
            }
            int p = n.intValue();
            if (p < 1 || p > 65535) {
                throw new IllegalArgumentException("Port out of range: " + p);
            }
            ports.add(p);
        }
        return ports;
    }

    private void handleNetworkInfo(HttpExchange exchange) throws IOException {
        if (handleCors(exchange)) return;
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendResponse(exchange, 405, Map.of("error", "Method Not Allowed"));
            return;
        }
        sendResponse(exchange, 200, masterServer.getClusterLinkService().getNetworkInfo(port));
    }

    private void handleWorkersRetarget(HttpExchange exchange) throws IOException {
        if (handleCors(exchange)) return;
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendResponse(exchange, 405, Map.of("error", "Method Not Allowed"));
            return;
        }
        try {
            Map<String, Object> body = parseBody(exchange);
            String masterHost = optionalString(body, "masterHost");
            Integer masterPort = optionalInt(body, "masterPort");
            String workerHost = optionalString(body, "workerHost");
            boolean toLocal = Boolean.TRUE.equals(body.get("toLocal"));
            List<Integer> ports = optionalPortList(body, "ports");
            sendResponse(exchange, 200, masterServer.getClusterLinkService()
                    .retargetLocalWorkers(masterHost, masterPort, workerHost, ports, toLocal));
        } catch (LocalWorkerManager.MasterNotRunningException e) {
            sendResponse(exchange, 409, Map.of("error", e.getMessage()));
        } catch (IllegalArgumentException e) {
            sendResponse(exchange, 400, Map.of("error", e.getMessage() == null ? "Invalid retarget request" : e.getMessage()));
        } catch (IllegalStateException e) {
            sendResponse(exchange, 502, Map.of("error", e.getMessage() == null ? "Cannot reach target Master" : e.getMessage()));
        } catch (Exception e) {
            sendResponse(exchange, 500, Map.of("error", "Failed to retarget local workers: " + e.getMessage()));
        }
    }

    private void handlePeerConnect(HttpExchange exchange) throws IOException {
        if (handleCors(exchange)) return;
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendResponse(exchange, 405, Map.of("error", "Method Not Allowed"));
            return;
        }
        try {
            Map<String, Object> body = parseBody(exchange);
            String peerHost = optionalString(body, "peerHost");
            Integer peerHttpPort = optionalInt(body, "peerHttpPort");
            String masterHost = optionalString(body, "masterHost");
            Integer waitTimeoutMs = optionalInt(body, "waitTimeoutMs");
            List<Integer> peerWorkerPorts = optionalPortList(body, "peerWorkerPorts");
            sendResponse(exchange, 200, masterServer.getClusterLinkService()
                    .connectPeerWorkers(peerHost, peerHttpPort, masterHost, peerWorkerPorts, waitTimeoutMs));
        } catch (LocalWorkerManager.MasterNotRunningException e) {
            sendResponse(exchange, 409, Map.of("error", e.getMessage()));
        } catch (IllegalArgumentException e) {
            sendResponse(exchange, 400, Map.of("error", e.getMessage() == null ? "Invalid peer connect request" : e.getMessage()));
        } catch (Exception e) {
            sendResponse(exchange, 500, Map.of("error", "Failed to connect peer workers: " + e.getMessage()));
        }
    }

    private void handlePolicy(HttpExchange exchange) throws IOException {
        if (handleCors(exchange)) return;
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendResponse(exchange, 405, Map.of("error", "Method Not Allowed"));
            return;
        }

        Map<String, Object> body = parseBody(exchange);
        String policyStr = (String) body.get("policy");
        try {
            LoadBalancingPolicy policy = LoadBalancingPolicy.valueOf(policyStr);
            masterServer.getScheduler().setPolicy(policy);
            sendResponse(exchange, 200, Map.of("success", true, "policy", policy.name()));
        } catch (Exception e) {
            sendResponse(exchange, 400, Map.of("error", "Invalid policy: " + policyStr));
        }
    }

    @SuppressWarnings("unchecked")
    private void handleCompute(HttpExchange exchange) throws IOException {
        if (handleCors(exchange)) return;
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendResponse(exchange, 405, Map.of("error", "Method Not Allowed"));
            return;
        }

        try {
            Map<String, Object> body = parseBody(exchange);
            if (Boolean.TRUE.equals(body.get("isLargeScale"))) {
                sendResponse(exchange, 410, Map.of(
                        "error", "API tính toán ước lượng đã bị loại bỏ. Hãy dùng /api/compute/async để chạy phép tính phân tán thật.",
                        "code", "LEGACY_ESTIMATE_REMOVED",
                        "use", "/api/compute/async"));
                return;
            }
            String op = ((String) body.getOrDefault("operation", "+")).trim();
            List<List<Number>> rawA = (List<List<Number>>) body.get("matrixA");
            List<List<Number>> rawB = (List<List<Number>>) body.get("matrixB");
            boolean compare = Boolean.TRUE.equals(body.get("compareSequential"));
            Number scalarNum = (Number) body.get("scalar");
            double scalar = scalarNum != null ? scalarNum.doubleValue() : 2.0;
            if (!Double.isFinite(scalar)) throw new IllegalArgumentException("Hệ số phải là số hữu hạn.");

            if (rawA == null || rawA.isEmpty()) {
                sendResponse(exchange, 400, Map.of("error", "matrixA must not be empty"));
                return;
            }

            Matrix A = toMatrix(rawA);
            Matrix B = (rawB != null && !rawB.isEmpty()) ? toMatrix(rawB) : null;

            boolean isUnary = "T".equalsIgnoreCase(op) || "transpose".equalsIgnoreCase(op)
                    || "inv".equalsIgnoreCase(op) || "inverse".equalsIgnoreCase(op)
                    || "det".equalsIgnoreCase(op) || "determinant".equalsIgnoreCase(op)
                    || "rank".equalsIgnoreCase(op)
                    || "scalar".equalsIgnoreCase(op) || "*s".equalsIgnoreCase(op) || "k*A".equalsIgnoreCase(op);

            if (!isUnary) {
                if (B == null) {
                    sendResponse(exchange, 400, Map.of("error", "matrixB must not be empty for binary operations"));
                    return;
                }
                // Check dimensions for binary
                if ("+".equals(op) || "-".equals(op) || "%".equals(op)) {
                    if (A.getRows() != B.getRows() || A.getCols() != B.getCols()) {
                        sendResponse(exchange, 400, Map.of("error", String.format(
                                "Kích thước không hợp lệ cho phép tính '%s': A là [%d x %d], B là [%d x %d]",
                                op, A.getRows(), A.getCols(), B.getRows(), B.getCols())));
                        return;
                    }
                } else if ("*".equalsIgnoreCase(op) || "x".equalsIgnoreCase(op)) {
                    if (A.getCols() != B.getRows()) {
                        sendResponse(exchange, 400, Map.of("error", String.format(
                                "Kích thước không hợp lệ cho phép Nhân (x): Số cột của A (%d) phải bằng số dòng của B (%d)",
                                A.getCols(), B.getRows())));
                        return;
                    }
                    if (A.getRows() > 5000 || B.getCols() > 5000 || (long) A.getRows() * B.getCols() > 25_000_000L) {
                        sendResponse(exchange, 400, Map.of("error", "Ma trận kết quả hỗ trợ tối đa 5000 × 5000 (25.000.000 phần tử).")); return;
                    }
                } else {
                    sendResponse(exchange, 400, Map.of("error", "Unsupported operation: " + op));
                    return;
                }
            } else {
                // Check dimensions for unary square operations
                if ("inv".equalsIgnoreCase(op) || "inverse".equalsIgnoreCase(op)
                        || "det".equalsIgnoreCase(op) || "determinant".equalsIgnoreCase(op)) {
                    if (A.getRows() != A.getCols()) {
                        sendResponse(exchange, 400, Map.of("error", String.format(
                                "Phép toán '%s' yêu cầu ma trận vuông: A là [%d x %d]",
                                op, A.getRows(), A.getCols())));
                        return;
                    }
                }
            }

            // 1. Tinh toan phan tan
            long distStart = System.nanoTime();
            Matrix distMatrix = null;
            Double distScalar = null;
            boolean isScalarResult = false;

            if ("+".equals(op)) {
                distMatrix = masterServer.runMatrixAddOrSub(A, B, true);
            } else if ("-".equals(op)) {
                distMatrix = masterServer.runMatrixAddOrSub(A, B, false);
            } else if ("%".equals(op)) {
                distMatrix = masterServer.runMatrixModulo(A, B);
            } else if ("*".equalsIgnoreCase(op) || "x".equalsIgnoreCase(op)) {
                distMatrix = masterServer.runMatrixMultiplication(A, B);
            } else if ("scalar".equalsIgnoreCase(op) || "*s".equalsIgnoreCase(op) || "k*A".equalsIgnoreCase(op)) {
                distMatrix = masterServer.runMatrixScalarMultiplication(A, scalar);
            } else if ("T".equalsIgnoreCase(op) || "transpose".equalsIgnoreCase(op)) {
                distMatrix = masterServer.runMatrixTranspose(A);
            } else if ("inv".equalsIgnoreCase(op) || "inverse".equalsIgnoreCase(op)) {
                distMatrix = masterServer.runMatrixInverse(A);
            } else if ("det".equalsIgnoreCase(op) || "determinant".equalsIgnoreCase(op)) {
                distScalar = masterServer.runMatrixDeterminant(A);
                isScalarResult = true;
            } else if ("rank".equalsIgnoreCase(op)) {
                Integer r = masterServer.runMatrixRank(A);
                distScalar = r != null ? r.doubleValue() : null;
                isScalarResult = true;
            } else {
                sendResponse(exchange, 400, Map.of("error", "Unsupported operation: " + op));
                return;
            }
            double distTimeMs = (System.nanoTime() - distStart) / 1_000_000.0;

            if (!isScalarResult && distMatrix == null) {
                sendResponse(exchange, 500, Map.of("error", "Distributed computation failed or timed out."));
                return;
            }
            if (isScalarResult && distScalar == null) {
                sendResponse(exchange, 500, Map.of("error", "Distributed computation failed or timed out."));
                return;
            }

            // 2. Tinh toan tuan tu (neu co yeu cau so sanh)
            Double seqTimeMs = null;
            Double speedup = null;
            if (compare) {
                long seqStart = System.nanoTime();
                if ("+".equals(op)) {
                    MatrixOperations.add(A, B);
                } else if ("-".equals(op)) {
                    MatrixOperations.subtract(A, B);
                } else if ("%".equals(op)) {
                    MatrixOperations.modulo(A, B);
                } else if ("*".equalsIgnoreCase(op) || "x".equalsIgnoreCase(op)) {
                    MatrixOperations.multiply(A, B);
                } else if ("scalar".equalsIgnoreCase(op) || "*s".equalsIgnoreCase(op) || "k*A".equalsIgnoreCase(op)) {
                    MatrixOperations.multiplyScalar(A, scalar);
                } else if ("T".equalsIgnoreCase(op) || "transpose".equalsIgnoreCase(op)) {
                    MatrixOperations.transpose(A);
                } else if ("inv".equalsIgnoreCase(op) || "inverse".equalsIgnoreCase(op)) {
                    MatrixOperations.inverse(A);
                } else if ("det".equalsIgnoreCase(op) || "determinant".equalsIgnoreCase(op)) {
                    MatrixOperations.determinant(A);
                } else if ("rank".equalsIgnoreCase(op)) {
                    MatrixOperations.rank(A);
                }
                seqTimeMs = (System.nanoTime() - seqStart) / 1_000_000.0;
                speedup = (seqTimeMs > 0 && distTimeMs > 0) ? (seqTimeMs / distTimeMs) : 1.0;
            }

            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("success", true);
            resp.put("operation", op);
            resp.put("isScalar", isScalarResult);
            if (isScalarResult) {
                resp.put("resultScalar", distScalar);
                resp.put("rows", A.getRows());
                resp.put("cols", A.getCols());
            } else {
                resp.put("rows", distMatrix.getRows());
                resp.put("cols", distMatrix.getCols());
                resp.put("result", distMatrix.getData());
            }
            resp.put("distributedTimeMs", Math.round(distTimeMs * 100.0) / 100.0);
            resp.put("sequentialTimeMs", seqTimeMs != null ? Math.round(seqTimeMs * 100.0) / 100.0 : null);
            resp.put("speedup", speedup != null ? Math.round(speedup * 1000.0) / 1000.0 : null);
            resp.put("workersOnline", masterServer.getRegistry().getAvailableWorkers().size());
            recordSyncSolveHistory(op, A, B, isScalarResult ? distScalar : null, distTimeMs, seqTimeMs, speedup);

            sendResponse(exchange, 200, resp);

        } catch (IllegalArgumentException e) {
            sendResponse(exchange, 400, Map.of("error", e.getMessage() == null ? "Dữ liệu yêu cầu không hợp lệ." : e.getMessage()));
        } catch (Exception e) {
            sendResponse(exchange, 500, Map.of("error", "Error executing computation: " + e.getMessage()));
        }
    }

    @SuppressWarnings("unchecked")
    public static double generateCellValue(String genType, long seed, int row, int col, double min, double max, double constVal) {
        return com.pbl4.algorithm.matrix.MatrixGenerators.generateCellValue(genType, seed, row, col, min, max, constVal);
    }

    private void handleStarter(HttpExchange exchange) throws IOException {
        if (handleCors(exchange)) return;
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendResponse(exchange, 405, Map.of("error", "Method Not Allowed"));
            return;
        }

        Map<String, Object> body = parseBody(exchange);
        String expr1 = (String) body.getOrDefault("expr1", "1+2");
        String expr2 = (String) body.getOrDefault("expr2", "3*2");
        String topOp = (String) body.getOrDefault("topOp", "+");

        Double result = masterServer.runArithmeticStarter(expr1, expr2, topOp);
        if (result == null) {
            sendResponse(exchange, 500, Map.of("error", "Starter arithmetic computation failed"));
            return;
        }

        sendResponse(exchange, 200, Map.of(
                "success", true,
                "expr1", expr1,
                "expr2", expr2,
                "topOp", topOp,
                "result", result
        ));
    }

    @SuppressWarnings("unchecked")
    private void handleComputeAsync(HttpExchange exchange) throws IOException {
        if (handleCors(exchange)) return;
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendResponse(exchange, 405, Map.of("error", "Method Not Allowed"));
            return;
        }

        try {
            Map<String, Object> body = parseBody(exchange);
            String op = ((String) body.getOrDefault("operation", "+")).trim();
            int rowsA = ((Number) body.getOrDefault("rowsA", 3)).intValue();
            int colsA = ((Number) body.getOrDefault("colsA", 3)).intValue();
            int rowsB = ((Number) body.getOrDefault("rowsB", 3)).intValue();
            int colsB = ((Number) body.getOrDefault("colsB", 3)).intValue();
            Number scalarNum = (Number) body.get("scalar");
            double scalar = scalarNum != null ? scalarNum.doubleValue() : 2.0;
            int taskCount = ((Number) body.getOrDefault("taskCount", 0)).intValue();

            Map<String, Object> genA = (Map<String, Object>) body.getOrDefault("genA", Collections.emptyMap());
            Map<String, Object> genB = (Map<String, Object>) body.getOrDefault("genB", Collections.emptyMap());
            boolean compareSequential = Boolean.TRUE.equals(body.getOrDefault("compareSequential", true));
            String idempotencyKey = exchange.getRequestHeaders().getFirst("Idempotency-Key");

            MasterServer.AsyncJobRecord rec = masterServer.submitAsyncMatrixJob(
                    op, rowsA, colsA, rowsB, colsB, genA, genB, scalar, taskCount,
                    com.pbl4.common.util.JsonUtils.getMapper().convertValue(body.get("matrixA"), double[][].class),
                    com.pbl4.common.util.JsonUtils.getMapper().convertValue(body.get("matrixB"), double[][].class),
                    idempotencyKey, compareSequential);

            sendResponse(exchange, 202, Map.of(
                    "success", true,
                    "jobId", rec.jobId,
                    "title", rec.title,
                    "operation", rec.operation,
                    "totalTasks", rec.totalTasks,
                    "status", rec.status.name(),
                    "partitionPlan", rec.partitionPlan != null ? rec.partitionPlan : Map.of(),
                    "message", rec.partitionPlan != null
                            ? ("Bài toán đã được tiếp nhận: " + rec.totalTasks + " tác vụ tối ưu (" + rec.partitionPlan.get("strategy") + ").")
                            : ("Bài toán đã được tiếp nhận: " + rec.totalTasks + " tác vụ, phân phối cho các Worker đã kết nối.")
            ));
        } catch (IllegalArgumentException e) {
            sendResponse(exchange, 400, Map.of("error", e.getMessage() == null ? "Dữ liệu ma trận không hợp lệ." : e.getMessage()));
        } catch (Exception e) {
            sendResponse(exchange, 500, Map.of("error", "Lỗi tiếp nhận bài toán bất đồng bộ: " + e.getMessage()));
        }
    }

    private void handleJobProgress(HttpExchange exchange) throws IOException {
        if (handleCors(exchange)) return;
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendResponse(exchange, 405, Map.of("error", "Method Not Allowed"));
            return;
        }

        String query = exchange.getRequestURI().getQuery();
        String jobId = null;
        if (query != null && query.contains("jobId=")) {
            String[] pairs = query.split("&");
            for (String p : pairs) {
                if (p.startsWith("jobId=")) {
                    jobId = p.substring(6);
                    break;
                }
            }
        }

        if (jobId == null || jobId.isBlank()) {
            sendResponse(exchange, 400, Map.of("error", "jobId is required in query params (?jobId=...)"));
            return;
        }

        Map<String, Object> progress = masterServer.getJobProgress(jobId);
        if (progress == null) {
            sendResponse(exchange, 404, Map.of("error", "Không tìm thấy Job có ID: " + jobId));
            return;
        }

        sendResponse(exchange, 200, progress);
    }

    private void handleJobCancel(HttpExchange exchange) throws IOException {
        if (handleCors(exchange)) return;
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendResponse(exchange, 405, Map.of("error", "Method Not Allowed"));
            return;
        }

        Map<String, Object> body = parseBody(exchange);
        String jobId = (String) body.get("jobId");
        if (jobId == null || jobId.isBlank()) {
            sendResponse(exchange, 400, Map.of("error", "jobId is required"));
            return;
        }

        boolean ok = masterServer.cancelAsyncJob(jobId);
        sendResponse(exchange, 200, Map.of("success", ok, "jobId", jobId, "cancelled", ok));
    }

    private void handleScale50(HttpExchange exchange) throws IOException {
        if (handleCors(exchange)) return;
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendResponse(exchange, 405, Map.of("error", "Method Not Allowed"));
            return;
        }

        sendResponse(exchange, 410, Map.of("error", "Automatic local Worker creation was removed. Start registered laptop Workers with scripts/start-lan-workers.ps1."));
    }
    private void handleFailoverTest(HttpExchange exchange) throws IOException {
        if (handleCors(exchange)) return;
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendResponse(exchange, 405, Map.of("error", "Method Not Allowed"));
            return;
        }

        String victim = masterServer.simulateFailoverWorker();
        if (victim == null) {
            sendResponse(exchange, 400, Map.of("error", "Không có worker khả dụng để ngắt kết nối!"));
            return;
        }
        String victimDisplayName = masterServer.resolveWorkerDisplayName(victim);
        String victimLabel = victimDisplayName.equals(victim)
                ? "[" + victim + "]"
                : victimDisplayName + " [" + victim + "]";

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("success", true);
        resp.put("victimWorkerId", victim);
        resp.put("victimDisplayName", victimDisplayName);
        resp.put("message", "Đã ngắt kết nối Worker " + victimLabel + "! Hàng đợi Master sẽ tự động failover sang Worker rảnh tiếp theo.");
        sendResponse(exchange, 200, resp);
    }

    @SuppressWarnings("unchecked")
    private void handleWorkersLimit(HttpExchange exchange) throws IOException {
        if (handleCors(exchange)) return;
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendResponse(exchange, 405, Map.of("error", "Method Not Allowed"));
            return;
        }

        try {
            Map<String, Object> body = parseBody(exchange);
            Number countNum = (Number) body.get("count");
            int count = countNum != null ? countNum.intValue() : 0;

            List<String> activeIds = masterServer.setActiveWorkerLimit(count);
            List<WorkerInfo> allOnline = masterServer.getRegistry().getAllWorkers().stream()
                    .filter(w -> w.getStatus() != WorkerStatus.OFFLINE)
                    .toList();

            List<Map<String, String>> activeWorkers = activeIds.stream()
                    .map(id -> Map.of("workerId", id, "displayName", masterServer.resolveWorkerDisplayName(id)))
                    .toList();
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("success", true);
            resp.put("requestedCount", count);
            resp.put("activeCount", activeIds.size());
            resp.put("activeWorkerIds", activeIds);
            resp.put("activeWorkers", activeWorkers);
            resp.put("totalOnline", allOnline.size());
            sendResponse(exchange, 200, resp);
        } catch (Exception e) {
            sendResponse(exchange, 500, Map.of("error", "Lỗi cấu hình số lượng worker: " + e.getMessage()));
        }
    }

    @SuppressWarnings("unchecked")
    private void handleBenchmarkRun(HttpExchange exchange) throws IOException {
        if (handleCors(exchange)) return;
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendResponse(exchange, 405, Map.of("error", "Method Not Allowed"));
            return;
        }

        try {
            Map<String, Object> body = parseBody(exchange);
            String problemType = ((String) body.getOrDefault("problemType", "matrix_multiply")).trim().toLowerCase(Locale.ROOT);
            int size = ((Number) body.getOrDefault("size", 100)).intValue();
            int workerCount = ((Number) body.getOrDefault("workerCount", 1)).intValue();
            boolean compareSequential = Boolean.TRUE.equals(body.getOrDefault("compareSequential", true));

            if (size <= 0) {
                sendResponse(exchange, 400, Map.of("error", "Kích thước bài toán (size) phải lớn hơn 0"));
                return;
            }

            List<WorkerInfo> onlineWorkers = masterServer.getRegistry().getAllWorkers().stream()
                    .filter(w -> w.getStatus() != WorkerStatus.OFFLINE)
                    .toList();
            if (onlineWorkers.isEmpty()) {
                sendResponse(exchange, 400, Map.of("error", "Chưa có Worker nào kết nối tới Master. Vui lòng bật ít nhất 1 Worker!"));
                return;
            }

            // Cau hinh so luong Worker duoc phep tham gia
            List<String> activeWorkerIds;
            if (workerCount > 0) {
                activeWorkerIds = masterServer.setActiveWorkerLimit(workerCount);
            } else {
                activeWorkerIds = masterServer.setActiveWorkerLimit(0); // Toan bo worker
            }

            if (activeWorkerIds.isEmpty()) {
                sendResponse(exchange, 400, Map.of("error", "Không có Worker nào sẵn sàng nhận tác vụ!"));
                return;
            }

            Double seqTimeMs = null;
            boolean seqEstimated = false;
            boolean seqCached = false;
            int seqSamples = 0;
            String seqNote = null;
            double distTimeMs;
            boolean computeOk = false;
            String transportMode = "SLICE_PAYLOAD";
            int taskCount = 0;
            Map<String, Object> partitionPlan = null;
            boolean reuseSequential = !Boolean.FALSE.equals(body.get("reuseSequential"))
                    && !Boolean.TRUE.equals(body.get("forceRemeasureSeq"));
            String seqCacheKey = problemType + "|" + size;

            if (problemType.equals("graph_dijkstra")) {
                if (size > 800) {
                    sendResponse(exchange, 400, Map.of("error", "Bài toán đồ thị hỗ trợ tối đa 800 đỉnh để đảm bảo hiệu năng!"));
                    return;
                }
                Graph g = new Graph(size);
                Random rng = new Random(42L);
                for (int i = 0; i < size; i++) {
                    for (int j = 0; j < size; j++) {
                        if (i != j && rng.nextDouble() < 0.35) {
                            double weight = Math.round((1.0 + rng.nextDouble() * 19.0) * 10.0) / 10.0;
                            g.addEdge(i, j, weight);
                        }
                    }
                }

                if (compareSequential) {
                    CachedSeqBaseline cached = reuseSequential ? benchmarkSeqCache.get(seqCacheKey) : null;
                    if (cached != null && System.currentTimeMillis() - cached.storedAtMs() <= BENCH_SEQ_CACHE_TTL_MS) {
                        seqTimeMs = cached.timeMs();
                        seqEstimated = cached.estimated();
                        seqSamples = cached.samples();
                        seqNote = cached.note();
                        seqCached = true;
                    } else {
                        // Warmup pass (full if small, single-source if large) before timing median.
                        double warmMs;
                        if (size <= 200) {
                            long w0 = System.nanoTime();
                            ShortestPathAlgorithms.allPairsDijkstraSequential(g);
                            warmMs = (System.nanoTime() - w0) / 1_000_000.0;
                        } else {
                            ShortestPathAlgorithms.dijkstra(g, 0);
                            warmMs = 500.0;
                        }
                        int rounds = warmMs > 400.0 ? 1 : 3;
                        double[] samples = new double[rounds];
                        for (int i = 0; i < rounds; i++) {
                            long seqStart = System.nanoTime();
                            ShortestPathAlgorithms.allPairsDijkstraSequential(g);
                            samples[i] = (System.nanoTime() - seqStart) / 1_000_000.0;
                        }
                        Arrays.sort(samples);
                        seqTimeMs = samples[rounds / 2];
                        seqSamples = rounds;
                        benchmarkSeqCache.put(seqCacheKey, new CachedSeqBaseline(seqTimeMs, false, seqSamples, null, System.currentTimeMillis()));
                    }
                }

                long distStart = System.nanoTime();
                double[][] res = masterServer.runGraphShortestPath(g);
                distTimeMs = (System.nanoTime() - distStart) / 1_000_000.0;
                computeOk = (res != null);

            } else {
                // Bai toan ma tran (dung MatrixJobPlan de tu dong bat EXACT_GENERATOR_ZERO_COPY cho ma tran >= 256x256)
                if (size > 5000 || (long) size * size > 25_000_000L) {
                    sendResponse(exchange, 400, Map.of("error", "Kích thước ma trận tối đa 5000 × 5000 (25.000.000 phần tử mỗi ma trận)."));
                    return;
                }

                String op = switch (problemType) {
                    case "matrix_multiply" -> "x";
                    case "matrix_add" -> "+";
                    case "matrix_inverse" -> "inv";
                    case "matrix_transpose" -> "t";
                    case "matrix_det" -> "det";
                    case "matrix_rank" -> "rank";
                    default -> null;
                };
                if (op == null) {
                    sendResponse(exchange, 400, Map.of("error", "Loại bài toán không được hỗ trợ: " + problemType));
                    return;
                }

                String genTypeA = (op.equals("inv") || op.equals("det")) ? "diag-dominant-v1" : "random-v1";
                Map<String, Object> genA = Map.of("generator", genTypeA, "seed", 42L, "min", 1.0, "max", 10.0, "val", 0.0);
                Map<String, Object> genB = Map.of("generator", "random-v1", "seed", 99L, "min", 1.0, "max", 10.0, "val", 0.0);
                MatrixJobPlan plan = new MatrixJobPlan(op, size, size, size, size, genA, genB, 2.0, null, null);

                // Do tuan tu co warmup + median truoc khi giao viec cho Worker (khi Worker dang ranh)
                if (compareSequential) {
                    CachedSeqBaseline cached = reuseSequential ? benchmarkSeqCache.get(seqCacheKey) : null;
                    if (cached != null && System.currentTimeMillis() - cached.storedAtMs() <= BENCH_SEQ_CACHE_TTL_MS) {
                        seqTimeMs = cached.timeMs();
                        seqEstimated = cached.estimated();
                        seqSamples = cached.samples();
                        seqNote = cached.note();
                        seqCached = true;
                    } else {
                        Map<String, Object> seqMeta = new LinkedHashMap<>();
                        seqTimeMs = masterServer.measureSequentialBenchmark(plan, seqMeta);
                        seqEstimated = Boolean.TRUE.equals(seqMeta.get("sequentialEstimated"));
                        seqSamples = seqMeta.get("sequentialSamples") instanceof Number n ? n.intValue() : (seqTimeMs != null ? 1 : 0);
                        seqNote = seqMeta.get("sequentialNote") instanceof String s ? s : null;
                        if (seqTimeMs != null) {
                            benchmarkSeqCache.put(seqCacheKey, new CachedSeqBaseline(seqTimeMs, seqEstimated, seqSamples, seqNote, System.currentTimeMillis()));
                        }
                    }
                }

                MasterServer.BenchmarkMatrixOutcome outcome = masterServer.runMatrixPlanBenchmark(plan);
                computeOk = outcome.success();
                distTimeMs = outcome.distributedTimeMs();
                transportMode = outcome.transportMode();
                taskCount = outcome.taskCount();
                partitionPlan = outcome.partitionPlan();
            }

            if (!computeOk) {
                sendResponse(exchange, 500, Map.of("error", "Tính toán phân tán thất bại hoặc bị timeout!"));
                return;
            }

            double speedup = (seqTimeMs != null && seqTimeMs > 0 && distTimeMs > 0) ? (seqTimeMs / distTimeMs) : 1.0;
            int effectiveWorkers = Math.max(1, activeWorkerIds.size());
            double efficiency = (speedup / effectiveWorkers) * 100.0;

            List<Map<String, String>> activeWorkers = activeWorkerIds.stream()
                    .map(id -> Map.of("workerId", id, "displayName", masterServer.resolveWorkerDisplayName(id)))
                    .toList();
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("success", true);
            resp.put("problemType", problemType);
            resp.put("size", size);
            resp.put("workerCount", effectiveWorkers);
            resp.put("activeWorkerIds", activeWorkerIds);
            resp.put("activeWorkers", activeWorkers);
            resp.put("transportMode", transportMode);
            resp.put("taskCount", taskCount);
            if (partitionPlan != null) {
                resp.put("partitionPlan", partitionPlan);
            }
            resp.put("distributedTimeMs", Math.round(distTimeMs * 100.0) / 100.0);
            resp.put("sequentialTimeMs", seqTimeMs != null ? Math.round(seqTimeMs * 100.0) / 100.0 : null);
            resp.put("sequentialEstimated", seqEstimated);
            resp.put("sequentialCached", seqCached);
            resp.put("sequentialSamples", seqSamples);
            if (seqNote != null) {
                resp.put("sequentialNote", seqNote);
            }
            resp.put("speedup", Math.round(speedup * 1000.0) / 1000.0);
            resp.put("efficiency", Math.round(efficiency * 10.0) / 10.0);
            resp.put("timestamp", System.currentTimeMillis());
            recordBenchmarkSolveHistory(problemType, size, effectiveWorkers, activeWorkerIds, distTimeMs, seqTimeMs, speedup, efficiency);

            sendResponse(exchange, 200, resp);

        } catch (IllegalArgumentException e) {
            sendResponse(exchange, 400, Map.of("error", e.getMessage() == null ? "Yêu cầu không hợp lệ" : e.getMessage()));
        } catch (Exception e) {
            sendResponse(exchange, 500, Map.of("error", "Lỗi Benchmark: " + e.getMessage()));
        }
    }

    private Matrix toMatrix(List<List<Number>> raw) {
        if (raw == null || raw.isEmpty()) throw new IllegalArgumentException("Ma trận không được rỗng.");
        int r = raw.size();
        if (raw.get(0) == null || raw.get(0).isEmpty()) throw new IllegalArgumentException("Ma trận phải có ít nhất một cột.");
        int c = raw.get(0).size();
        if (r > 5000 || c > 5000 || (long) r * c > 25_000_000L) throw new IllegalArgumentException("Mỗi ma trận hỗ trợ tối đa 5000 × 5000 (25.000.000 phần tử).");
        Matrix m = new Matrix(r, c);
        for (int i = 0; i < r; i++) {
            if (raw.get(i) == null || raw.get(i).size() != c) throw new IllegalArgumentException("Các dòng ma trận phải có cùng số cột.");
            for (int j = 0; j < c; j++) {
                Number value = raw.get(i).get(j);
                if (value == null || !Double.isFinite(value.doubleValue())) throw new IllegalArgumentException("Phần tử ma trận phải là số hữu hạn.");
                m.set(i, j, value.doubleValue());
            }
        }
        return m;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> parseBody(HttpExchange exchange) throws IOException {
        try (InputStream in = exchange.getRequestBody()) {
            byte[] bytes = in.readNBytes(MAX_HTTP_BODY_BYTES + 1);
            if (bytes.length > MAX_HTTP_BODY_BYTES) throw new IllegalArgumentException("Request vượt quá giới hạn 32 MiB.");
            String text = new String(bytes, StandardCharsets.UTF_8);
            if (text.isBlank()) return Collections.emptyMap();
            return JsonUtils.fromJson(text, Map.class);
        }
    }

    private boolean handleCors(HttpExchange exchange) throws IOException {
        String origin = exchange.getRequestHeaders().getFirst("Origin");
        if (origin != null && !isSameHostOrigin(exchange, origin)) {
            exchange.sendResponseHeaders(403, -1);
            exchange.close();
            return true;
        }
        if (origin != null) {
            exchange.getResponseHeaders().set("Access-Control-Allow-Origin", origin);
            exchange.getResponseHeaders().set("Vary", "Origin");
            exchange.getResponseHeaders().set("Access-Control-Allow-Methods", "GET, POST, OPTIONS");
            exchange.getResponseHeaders().set("Access-Control-Allow-Headers", "Content-Type, Authorization, Idempotency-Key");
        }
        if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
            return true;
        }
        return false;
    }

    private boolean isSameHostOrigin(HttpExchange exchange, String origin) {
        try {
            URI originUri = URI.create(origin);
            String requestHost = exchange.getRequestHeaders().getFirst("Host");
            if (requestHost == null || originUri.getHost() == null || !"http".equalsIgnoreCase(originUri.getScheme())) return false;
            String apiHost = URI.create("http://" + requestHost).getHost();
            return apiHost != null && apiHost.equalsIgnoreCase(originUri.getHost());
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private void handleStorageStatus(HttpExchange exchange) throws IOException {
        if (handleCors(exchange)) return;
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendResponse(exchange, 405, Map.of("error", "Method Not Allowed"));
            return;
        }
        sendResponse(exchange, 200, masterServer.getStorageStatus());
    }

    private void handleStorageHistory(HttpExchange exchange) throws IOException {
        if (handleCors(exchange)) return;
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendResponse(exchange, 405, Map.of("error", "Method Not Allowed"));
            return;
        }
        int limit = 100;
        String limitRaw = queryValue(exchange, "limit");
        if (limitRaw != null && !limitRaw.isBlank()) {
            try {
                limit = Math.max(1, Math.min(1000, Integer.parseInt(limitRaw)));
            } catch (NumberFormatException e) {
                sendResponse(exchange, 400, Map.of("error", "Invalid limit"));
                return;
            }
        }
        String modeFilter = queryValue(exchange, "mode");
        String statusFilter = queryValue(exchange, "status");
        List<Map<String, Object>> history = masterServer.getStateStore()
                .getSolveHistory(limit, modeFilter, statusFilter)
                .stream()
                .map(SolveHistoryEntry::toMap)
                .toList();
        sendResponse(exchange, 200, Map.of(
                "storage", masterServer.getStorageStatus(),
                "count", history.size(),
                "history", history
        ));
    }

    private void handleStorageSqliteDisconnect(HttpExchange exchange) throws IOException {
        if (handleCors(exchange)) return;
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendResponse(exchange, 405, Map.of("error", "Method Not Allowed"));
            return;
        }
        Map<String, Object> body = parseBody(exchange);
        String reason = optionalString(body, "reason");
        sendResponse(exchange, 200, masterServer.getStateStore().disconnectSqlite(reason));
    }

    private void handleStorageSqliteReconnect(HttpExchange exchange) throws IOException {
        if (handleCors(exchange)) return;
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendResponse(exchange, 405, Map.of("error", "Method Not Allowed"));
            return;
        }
        try {
            sendResponse(exchange, 200, masterServer.getStateStore().reconnectSqlite());
        } catch (IllegalStateException e) {
            sendResponse(exchange, 409, Map.of("error", e.getMessage()));
        } catch (IOException e) {
            sendResponse(exchange, 500, Map.of("error", e.getMessage()));
        }
    }

    private void handleStorageSync(HttpExchange exchange) throws IOException {
        if (handleCors(exchange)) return;
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendResponse(exchange, 405, Map.of("error", "Method Not Allowed"));
            return;
        }
        try {
            Map<String, Object> body = parseBody(exchange);
            String peerUrl = optionalString(body, "peerUrl");
            if (peerUrl != null) {
                long afterLine = body.get("afterLine") instanceof Number n ? n.longValue() : 0L;
                Map<String, Object> result = masterServer.getStateStore().pullFromPeer(peerUrl, afterLine);
                masterServer.refreshImportedJobsFromStore();
                sendResponse(exchange, 200, result);
                return;
            }
            sendResponse(exchange, 200, masterServer.getStateStore().syncNow());
        } catch (IllegalArgumentException e) {
            sendResponse(exchange, 400, Map.of("error", e.getMessage()));
        } catch (IOException e) {
            sendResponse(exchange, 500, Map.of("error", e.getMessage()));
        }
    }

    private void handleStorageWalEvents(HttpExchange exchange) throws IOException {
        if (handleCors(exchange)) return;
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendResponse(exchange, 405, Map.of("error", "Method Not Allowed"));
            return;
        }
        long afterLine = 0L;
        int limit = 1000;
        try {
            String afterRaw = queryValue(exchange, "afterLine");
            if (afterRaw != null && !afterRaw.isBlank()) afterLine = Math.max(0L, Long.parseLong(afterRaw));
            String limitRaw = queryValue(exchange, "limit");
            if (limitRaw != null && !limitRaw.isBlank()) limit = Math.max(1, Math.min(5000, Integer.parseInt(limitRaw)));
        } catch (NumberFormatException e) {
            sendResponse(exchange, 400, Map.of("error", "Invalid afterLine or limit"));
            return;
        }
        List<WalEventRecord> records = masterServer.getStateStore().readWalEventsAfter(afterLine, limit);
        List<Object> payloads = records.stream().map(r -> (Object) r.payload()).toList();
        sendResponse(exchange, 200, Map.of(
                "walLineCount", masterServer.getStateStore().getWalStore().getWalLineCount(),
                "afterLine", afterLine,
                "count", payloads.size(),
                "events", payloads
        ));
    }

    @SuppressWarnings("unchecked")
    private void handleStorageWalImport(HttpExchange exchange) throws IOException {
        if (handleCors(exchange)) return;
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendResponse(exchange, 405, Map.of("error", "Method Not Allowed"));
            return;
        }
        try {
            Map<String, Object> body = parseBody(exchange);
            Object rawEvents = body.get("events");
            if (!(rawEvents instanceof List<?>)) {
                sendResponse(exchange, 400, Map.of("error", "events array is required"));
                return;
            }
            List<com.fasterxml.jackson.databind.JsonNode> nodes = JsonUtils.getMapper().convertValue(
                    rawEvents,
                    new com.fasterxml.jackson.core.type.TypeReference<>() {}
            );
            Map<String, Object> result = masterServer.getStateStore().importPeerEvents(nodes);
            masterServer.refreshImportedJobsFromStore();
            sendResponse(exchange, 200, result);
        } catch (IllegalArgumentException e) {
            sendResponse(exchange, 400, Map.of("error", e.getMessage()));
        } catch (IOException e) {
            sendResponse(exchange, 500, Map.of("error", e.getMessage()));
        }
    }

    private void recordSyncSolveHistory(String op, Matrix a, Matrix b, Double scalarResult,
                                        double distTimeMs, Double seqTimeMs, Double speedup) {
        SolveHistoryEntry entry = new SolveHistoryEntry();
        entry.historyId = "sync-" + UUID.randomUUID();
        entry.mode = "SYNC_MATRIX";
        entry.operation = op;
        entry.title = String.format("Tinh toan ma tran [%s]: A [%d x %d]", op, a.getRows(), a.getCols());
        entry.rowsA = a.getRows();
        entry.colsA = a.getCols();
        entry.rowsB = b != null ? b.getRows() : 0;
        entry.colsB = b != null ? b.getCols() : 0;
        entry.status = "COMPLETED";
        entry.workersUsed = masterServer.getRegistry().getAvailableWorkers().size();
        entry.distributedTimeMs = Math.round(distTimeMs * 100.0) / 100.0;
        entry.sequentialTimeMs = seqTimeMs != null ? Math.round(seqTimeMs * 100.0) / 100.0 : null;
        entry.speedup = speedup != null ? Math.round(speedup * 1000.0) / 1000.0 : null;
        entry.scalarResult = scalarResult;
        entry.recordedAt = System.currentTimeMillis();
        masterServer.recordSolveHistory(entry);
    }

    private void recordBenchmarkSolveHistory(String problemType, int size, int workersUsed, List<String> activeWorkerIds,
                                             double distTimeMs, Double seqTimeMs, double speedup, double efficiency) {
        SolveHistoryEntry entry = new SolveHistoryEntry();
        entry.historyId = "bench-" + UUID.randomUUID();
        entry.mode = "BENCHMARK";
        entry.operation = problemType;
        entry.title = String.format("Benchmark [%s]: size=%d (%d workers)", problemType, size, workersUsed);
        entry.rowsA = size;
        entry.colsA = size;
        entry.status = "COMPLETED";
        entry.workersUsed = workersUsed;
        entry.workerIds = activeWorkerIds == null ? List.of() : activeWorkerIds;
        entry.distributedTimeMs = Math.round(distTimeMs * 100.0) / 100.0;
        entry.sequentialTimeMs = seqTimeMs != null ? Math.round(seqTimeMs * 100.0) / 100.0 : null;
        entry.speedup = Math.round(speedup * 1000.0) / 1000.0;
        entry.efficiency = Math.round(efficiency * 10.0) / 10.0;
        entry.recordedAt = System.currentTimeMillis();
        masterServer.recordSolveHistory(entry);
    }

    private void handleClusterJar(HttpExchange exchange) throws IOException {
        if (handleCors(exchange)) return;
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendResponse(exchange, 405, Map.of("error", "Method Not Allowed"));
            return;
        }
        java.nio.file.Path jarPath = com.pbl4.common.util.RuntimeBuild.JAR_PATH;
        if (jarPath == null || !java.nio.file.Files.isRegularFile(jarPath)) {
            java.nio.file.Path fallback = java.nio.file.Path.of("target", "distributed-task-scheduling-1.0.0.jar").toAbsolutePath().normalize();
            if (java.nio.file.Files.isRegularFile(fallback)) {
                jarPath = fallback;
            }
        }
        if (jarPath == null || !java.nio.file.Files.isRegularFile(jarPath)) {
            sendResponse(exchange, 404, Map.of("error", "Packaged Master JAR not found"));
            return;
        }
        long length = java.nio.file.Files.size(jarPath);
        exchange.getResponseHeaders().set("Content-Type", "application/java-archive");
        exchange.getResponseHeaders().set("Content-Disposition", "attachment; filename=\"distributed-task-scheduling-1.0.0.jar\"");
        if (masterServer.getJarSha256() != null) {
            exchange.getResponseHeaders().set("X-Jar-Sha256", masterServer.getJarSha256());
        }
        exchange.sendResponseHeaders(200, length);
        try (InputStream in = java.nio.file.Files.newInputStream(jarPath);
             OutputStream out = exchange.getResponseBody()) {
            in.transferTo(out);
        }
    }

    private void sendResponse(HttpExchange exchange, int status, Object data) throws IOException {
        handleCors(exchange);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=UTF-8");
        String json = JsonUtils.toJson(data);
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
