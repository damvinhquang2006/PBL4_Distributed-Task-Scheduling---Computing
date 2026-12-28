package com.pbl4.master.controller;

import com.pbl4.master.repository.MasterStateStore;
import com.pbl4.master.service.cluster.ClusterLinkService;
import com.pbl4.master.service.cluster.ClusterSnapshot;
import com.pbl4.master.service.cluster.LocalWorkerManager;
import com.pbl4.master.service.cluster.WorkerRegistry;
import com.pbl4.master.service.job.MatrixJobPlan;
import com.pbl4.master.service.scheduler.AdaptivePartitionPlanner;
import com.pbl4.master.service.scheduler.JobDispatcher;
import com.pbl4.master.service.scheduler.TaskScheduler;
import com.pbl4.model.entity.Job;
import com.pbl4.model.entity.Message;
import com.pbl4.model.entity.Task;
import com.pbl4.model.entity.TaskResult;
import com.pbl4.model.entity.WorkerInfo;
import com.pbl4.model.enums.JobStatus;
import com.pbl4.model.enums.MessageType;
import com.pbl4.model.enums.TaskType;
import com.pbl4.model.enums.WorkerStatus;

import com.pbl4.algorithm.graph.Graph;
import com.pbl4.algorithm.matrix.Matrix;
import com.pbl4.common.network.SocketMessenger;
import com.pbl4.master.service.job.ResultAggregator;
import com.pbl4.master.service.job.TaskSplitter;
import com.pbl4.master.repository.DualStateStoreCoordinator;
import com.pbl4.model.entity.SolveHistoryEntry;
import com.pbl4.common.config.StorageMode;
import com.pbl4.common.config.WorkerConfig;
import com.pbl4.worker.runtime.WorkerNode;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

public class MasterServer {
    private final int port;
    private final String bindHost;
    private final Path dataDirectory;
    private final String jarSha256 = com.pbl4.common.util.RuntimeBuild.SHA256;
    private final String session = UUID.randomUUID().toString();
    private final WorkerRegistry registry;
    private final TaskScheduler scheduler;
    private final JobDispatcher dispatcher;
    private final DualStateStoreCoordinator stateStore;
    private final LocalWorkerManager localWorkerManager;
    private final ClusterLinkService clusterLinkService;
    private volatile Path activeWorkersDirectory = com.pbl4.worker.registry.LocalActiveWorkerRegistry.defaultDirectory();
    private final ExecutorService asyncJobExecutor;
    private final ExecutorService workerControlPool;
    private final AtomicBoolean running = new AtomicBoolean();
    private ServerSocket serverSocket;
    private ExecutorService connectionThreadPool;
    private long jobTimeoutMs = 300_000;
    private static final int MAX_STRONG_RESULT_MATRICES = 8;
    private static final long MAX_STRONG_RESULT_BYTES = Math.min(
            256L * 1024L * 1024L,
            Math.max(64L * 1024L * 1024L, Runtime.getRuntime().maxMemory() / 5L));
    private final Object resultCacheLock = new Object();
    private final LinkedHashMap<String, CachedResultMatrix> strongResultCache =
            new LinkedHashMap<>(16, 0.75f, true);
    private long strongResultBytes = 0L;

    private record CachedResultMatrix(AsyncJobRecord record, Matrix matrix, long estimatedBytes) {}

    private static long estimateMatrixBytes(Matrix matrix) {
        if (matrix == null) return 0L;
        return (long) matrix.getRows() * matrix.getCols() * 8L + (long) matrix.getRows() * 16L + 64L;
    }

    private void cacheResultMatrix(AsyncJobRecord rec, Matrix matrix) {
        if (rec == null || matrix == null) return;
        long bytes = estimateMatrixBytes(matrix);
        rec.softResultMatrix = new java.lang.ref.SoftReference<>(matrix);
        synchronized (resultCacheLock) {
            CachedResultMatrix previous = strongResultCache.remove(rec.jobId);
            if (previous != null) {
                strongResultBytes -= previous.estimatedBytes();
            }
            if (bytes <= MAX_STRONG_RESULT_BYTES) {
                rec.resultMatrix = matrix;
                strongResultCache.put(rec.jobId, new CachedResultMatrix(rec, matrix, bytes));
                strongResultBytes += bytes;
                Iterator<Map.Entry<String, CachedResultMatrix>> it = strongResultCache.entrySet().iterator();
                while (it.hasNext()
                        && (strongResultCache.size() > MAX_STRONG_RESULT_MATRICES || strongResultBytes > MAX_STRONG_RESULT_BYTES)) {
                    Map.Entry<String, CachedResultMatrix> eldest = it.next();
                    if (eldest.getKey().equals(rec.jobId)) {
                        continue;
                    }
                    it.remove();
                    strongResultBytes -= eldest.getValue().estimatedBytes();
                    // Demote evicted matrix to SoftReference so GC can reclaim it under memory pressure.
                    eldest.getValue().record().resultMatrix = null;
                }
            } else {
                rec.resultMatrix = null;
            }
        }
    }

    private void clearResultMatrixCache() {
        synchronized (resultCacheLock) {
            for (CachedResultMatrix entry : strongResultCache.values()) {
                entry.record().resultMatrix = null;
            }
            strongResultCache.clear();
            strongResultBytes = 0L;
        }
    }
    public MasterServer(int port) { this(port, "0.0.0.0"); }
    public MasterServer(int port, String bindHost) {
        this(port, bindHost, Path.of(System.getProperty("pbl4.dataDir", "data"), "master-" + port));
    }
    public MasterServer(int port, String bindHost, Path dataDirectory) {
        this(port, bindHost, dataDirectory, null, null);
    }
    public MasterServer(int port, String bindHost, Path dataDirectory, StorageMode storageMode, Path sqlitePath) {
        this.port = port; this.bindHost = bindHost;
        this.dataDirectory = dataDirectory.toAbsolutePath().normalize();
        try {
            StorageMode effectiveMode = storageMode != null
                    ? storageMode
                    : StorageMode.fromConfig(System.getProperty("pbl4.storage.mode", System.getenv("PBL4_STORAGE_MODE")));
            stateStore = new DualStateStoreCoordinator(this.dataDirectory, effectiveMode, sqlitePath);
        } catch (IOException e) { throw new IllegalStateException("Cannot open durable Master state: " + e.getMessage(), e); }
        WorkerRegistry initializedRegistry = null;
        JobDispatcher initializedDispatcher = null;
        ExecutorService initializedAsyncJobExecutor = null;
        ExecutorService initializedControlPool = null;
        try {
            initializedRegistry = new WorkerRegistry();
            initializedRegistry.loadAliases(stateStore.aliases());
            TaskScheduler initializedScheduler = new TaskScheduler(initializedRegistry);
            initializedScheduler.setExpectedJarSha256(jarSha256);
            initializedDispatcher = new JobDispatcher(session, initializedScheduler);
            initializedAsyncJobExecutor = Executors.newCachedThreadPool();
            initializedControlPool = Executors.newFixedThreadPool(8, runnable -> {
                Thread t = new Thread(runnable, "master-worker-control");
                t.setDaemon(true);
                return t;
            });
            registry = initializedRegistry;
            scheduler = initializedScheduler;
            dispatcher = initializedDispatcher;
            asyncJobExecutor = initializedAsyncJobExecutor;
            workerControlPool = initializedControlPool;
            localWorkerManager = new LocalWorkerManager(this, this.dataDirectory.resolve("managed-workers"));
            clusterLinkService = new ClusterLinkService(this);

            dispatcher.setResultCommitter(result -> {
                if (result.isSuccess() && stateStore.hasJob(result.getJobId())) stateStore.recordResult(result.getJobId(), result);
            });
            dispatcher.setAttemptRecorder(new JobDispatcher.AttemptRecorder() {
                @Override public void record(Task task, WorkerInfo worker) throws IOException {
                    record(task, worker, task.attemptId);
                }
                @Override public void record(Task task, WorkerInfo worker, String attemptId) throws IOException {
                    if (stateStore.hasJob(task.getJobId())) stateStore.recordAttempt(task.getJobId(), task.getTaskId(),
                        attemptId, worker.getWorkerId(), worker.sessionId, session, System.currentTimeMillis());
                }
                @Override public void transition(Task task, WorkerInfo worker, String attemptId, String state, String reason) throws IOException {
                    if (stateStore.hasJob(task.getJobId())) stateStore.updateAttemptState(task.getJobId(), task.getTaskId(),
                        attemptId, state, System.currentTimeMillis(), reason);
                }
            });
            restoreAsyncJobs();
            registry.setOnWorkerFailedListener(dispatcher::workerFailed);
        } catch (RuntimeException | Error startupFailure) {
            if (initializedControlPool != null) initializedControlPool.shutdownNow();
            if (initializedAsyncJobExecutor != null) initializedAsyncJobExecutor.shutdownNow();
            if (initializedDispatcher != null) initializedDispatcher.close();
            if (initializedRegistry != null) initializedRegistry.shutdown();
            try { stateStore.close(); }
            catch (IOException closeError) { startupFailure.addSuppressed(closeError); }
            throw startupFailure;
        }
    }

    private void restoreAsyncJobs() {
        long now = System.currentTimeMillis();
        for (MasterStateStore.StoredJob saved : stateStore.jobs()) {
            if (saved.request == null) continue;
            Map<String, Object> request = com.pbl4.common.util.JsonUtils.getMapper().convertValue(saved.request,
                new com.fasterxml.jackson.core.type.TypeReference<>() {});
            String op = String.valueOf(request.getOrDefault("operation", "+"));
            int rowsA = request.get("rowsA") instanceof Number n ? n.intValue() : 0;
            int colsA = request.get("colsA") instanceof Number n ? n.intValue() : 0;
            int rowsB = request.get("rowsB") instanceof Number n ? n.intValue() : 1;
            int colsB = request.get("colsB") instanceof Number n ? n.intValue() : 1;
            long maxCells = Math.max((long) rowsA * colsA, (long) rowsB * colsB);
            String title = "Tinh toan ma tran phan tan [" + op + "]: A [" + rowsA + " x " + colsA + "]";
            AsyncJobRecord rec = new AsyncJobRecord(saved.jobId, title, op, Math.max(1, saved.totalTasks), saved.startedAt, saved.deadlineAt);
            rec.request = request;
            rec.completedTasks = Math.max(saved.completedTaskIds.size(), saved.resultArtifacts.size());
            if (!saved.resultArtifacts.isEmpty()) {
                saved.resultArtifacts.values().forEach(ref -> {
                    if (ref.workerId() != null) rec.workerCompletedTasks.merge(ref.workerId(), 1L, Long::sum);
                });
            } else if (!saved.results.isEmpty()) {
                saved.results.values().forEach(result -> rec.workerCompletedTasks.merge(result.getWorkerId(), 1L, Long::sum));
            }
            if ("COMPLETED".equals(saved.state) && saved.resultSummary != null) {
                rec.status = JobStatus.COMPLETED;
                rec.resultSummary = com.pbl4.common.util.JsonUtils.getMapper().convertValue(saved.resultSummary,
                    new com.fasterxml.jackson.core.type.TypeReference<>() {});
                if (Boolean.TRUE.equals(rec.resultSummary.get("isScalar"))) {
                    rec.result = rec.resultSummary.get("resultScalar");
                } else {
                    rec.result = rec.resultSummary.get("result");
                }
                // Never eagerly load resultMatrix for historical completed jobs on restart;
                // getAsyncResultPage / getJobProgress lazily load from disk via LRU + SoftReference cache.
                stripHeavyRequestData(rec);
                rec.progressPercent = 100;
                rec.completedTasks = rec.totalTasks;
                rec.totalUnits = Math.max(1, rec.totalTasks);
                rec.completedUnits = rec.totalUnits;
                rec.endTime = saved.startedAt + saved.resultSummary.path("distributedTimeMs").asLong();
                rec.durationMs = Math.max(0, rec.endTime - rec.startTime);
            } else if ("FAILED".equals(saved.state) || "CANCELLED".equals(saved.state)) {
                rec.status = "CANCELLED".equals(saved.state) ? JobStatus.CANCELLED : JobStatus.FAILED;
                rec.error = saved.error;
                stripHeavyRequestData(rec);
                rec.totalUnits = Math.max(1, rec.totalTasks);
                rec.completedUnits = Math.min(rec.totalUnits, rec.completedTasks);
                rec.progressPercent = rec.totalUnits == 0 ? 0 : rec.completedUnits * 100.0 / rec.totalUnits;
                rec.endTime = now;
                rec.durationMs = Math.max(0, rec.endTime - rec.startTime);
            } else if (saved.deadlineAt > 0 && saved.deadlineAt <= now) {
                rec.status = JobStatus.FAILED;
                rec.error = "Bài toán đã hết thời hạn khi Master khởi động lại.";
                stripHeavyRequestData(rec);
                rec.totalUnits = Math.max(1, rec.totalTasks);
                rec.completedUnits = Math.min(rec.totalUnits, rec.completedTasks);
                rec.progressPercent = rec.totalUnits == 0 ? 0 : rec.completedUnits * 100.0 / rec.totalUnits;
                rec.endTime = now;
                rec.durationMs = Math.max(0, rec.endTime - rec.startTime);
            } else {
                MatrixJobPlan plan = planFromRequest(request);
                List<Task> tasks = plan.tasks(saved.jobId, Math.max(1, saved.totalTasks));
                rec.totalTasks = tasks.size();
                rec.totalUnits = tasks.stream().mapToLong(t -> Math.max(1, t.workUnits)).sum();
                rec.completedUnits = tasks.stream()
                        .filter(t -> saved.completedTaskIds.contains(t.getTaskId()) || saved.results.containsKey(t.getTaskId()))
                        .mapToLong(t -> Math.max(1, t.workUnits)).sum();
                rec.progressPercent = rec.totalUnits == 0 ? 0 : rec.completedUnits * 100.0 / rec.totalUnits;
                rec.status = JobStatus.RECOVERING;
            }
            asyncJobs.put(saved.jobId, rec);
        }
    }

    @SuppressWarnings("unchecked")
    private MatrixJobPlan planFromRequest(Map<String, Object> request) {
        Map<String, Object> genA = (Map<String, Object>) request.get("genA"), genB = (Map<String, Object>) request.get("genB");
        double[][] inputA = request.get("matrixA") == null ? null : com.pbl4.common.util.JsonUtils.getMapper().convertValue(request.get("matrixA"), double[][].class);
        double[][] inputB = request.get("matrixB") == null ? null : com.pbl4.common.util.JsonUtils.getMapper().convertValue(request.get("matrixB"), double[][].class);
        return new MatrixJobPlan((String) request.get("operation"), ((Number) request.get("rowsA")).intValue(),
            ((Number) request.get("colsA")).intValue(), ((Number) request.getOrDefault("rowsB", 1)).intValue(),
            ((Number) request.getOrDefault("colsB", 1)).intValue(), genA, genB,
            ((Number) request.getOrDefault("scalar", 2.0)).doubleValue(), inputA, inputB);
    }
    public void setJobTimeoutMs(long value) {
        if (value <= 0) throw new IllegalArgumentException("job timeout must be positive"); jobTimeoutMs = value;
    }
    public void setAttemptTimeoutMs(long value) { dispatcher.setAttemptTimeoutMs(value); }
    public void setAttemptHardTimeoutMs(long value) { dispatcher.setAttemptHardTimeoutMs(value); }
    public void setQuarantineRestartAfterMs(long value) { dispatcher.setQuarantineRestartAfterMs(value); }
    public synchronized void start() throws IOException {
        if (running.get()) return;
        serverSocket = new ServerSocket();
        try { serverSocket.bind(new InetSocketAddress(bindHost, port)); }
        catch (IOException | RuntimeException e) { stop(); throw e; }
        connectionThreadPool = Executors.newCachedThreadPool(); running.set(true);
        Thread listener = new Thread(() -> {
            while (running.get()) {
                try { Socket socket = serverSocket.accept(); socket.setSoTimeout(30_000); connectionThreadPool.submit(() -> handle(socket)); }
                catch (IOException | RejectedExecutionException e) { if (running.get()) System.err.println(e.getMessage()); }
            }
        }, "Master-listener"); listener.setDaemon(true); listener.start();
        System.out.println("[Master] Listening " + bindHost + ":" + serverSocket.getLocalPort());
        asyncJobs.values().stream().filter(rec -> rec.status == JobStatus.RUNNING)
            .forEach(rec -> asyncJobExecutor.submit(() -> resumeAsyncMatrixJob(rec)));
    }
    private Message reply(MessageType type, String text) {
        Message result = new Message(type, "MASTER"); result.masterSession = session; result.setContent(text); return result;
    }
    private void handle(Socket socket) {
        try (socket;
             var in = new BufferedInputStream(socket.getInputStream(), 65536);
             var out = new BufferedOutputStream(socket.getOutputStream(), 65536)) {
            Message request = SocketMessenger.receiveMessage(in); if (request == null) return;
            Message response;
            if (request.protocolVersion != Message.CURRENT_VERSION) response = reply(MessageType.REGISTER_REJECTED, "Protocol v4 required; update the JAR on both laptops and restart Master/Workers");
            else switch (request.getType()) {
                case REGISTER_WORKER -> response = register(request);
                case HEARTBEAT -> {
                    boolean known = session.equals(request.masterSession) && registry.heartbeat(request.getSenderId(), request.workerSession, request.metrics);
                    WorkerInfo w = registry.getWorker(request.getSenderId());
                    response = reply(known ? MessageType.HEARTBEAT_ACK : MessageType.REGISTER_REQUIRED,
                        known && w.paused ? "PAUSED" : "READY");
                }
                case TASK_RESULT -> {
                    JobDispatcher.ResultDisposition disposition = dispatcher.result(request.getTaskResult());
                    WorkerInfo w = registry.getWorker(request.getSenderId());
                    if (w != null && Objects.equals(w.sessionId, request.workerSession) && request.metrics != null) w.metrics = request.metrics;
                    response = disposition == JobDispatcher.ResultDisposition.RETRY
                        ? reply(MessageType.RESULT_RETRY, "Master could not persist result; retry")
                        : reply(MessageType.RESULT_ACK, disposition == JobDispatcher.ResultDisposition.COMMITTED ? "Durably committed" : "Stale or duplicate ignored");
                }
                case TASK_PROGRESS -> {
                    if (session.equals(request.masterSession)) {
                        String[] parts = Optional.ofNullable(request.getContent()).orElse("").split("\\|", 3);
                        if (parts.length == 3) try {
                            dispatcher.reportProgress(request.getSenderId(), request.workerSession, request.masterSession,
                                parts[0], Integer.parseInt(parts[1]), Integer.parseInt(parts[2]));
                        } catch (NumberFormatException ignored) { }
                    }
                    response = reply(MessageType.HEARTBEAT_ACK, "Progress received");
                }
                default -> response = reply(MessageType.REGISTER_REJECTED, "Unsupported message");
            }
            SocketMessenger.sendMessage(out, response);
            if (response.getType() == MessageType.REGISTER_ACK) {
                WorkerInfo w = request.getWorkerInfo();
                System.out.printf("[Master] REGISTERED %s | laptop=%s (%s) | %s:%d%n", w.getWorkerId(), w.machineId, w.machineName, w.getHost(), w.getPort());
            }
        } catch (Exception e) { if (running.get()) System.err.println("[Master connection] " + e.getMessage()); }
    }
    private Message register(Message request) {
        try {
            WorkerInfo info = request.getWorkerInfo();
            if (info == null || info.sessionId == null || info.getWorkerId() == null || info.getWorkerId().isBlank()
                || info.getHost() == null || info.getCapacity() < 1 || info.getPort() < 1 || info.getPort() > 65535
                || info.machineId == null || info.machineId.isBlank() || info.machineName == null || info.machineName.isBlank() || info.hostParallelism < 1)
                throw new IllegalArgumentException("Invalid Worker registration");
            if (info.processGroupId == null || info.processGroupId.isBlank()) info.processGroupId = info.machineId;
            if (info.groupParallelism < 1) info.groupParallelism = info.hostParallelism;
            if (info.groupParallelism > info.hostParallelism) throw new IllegalArgumentException("Worker group budget exceeds laptop budget");
            Message ping = new Message(MessageType.PING, "MASTER");
            Message pong = SocketMessenger.sendAndReceive(info.getHost(), info.getPort(), ping, 2000);
            if (pong == null || pong.protocolVersion != Message.CURRENT_VERSION || pong.getType() != MessageType.PONG
                || !Objects.equals(info.sessionId, pong.workerSession)) throw new IOException("Reverse connection/session check failed");
            registry.register(info);
            return reply(MessageType.REGISTER_ACK, registry.getWorker(info.getWorkerId()).paused ? "PAUSED" : "READY");
        } catch (Exception e) { return reply(MessageType.REGISTER_REJECTED, e.getMessage()); }
    }
    public boolean executeJob(Job job, long timeoutMs) { return dispatcher.execute(job, timeoutMs); }

    private int activeMachineCount() {
        int machines = (int) registry.getAvailableWorkers().stream()
                .map(w -> w.machineId == null || w.machineId.isBlank() ? w.getWorkerId() : w.machineId)
                .distinct()
                .count();
        return Math.max(1, machines);
    }

    public AdaptivePartitionPlanner.PartitionDecision planPartitions(String operation, int workUnits, long outputCells,
                                                                     long maxCells, int requestedTaskCount,
                                                                     boolean exactGenerator) {
        int effCap = Math.max(1, scheduler.effectiveCapacity());
        int activeMachines = activeMachineCount();
        int totalOnlineWorkers = (int) registry.getAllWorkers().stream()
                .filter(w -> w.getStatus() != WorkerStatus.OFFLINE)
                .count();
        return AdaptivePartitionPlanner.plan(new AdaptivePartitionPlanner.PlanInput(
                operation, workUnits, outputCells, maxCells, effCap, activeMachines,
                totalOnlineWorkers, requestedTaskCount, exactGenerator));
    }

    private AdaptivePartitionPlanner.PartitionDecision planPartitionsForPlan(MatrixJobPlan plan, int requestedTaskCount) {
        return planPartitions(plan.operation, plan.workUnits(), plan.outputCells(), plan.maxCells(),
                requestedTaskCount, plan.usesExactGenerator);
    }

    private int partitionsForMatrix(String op, int workUnits, long outputCells, long maxCells) {
        return planPartitions(op, workUnits, outputCells, maxCells, 0, false).taskCount();
    }
    private <T> T aggregate(Job job, Supplier<T> calculation) {
        try {
            T value = calculation.get(); job.setStatus(JobStatus.COMPLETED); job.setEndTime(System.currentTimeMillis()); return value;
        } catch (RuntimeException e) { job.setStatus(JobStatus.FAILED); throw e; }
        finally { job.getResults().clear(); }
    }
    // ==========================================
    // CAC HAM XU LY NGHIEP VU CAP CAO (API)
    // ==========================================

    /**
     * Vi du khoi dau: Tinh toan song song bieu thuc (VD: 1+2 va 3*2 -> Tong hop = 9)
     */
    public Double runArithmeticStarter(String expr1, String expr2, String topOp) {
        String jobId = "arithmetic-" + UUID.randomUUID().toString();
        Job job = new Job(jobId, "Bieu thuc song song: (" + expr1 + ") " + topOp + " (" + expr2 + ")", TaskType.ARITHMETIC);
        
        List<Task> tasks = TaskSplitter.splitArithmetic(jobId, expr1, expr2);
        job.setTasks(tasks);

        System.out.printf("%n=== BAT DAU JOB KHOI DAU: (%s) %s (%s) ===%n", expr1, topOp, expr2);
        boolean ok = executeJob(job, jobTimeoutMs);
        if (ok) {
            double res = aggregate(job, () -> ResultAggregator.aggregateArithmetic(job, topOp));
            System.out.printf(">>> KET QUA TONG HOP: %s = %.2f (Thoi gian: %d ms)%n",
                    job.getTitle(), res, job.getDurationMs());
            return res;
        } else {
            System.err.println(">>> THAT BAI KHI THUC THI JOB!");
            return null;
        }
    }

    /**
     * Phep cong hoac tru ma tran phan tan A +/- B
     */
    public Matrix runMatrixAddOrSub(Matrix A, Matrix B, boolean isAdd) {
        TaskType type = isAdd ? TaskType.MATRIX_ADD : TaskType.MATRIX_SUB;
        String op = isAdd ? "+" : "-";
        String opName = isAdd ? "Cong" : "Tru";
        String jobId = "mat-" + (isAdd ? "add" : "sub") + "-" + UUID.randomUUID().toString();

        long cells = (long) A.getRows() * A.getCols();
        int partitionCount = partitionsForMatrix(op, A.getRows(), cells, cells);
        Job job = new Job(jobId, String.format("%s ma tran [%d x %d]", opName, A.getRows(), A.getCols()), type);
        List<Task> tasks = TaskSplitter.splitMatrixAddSub(jobId, A, B, type, partitionCount);
        job.setTasks(tasks);

        System.out.printf("%n=== BAT DAU JOB %s MA TRAN [%d x %d] CHIA THANH %d TASKS ===%n",
                opName.toUpperCase(), A.getRows(), A.getCols(), tasks.size());

        boolean ok = executeJob(job, jobTimeoutMs);
        if (ok) {
            Matrix res = aggregate(job, () -> ResultAggregator.aggregateMatrix(job, A.getRows(), A.getCols()));
            System.out.printf(">>> HOAN THANH %s MA TRAN TRONG %d ms!%n", opName, job.getDurationMs());
            return res;
        }
        return null;
    }

    /**
     * Phep chia lay du (%) 2 ma tran phan tan C = A % B
     */
    public Matrix runMatrixModulo(Matrix A, Matrix B) {
        String jobId = "mat-mod-" + UUID.randomUUID().toString();
        long cells = (long) A.getRows() * A.getCols();
        int partitionCount = partitionsForMatrix("%", A.getRows(), cells, cells);

        Job job = new Job(jobId, String.format("Chia lay du (%%) ma tran [%d x %d]", A.getRows(), A.getCols()), TaskType.MATRIX_MOD);
        List<Task> tasks = TaskSplitter.splitMatrixAddSub(jobId, A, B, TaskType.MATRIX_MOD, partitionCount);
        job.setTasks(tasks);

        System.out.printf("%n=== BAT DAU JOB CHIA LAY DU (%%) MA TRAN [%d x %d] CHIA THANH %d TASKS ===%n",
                A.getRows(), A.getCols(), tasks.size());

        boolean ok = executeJob(job, jobTimeoutMs);
        if (ok) {
            Matrix res = aggregate(job, () -> ResultAggregator.aggregateMatrix(job, A.getRows(), A.getCols()));
            System.out.printf(">>> HOAN THANH CHIA LAY DU (%%) MA TRAN TRONG %d ms!%n", job.getDurationMs());
            return res;
        }
        return null;
    }

    /**
     * Phep nhan 2 ma tran phan tan C = A * B
     */
    public Matrix runMatrixMultiplication(Matrix A, Matrix B) {
        String jobId = "mat-mul-" + UUID.randomUUID().toString();
        long cellsOut = (long) A.getRows() * B.getCols();
        long maxCells = Math.max(cellsOut, Math.max((long) A.getRows() * A.getCols(), (long) B.getRows() * B.getCols()));
        int partitionCount = partitionsForMatrix("x", A.getRows(), cellsOut, maxCells);

        Job job = new Job(jobId, String.format("Nhan ma tran [%d x %d] * [%d x %d]",
                A.getRows(), A.getCols(), B.getRows(), B.getCols()), TaskType.MATRIX_MULTIPLY);
        List<Task> tasks = TaskSplitter.splitMatrixMultiply(jobId, A, B, partitionCount);
        job.setTasks(tasks);

        System.out.printf("%n=== BAT DAU JOB NHAN MA TRAN [%d x %d] * [%d x %d] CHIA THANH %d TASKS ===%n",
                A.getRows(), A.getCols(), B.getRows(), B.getCols(), tasks.size());

        boolean ok = executeJob(job, jobTimeoutMs);
        if (ok) {
            Matrix res = aggregate(job, () -> ResultAggregator.aggregateMatrix(job, A.getRows(), B.getCols()));
            System.out.printf(">>> HOAN THANH NHAN MA TRAN TRONG %d ms!%n", job.getDurationMs());
            return res;
        }
        return null;
    }

    /**
     * Tinh dinh thuc ma tran phan tan bang cach chia cac so hang cofactor.
     */
    public Double runMatrixDeterminant(Matrix A) {
        if (A.getRows() != A.getCols()) {
            throw new IllegalArgumentException("Dinh thuc chi tinh duoc cho ma tran vuong!");
        }

        String jobId = "mat-det-" + UUID.randomUUID().toString();
        long cells = (long) A.getRows() * A.getCols();
        int partitionCount = partitionsForMatrix("det", A.getCols(), 1L, cells);

        Job job = new Job(jobId, String.format("Tinh dinh thuc ma tran [%d x %d]",
                A.getRows(), A.getCols()), TaskType.MATRIX_DETERMINANT);
        List<Task> tasks = TaskSplitter.splitMatrixDeterminant(jobId, A, partitionCount);
        job.setTasks(tasks);

        System.out.printf("%n=== BAT DAU JOB TINH DINH THUC MA TRAN [%d x %d] CHIA THANH %d TASKS ===%n",
                A.getRows(), A.getCols(), tasks.size());

        boolean ok = executeJob(job, jobTimeoutMs);
        if (ok) {
            double determinant = aggregate(job, () -> ResultAggregator.aggregateMatrixDeterminant(job));
            System.out.printf(">>> HOAN THANH TINH DINH THUC TRONG %d ms!%n", job.getDurationMs());
            return determinant;
        }
        return null;
    }

    /**
     * Tinh hang ma tran phan tan bang cach rut gon tung lat cat dong tren Worker.
     */
    public Integer runMatrixRank(Matrix A) {
        String jobId = "mat-rank-" + UUID.randomUUID().toString();
        long cells = (long) A.getRows() * A.getCols();
        int partitionCount = partitionsForMatrix("rank", A.getRows(), 1L, cells);

        Job job = new Job(jobId, String.format("Tinh hang ma tran [%d x %d]",
                A.getRows(), A.getCols()), TaskType.MATRIX_RANK);
        List<Task> tasks = TaskSplitter.splitMatrixRank(jobId, A, partitionCount);
        job.setTasks(tasks);

        System.out.printf("%n=== BAT DAU JOB TINH HANG MA TRAN [%d x %d] CHIA THANH %d TASKS ===%n",
                A.getRows(), A.getCols(), tasks.size());

        boolean ok = executeJob(job, jobTimeoutMs);
        if (ok) {
            int rank = aggregate(job, () -> ResultAggregator.aggregateMatrixRank(job, A.getCols()));
            System.out.printf(">>> HOAN THANH TINH HANG MA TRAN TRONG %d ms!%n", job.getDurationMs());
            return rank;
        }
        return null;
    }

    /**
     * Phep chuyen vi ma tran phan tan A -> A^T
     */
    public Matrix runMatrixTranspose(Matrix A) {
        String jobId = "mat-trans-" + UUID.randomUUID().toString();
        long cells = (long) A.getRows() * A.getCols();
        int partitionCount = partitionsForMatrix("t", A.getRows(), cells, cells);

        Job job = new Job(jobId, String.format("Chuyen vi ma tran [%d x %d] -> [%d x %d]",
                A.getRows(), A.getCols(), A.getCols(), A.getRows()), TaskType.MATRIX_TRANSPOSE);
        List<Task> tasks = TaskSplitter.splitMatrixTranspose(jobId, A, partitionCount);
        job.setTasks(tasks);

        System.out.printf("%n=== BAT DAU JOB CHUYEN VI MA TRAN [%d x %d] CHIA THANH %d TASKS ===%n",
                A.getRows(), A.getCols(), tasks.size());

        boolean ok = executeJob(job, jobTimeoutMs);
        if (ok) {
            Matrix res = aggregate(job, () -> ResultAggregator.aggregateMatrixTranspose(job, A.getRows(), A.getCols()));
            System.out.printf(">>> HOAN THANH CHUYEN VI MA TRAN TRONG %d ms!%n", job.getDurationMs());
            return res;
        }
        return null;
    }

    /**
     * Phep nhan ma tran voi so vo huong phan tan C = A * scalar
     */
    public Matrix runMatrixScalarMultiplication(Matrix A, double scalar) {
        String jobId = "mat-scalar-" + UUID.randomUUID().toString();
        long cells = (long) A.getRows() * A.getCols();
        int partitionCount = partitionsForMatrix("scalar", A.getRows(), cells, cells);

        Job job = new Job(jobId, String.format("Nhan ma tran [%d x %d] voi so vo huong %.2f",
                A.getRows(), A.getCols(), scalar), TaskType.MATRIX_SCALAR_MUL);
        List<Task> tasks = TaskSplitter.splitMatrixScalarMul(jobId, A, scalar, partitionCount);
        job.setTasks(tasks);

        System.out.printf("%n=== BAT DAU JOB NHAN VO HUONG MA TRAN [%d x %d] * %.2f CHIA THANH %d TASKS ===%n",
                A.getRows(), A.getCols(), scalar, tasks.size());

        boolean ok = executeJob(job, jobTimeoutMs);
        if (ok) {
            Matrix res = aggregate(job, () -> ResultAggregator.aggregateMatrix(job, A.getRows(), A.getCols()));
            System.out.printf(">>> HOAN THANH NHAN VO HUONG MA TRAN TRONG %d ms!%n", job.getDurationMs());
            return res;
        }
        return null;
    }

    /**
     * Phep nghich dao ma tran phan tan A^-1
     */
    public Matrix runMatrixInverse(Matrix A) {
        if (A.getRows() != A.getCols()) {
            throw new IllegalArgumentException("Nghich dao chi tinh duoc cho ma tran vuong!");
        }

        String jobId = "mat-inv-" + UUID.randomUUID().toString();
        long cells = (long) A.getRows() * A.getCols();
        int partitionCount = partitionsForMatrix("inv", A.getRows(), cells, cells);

        Job job = new Job(jobId, String.format("Nghich dao ma tran [%d x %d]",
                A.getRows(), A.getCols()), TaskType.MATRIX_INVERSE);
        List<Task> tasks = TaskSplitter.splitMatrixInverse(jobId, A, partitionCount);
        job.setTasks(tasks);

        System.out.printf("%n=== BAT DAU JOB NGHICH DAO MA TRAN [%d x %d] CHIA THANH %d TASKS ===%n",
                A.getRows(), A.getCols(), tasks.size());

        boolean ok = executeJob(job, jobTimeoutMs);
        if (ok) {
            Matrix res = aggregate(job, () -> ResultAggregator.aggregateMatrix(job, A.getRows(), A.getCols()));
            System.out.printf(">>> HOAN THANH NGHICH DAO MA TRAN TRONG %d ms!%n", job.getDurationMs());
            return res;
        }
        return null;
    }

    /**
     * Phep nhan chuoi nhieu ma tran phan tan M1 * M2 * M3 ...
     */
    public Matrix runMatrixChainMultiplication(List<Matrix> matrices) {
        if (matrices == null || matrices.size() < 2) {
            throw new IllegalArgumentException("Can it nhat 2 ma tran de nhan chuoi!");
        }

        System.out.printf("%n=== BAT DAU NHAN CHUOI %d MA TRAN PHAN TAN ===%n", matrices.size());
        long startTotal = System.currentTimeMillis();

        Matrix current = matrices.get(0);
        for (int i = 1; i < matrices.size(); i++) {
            System.out.printf("--- Giai doan %d: Nhan voi ma tran thu %d [%d x %d] ---%n",
                    i, i + 1, matrices.get(i).getRows(), matrices.get(i).getCols());
            current = runMatrixMultiplication(current, matrices.get(i));
            if (current == null) {
                System.err.println("Nhan chuoi ma tran that bai tai buoc " + i);
                return null;
            }
        }

        long totalTime = System.currentTimeMillis() - startTotal;
        System.out.printf(">>> HOAN TAT TOAN BO CHUOI NHAN TRONG %d ms! Kich thuoc cuoi: [%d x %d]%n",
                totalTime, current.getRows(), current.getCols());
        return current;
    }

    /**
     * Tim duong di ngan nhat do thi phan tan (All-Pairs Shortest Path)
     */
    public double[][] runGraphShortestPath(Graph graph) {
        String jobId = "graph-sp-" + UUID.randomUUID().toString();
        long cells = (long) graph.getVertices() * graph.getVertices();
        int partitionCount = partitionsForMatrix("graph", graph.getVertices(), cells, cells);

        Job job = new Job(jobId, String.format("Tim duong di ngan nhat do thi (%d dinh)",
                graph.getVertices()), TaskType.GRAPH_SHORTEST_PATH);
        List<Task> tasks = TaskSplitter.splitGraphShortestPath(jobId, graph, partitionCount);
        job.setTasks(tasks);

        System.out.printf("%n=== BAT DAU TIM DUONG DI NGAN NHAT PHAN TAN (%d DINH) CHIA THANH %d TASKS ===%n",
                graph.getVertices(), tasks.size());

        boolean ok = executeJob(job, jobTimeoutMs);
        if (ok) {
            double[][] dist = aggregate(job, () -> ResultAggregator.aggregateGraphShortestPath(job, graph.getVertices()));
            System.out.printf(">>> HOAN THANH TIM DUONG DI NGAN NHAT TRONG %d ms!%n", job.getDurationMs());
            return dist;
        }
        return null;
    }

    /**
     * Chuyen doi trang thai On/Off cua mot Worker theo chi dinh
     */
    public boolean toggleWorkerState(String workerId) {
        WorkerInfo worker = registry.getWorker(workerId);
        if (worker == null) return false;
        worker.paused = !worker.paused;
        try {
            Message request = Message.setWorkerState(workerId, !worker.paused); request.masterSession = session;
            SocketMessenger.sendAndReceive(worker.getHost(), worker.getPort(), request, 3000);
        } catch (IOException e) { System.err.println("[Master] State saved; heartbeat will synchronize: " + e.getMessage()); }
        return true;
    }

    public boolean renameWorker(String workerId, String displayName) {
        WorkerInfo worker = registry.getWorker(workerId);
        if (worker == null) return false;
        String normalized;
        try {
            normalized = MasterStateStore.validateDisplayName(displayName);
            stateStore.recordWorkerAlias(workerId, normalized);
        } catch (IOException e) {
            throw new IllegalArgumentException("Invalid worker displayName: " + e.getMessage(), e);
        }
        registry.setAlias(workerId, normalized);
        return true;
    }

    public String resolveWorkerDisplayName(String workerId) {
        if (workerId == null || workerId.isBlank()) return workerId;
        WorkerInfo info = registry.getWorker(workerId);
        if (info != null && info.displayName != null && !info.displayName.isBlank()) return info.displayName;
        String alias = registry.getAlias(workerId);
        return (alias != null && !alias.isBlank()) ? alias : workerId;
    }

    public Map<String, Object> setWorkersState(String action, List<String> workerIds, String machineId) {
        String normalizedAction = action == null ? "" : action.trim().toUpperCase(Locale.ROOT);
        if (!Set.of("PAUSE", "RESUME", "PAUSE_OTHERS", "RESUME_ALL").contains(normalizedAction)) {
            throw new IllegalArgumentException("action must be PAUSE, RESUME, PAUSE_OTHERS, or RESUME_ALL");
        }
        boolean hasWorkerIds = workerIds != null && workerIds.stream().anyMatch(id -> id != null && !id.isBlank());
        boolean hasMachineId = machineId != null && !machineId.isBlank();
        if (!"RESUME_ALL".equals(normalizedAction) && !hasWorkerIds && !hasMachineId) {
            throw new IllegalArgumentException("workerIds or machineId is required for action " + normalizedAction);
        }

        Set<String> selectedIds = new LinkedHashSet<>();
        if (workerIds != null) {
            for (String wid : workerIds) {
                if (wid != null && !wid.isBlank()) selectedIds.add(wid.strip());
            }
        }
        if (hasMachineId) {
            String targetMachine = machineId.strip();
            for (WorkerInfo w : registry.getAllWorkers()) {
                if (targetMachine.equals(w.machineId)) selectedIds.add(w.getWorkerId());
            }
        }

        List<WorkerInfo> targets = new ArrayList<>();
        List<String> skippedOfflineIds = new ArrayList<>();
        boolean targetPaused;

        if ("PAUSE".equals(normalizedAction) || "RESUME".equals(normalizedAction)) {
            targetPaused = "PAUSE".equals(normalizedAction);
            for (String wid : selectedIds) {
                WorkerInfo w = registry.getWorker(wid);
                if (w == null) continue;
                if (w.getStatus() == WorkerStatus.OFFLINE) skippedOfflineIds.add(wid);
                else targets.add(w);
            }
        } else if ("PAUSE_OTHERS".equals(normalizedAction)) {
            targetPaused = true;
            for (WorkerInfo w : registry.getAllWorkers().stream().sorted(Comparator.comparing(WorkerInfo::getWorkerId)).toList()) {
                if (!selectedIds.contains(w.getWorkerId())) {
                    if (w.getStatus() == WorkerStatus.OFFLINE) skippedOfflineIds.add(w.getWorkerId());
                    else targets.add(w);
                }
            }
        } else {
            targetPaused = false;
            for (WorkerInfo w : registry.getAllWorkers().stream().sorted(Comparator.comparing(WorkerInfo::getWorkerId)).toList()) {
                if (w.getStatus() == WorkerStatus.OFFLINE) skippedOfflineIds.add(w.getWorkerId());
                else targets.add(w);
            }
        }

        List<String> updatedWorkerIds = new ArrayList<>(targets.size());
        List<Future<?>> futures = new ArrayList<>(targets.size());
        for (WorkerInfo w : targets) {
            w.paused = targetPaused;
            updatedWorkerIds.add(w.getWorkerId());
            futures.add(workerControlPool.submit(() -> {
                try {
                    Message req = Message.setWorkerState(w.getWorkerId(), !targetPaused);
                    req.masterSession = session;
                    SocketMessenger.sendAndReceive(w.getHost(), w.getPort(), req, 1000);
                } catch (IOException e) {
                    System.err.println("[Master] State saved for " + w.getWorkerId() + "; heartbeat will synchronize: " + e.getMessage());
                }
            }));
        }
        for (Future<?> f : futures) {
            try { f.get(); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
            catch (ExecutionException ignored) { }
        }

        int activeCount = 0;
        int pausedCount = 0;
        for (WorkerInfo w : registry.getAllWorkers()) {
            if (w.getStatus() != WorkerStatus.OFFLINE) {
                if (w.paused) pausedCount++;
                else activeCount++;
            }
        }

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("success", true);
        resp.put("action", normalizedAction);
        resp.put("updatedWorkerIds", updatedWorkerIds);
        resp.put("skippedOfflineIds", skippedOfflineIds);
        resp.put("activeCount", activeCount);
        resp.put("pausedCount", pausedCount);
        return resp;
    }

    /**
     * Gioi han so luong Worker duoc phep nhan tac vu (phuc vu Benchmark 1 worker vs nhieu worker).
     * Neu count <= 0 hoac >= so worker online: mo khoa (unpause) toan bo.
     * Neu count > 0: chi mo khoa dung count worker dau tien, tam dung (pause) cac worker con lai.
     */
    public synchronized List<String> setActiveWorkerLimit(int count) {
        List<WorkerInfo> online = registry.getAllWorkers().stream()
                .filter(w -> w.getStatus() != WorkerStatus.OFFLINE)
                .sorted(Comparator.comparing(WorkerInfo::getWorkerId))
                .toList();
        if (online.isEmpty()) return List.of();

        List<String> activeIds = new ArrayList<>();
        boolean unpauseAll = (count <= 0 || count >= online.size());

        for (int i = 0; i < online.size(); i++) {
            WorkerInfo w = online.get(i);
            boolean shouldBePaused = !unpauseAll && (i >= count);
            if (w.paused != shouldBePaused) {
                w.paused = shouldBePaused;
                try {
                    Message request = Message.setWorkerState(w.getWorkerId(), !w.paused);
                    request.masterSession = session;
                    SocketMessenger.sendAndReceive(w.getHost(), w.getPort(), request, 2000);
                } catch (IOException ignored) {}
            }
            if (!w.paused) {
                activeIds.add(w.getWorkerId());
            }
        }
        return activeIds;
    }
    public synchronized void stop() {
        running.set(false);
        clearResultMatrixCache();
        localWorkerManager.close();
        workerControlPool.shutdownNow();
        dispatcher.close(); registry.shutdown();
        asyncJobExecutor.shutdownNow();
        try { stateStore.close(); } catch (IOException e) { System.err.println("[Master] State-store close failed: " + e.getMessage()); }


        if (connectionThreadPool != null) {
            connectionThreadPool.shutdownNow();
        }
        try {
            if (serverSocket != null && !serverSocket.isClosed()) {
                serverSocket.close();
            }
        } catch (IOException ignored) {
        }
        System.out.println("[Master Server] Da dung hoat dong an toan.");
    }

    public Path getDataDirectory() { return dataDirectory; }
    public String getBindHost() { return bindHost; }
    public int getActualPort() { ServerSocket s = serverSocket; return s == null ? port : s.getLocalPort(); }
    public boolean isTcpListening() { ServerSocket s = serverSocket; return running.get() && s != null && !s.isClosed() && s.getLocalPort() > 0; }
    public LocalWorkerManager getLocalWorkerManager() { return localWorkerManager; }
    public ClusterLinkService getClusterLinkService() { return clusterLinkService; }
    public Path getActiveWorkersDirectory() { return activeWorkersDirectory; }
    public void setActiveWorkersDirectory(Path dir) {
        this.activeWorkersDirectory = dir == null
                ? com.pbl4.worker.registry.LocalActiveWorkerRegistry.defaultDirectory()
                : dir.toAbsolutePath().normalize();
    }

    public WorkerRegistry getRegistry() {
        return registry;
    }
    public DualStateStoreCoordinator getStateStore() {
        return stateStore;
    }
    public Map<String, Object> getStorageStatus() {
        return stateStore.getStorageStatus();
    }
    public void recordSolveHistory(SolveHistoryEntry entry) {
        if (entry == null) return;
        if (entry.sourceMaster == null || entry.sourceMaster.isBlank()) {
            try {
                entry.sourceMaster = InetAddress.getLocalHost().getHostName() + ":" + getActualPort();
            } catch (Exception e) {
                entry.sourceMaster = "master-" + port;
            }
        }
        try {
            stateStore.recordSolveHistory(entry);
        } catch (IOException e) {
            System.err.println("[Master] Could not record solve history " + entry.historyId + ": " + e.getMessage());
        }
    }
    public synchronized int refreshImportedJobsFromStore() {
        int added = 0;
        long now = System.currentTimeMillis();
        for (MasterStateStore.StoredJob saved : stateStore.jobs()) {
            if (asyncJobs.containsKey(saved.jobId) || saved.request == null) continue;
            Map<String, Object> request = com.pbl4.common.util.JsonUtils.getMapper().convertValue(saved.request,
                    new com.fasterxml.jackson.core.type.TypeReference<>() {});
            String op = String.valueOf(request.getOrDefault("operation", "+"));
            int rowsA = request.get("rowsA") instanceof Number n ? n.intValue() : 0;
            int colsA = request.get("colsA") instanceof Number n ? n.intValue() : 0;
            String title = "Tinh toan ma tran phan tan [" + op + "]: A [" + rowsA + " x " + colsA + "]";
            AsyncJobRecord rec = new AsyncJobRecord(saved.jobId, title, op, Math.max(1, saved.totalTasks), saved.startedAt, saved.deadlineAt);
            rec.request = request;
            rec.totalUnits = Math.max(1, saved.totalTasks);
            if ("COMPLETED".equals(saved.state) && saved.resultSummary != null) {
                rec.status = JobStatus.COMPLETED;
                rec.resultSummary = com.pbl4.common.util.JsonUtils.getMapper().convertValue(saved.resultSummary,
                        new com.fasterxml.jackson.core.type.TypeReference<>() {});
                rec.progressPercent = 100;
                rec.completedTasks = rec.totalTasks;
                rec.completedUnits = rec.totalUnits;
                rec.endTime = saved.startedAt + saved.resultSummary.path("distributedTimeMs").asLong();
                rec.durationMs = Math.max(0, rec.endTime - rec.startTime);
            } else {
                rec.status = "CANCELLED".equals(saved.state) ? JobStatus.CANCELLED
                        : "FAILED".equals(saved.state) ? JobStatus.FAILED : JobStatus.RUNNING;
                rec.error = saved.error;
                rec.completedTasks = Math.max(saved.completedTaskIds.size(), saved.results.size());
                rec.completedUnits = Math.min(rec.totalUnits, rec.completedTasks);
                rec.progressPercent = rec.totalUnits == 0 ? 0 : rec.completedUnits * 100.0 / rec.totalUnits;
                rec.endTime = now;
                rec.durationMs = Math.max(0, rec.endTime - rec.startTime);
            }
            asyncJobs.put(saved.jobId, rec);
            added++;
        }
        return added;
    }
    public String getJarSha256() { return jarSha256; }
    public Map<String, Object> getClusterSnapshot() {
        return ClusterSnapshot.capture(this, session, serverSocket == null ? port : serverSocket.getLocalPort(), registry, scheduler, dispatcher);
    }

    public TaskScheduler getScheduler() {
        return scheduler;
    }

    public boolean isRunning() {
        return running.get();
    }

    public JobDispatcher getDispatcher() {
        return dispatcher;
    }

    public static class AsyncJobRecord {
        public final String jobId;
        public final String title;
        public final String operation;
        public final long startTime;
        public final long deadlineAt;
        public volatile long endTime;
        public volatile JobStatus status;
        public int totalTasks;
        public volatile int completedTasks;
        public volatile double progressPercent;
        public long totalUnits;
        public volatile long completedUnits;
        public volatile Map<String, Long> workerCompletedTasks = new LinkedHashMap<>();
        public volatile long durationMs;
        public volatile Object result;
        public volatile Matrix resultMatrix;
        public volatile java.lang.ref.SoftReference<Matrix> softResultMatrix;
        public volatile Map<String, Object> resultSummary;

        public Matrix getCachedResultMatrix() {
            Matrix strong = resultMatrix;
            if (strong != null) return strong;
            java.lang.ref.SoftReference<Matrix> ref = softResultMatrix;
            return ref != null ? ref.get() : null;
        }
        public volatile String error;
        public final List<Map<String, Object>> failoverLogs = Collections.synchronizedList(new ArrayList<>());
        public volatile Map<String, String> activeWorkerAssignments = Map.of();
        public volatile Map<String, Object> request = Map.of();
        public volatile Map<String, Object> partitionPlan;

        public AsyncJobRecord(String jobId, String title, String operation, int totalTasks) {
            this(jobId, title, operation, totalTasks, System.currentTimeMillis(), 0);
        }
        public AsyncJobRecord(String jobId, String title, String operation, int totalTasks, long startedAt) {
            this(jobId, title, operation, totalTasks, startedAt, 0);
        }
        public AsyncJobRecord(String jobId, String title, String operation, int totalTasks, long startedAt, long deadlineAt) {
            this.jobId = jobId;
            this.title = title;
            this.operation = operation;
            this.startTime = startedAt;
            this.deadlineAt = deadlineAt;
            this.status = JobStatus.RUNNING;
            this.totalTasks = totalTasks;
            this.completedTasks = 0;
            this.progressPercent = 0.0;
        }
    }

    private final ConcurrentMap<String, AsyncJobRecord> asyncJobs = new ConcurrentHashMap<>();
    public String simulateFailoverWorker() {
        List<WorkerInfo> online = registry.getAvailableWorkers().stream()
                .filter(w -> !w.paused && w.getStatus() == WorkerStatus.ONLINE)
                .toList();
        if (online.isEmpty()) return null;
        WorkerInfo target = online.get(new Random().nextInt(online.size()));
        toggleWorkerState(target.getWorkerId());
        return target.getWorkerId();
    }

    public AsyncJobRecord submitAsyncMatrixJob(String op, int rowsA, int colsA, int rowsB, int colsB,
                                              Map<String, Object> genA, Map<String, Object> genB,
                                              Double scalar, int taskCount) {
        return submitAsyncMatrixJob(op, rowsA, colsA, rowsB, colsB, genA, genB, scalar, taskCount, null, null);
    }

    public AsyncJobRecord submitAsyncMatrixJob(String op, int rowsA, int colsA, int rowsB, int colsB,
                                              Map<String, Object> genA, Map<String, Object> genB,
                                              Double scalar, int taskCount, double[][] inputA, double[][] inputB) {
        return submitAsyncMatrixJob(op, rowsA, colsA, rowsB, colsB, genA, genB, scalar, taskCount, inputA, inputB, null);
    }

    public synchronized AsyncJobRecord submitAsyncMatrixJob(String op, int rowsA, int colsA, int rowsB, int colsB,
                                              Map<String, Object> genA, Map<String, Object> genB,
                                              Double scalar, int taskCount, double[][] inputA, double[][] inputB,
                                              String idempotencyKey) {
        return submitAsyncMatrixJob(op, rowsA, colsA, rowsB, colsB, genA, genB, scalar, taskCount, inputA, inputB, idempotencyKey, false);
    }

    public synchronized AsyncJobRecord submitAsyncMatrixJob(String op, int rowsA, int colsA, int rowsB, int colsB,
                                              Map<String, Object> genA, Map<String, Object> genB,
                                              Double scalar, int taskCount, double[][] inputA, double[][] inputB,
                                              String idempotencyKey, boolean compareSequential) {
        MatrixJobPlan plan = new MatrixJobPlan(op, rowsA, colsA, rowsB, colsB, genA, genB, scalar, inputA, inputB);
        String safeOp = switch (plan.operation) {
            case "+" -> "add";
            case "-" -> "sub";
            case "%" -> "mod";
            case "*" -> "mul";
            case "x", "X" -> "mul";
            default -> plan.operation.replaceAll("[^A-Za-z0-9._-]", "_");
        };
        String jobId = "async-" + safeOp + "-" + UUID.randomUUID();
        String title = String.format("Tinh toan ma tran phan tan [%s]: A [%d x %d]", plan.operation, rowsA, colsA);
        // Partition work with bounded optimal granularity instead of spreading evenly across every logical worker.
        AdaptivePartitionPlanner.PartitionDecision decision = planPartitionsForPlan(plan, taskCount);
        List<Task> tasks = plan.tasks(jobId, decision.taskCount());
        Job job = new Job(jobId, title, tasks.get(0).getTaskType());
        job.setTasks(tasks);
        long startedAt = System.currentTimeMillis();
        long deadlineAt = startedAt + jobTimeoutMs;
        AsyncJobRecord record = new AsyncJobRecord(jobId, title, plan.operation, tasks.size(), startedAt, deadlineAt);
        record.partitionPlan = decision.toMap();
        record.totalUnits = tasks.stream().mapToLong(t -> Math.max(1, t.workUnits)).sum();
        System.out.printf("[Master] Partition plan %s: %d tasks (%s | effCap=%d, machines=%d, onlineWorkers=%d, zeroCopy=%s)%n",
                jobId, tasks.size(), decision.strategy(), decision.effectiveCapacity(),
                decision.activeMachines(), decision.totalOnlineWorkers(), plan.usesExactGenerator);
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("operation", plan.operation); request.put("rowsA", rowsA); request.put("colsA", colsA);
        request.put("rowsB", rowsB); request.put("colsB", colsB); request.put("genA", genA); request.put("genB", genB);
        request.put("scalar", plan.scalar); request.put("taskCount", tasks.size()); request.put("requestedTaskCount", taskCount);
        request.put("compareSequential", compareSequential);
        request.put("matrixA", inputA); request.put("matrixB", inputB);
        String fingerprint = requestFingerprint(request);
        try {
            MasterStateStore.StoredJob previous = stateStore.findIdempotent(idempotencyKey, fingerprint);
            if (previous != null) {
                AsyncJobRecord existing = asyncJobs.get(previous.jobId);
                if (existing != null) return existing;
                throw new IllegalStateException("Idempotent Job exists but is not loaded in this Master session");
            }
        } catch (IOException e) { throw new IllegalArgumentException(e.getMessage(), e); }
        record.request = request;
        try { stateStore.createJob(jobId, request, record.startTime, record.deadlineAt, tasks.size(), idempotencyKey, fingerprint); }
        catch (IOException e) { throw new IllegalStateException("Master cannot durably accept this job: " + e.getMessage(), e); }
        asyncJobs.put(jobId, record);
        asyncJobExecutor.submit(() -> executeAsyncMatrixJob(record, plan, job));
        return record;
    }

    private String requestFingerprint(Object value) {
        try {
            Object canonical = value;
            if (value instanceof Map<?, ?> map) {
                TreeMap<String, Object> sorted = new TreeMap<>();
                map.forEach((key, item) -> sorted.put(String.valueOf(key), canonicalValue(item)));
                sorted.remove("taskCount");
                canonical = sorted;
            }
            byte[] digest = MessageDigest.getInstance("SHA-256")
                .digest(com.pbl4.common.util.JsonUtils.toJson(canonical).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (Exception e) { throw new IllegalStateException("Cannot fingerprint Job input", e); }
    }

    private Object canonicalValue(Object value) {
        if (value instanceof Map<?, ?> map) {
            TreeMap<String, Object> sorted = new TreeMap<>();
            map.forEach((key, item) -> sorted.put(String.valueOf(key), canonicalValue(item)));
            return sorted;
        }
        if (value instanceof List<?> list) return list.stream().map(this::canonicalValue).toList();
        return value;
    }

    private static void stripHeavyRequestData(AsyncJobRecord rec) {
        if (rec == null) return;
        Map<String, Object> req = rec.request;
        if (req == null || req.isEmpty() || (!req.containsKey("matrixA") && !req.containsKey("matrixB"))) {
            return;
        }
        Map<String, Object> compact = new LinkedHashMap<>(req);
        compact.remove("matrixA");
        compact.remove("matrixB");
        rec.request = Collections.unmodifiableMap(compact);
    }

    private Matrix loadAndCacheResultMatrix(AsyncJobRecord rec) {
        try {
            Map<String, TaskResult> loaded = stateStore.loadJobResults(rec.jobId);
            if (loaded.isEmpty()) {
                return null;
            }
            Map<String, Object> req = rec.request;
            String op = String.valueOf(req.getOrDefault("operation", "+")).trim().toLowerCase(Locale.ROOT);
            if ("*".equals(op)) op = "x";
            int rowsA = req.get("rowsA") instanceof Number n ? n.intValue() : 0;
            int colsA = req.get("colsA") instanceof Number n ? n.intValue() : 0;
            int colsB = req.get("colsB") instanceof Number n ? n.intValue() : colsA;
            Job done = new Job(rec.jobId, rec.title, com.pbl4.model.enums.TaskType.MATRIX_ADD);
            loaded.values().forEach(done::addResult);
            Object aggregated = switch (op) {
                case "det" -> ResultAggregator.aggregateMatrixDeterminant(done);
                case "rank" -> ResultAggregator.aggregateMatrixRank(done, colsA);
                case "t" -> ResultAggregator.aggregateMatrixTranspose(done, rowsA, colsA);
                default -> ResultAggregator.aggregateMatrix(done, rowsA, "x".equals(op) ? colsB : colsA);
            };
            done.getResults().clear();
            done.setFinalOutput(null);
            if (aggregated instanceof Matrix m) {
                cacheResultMatrix(rec, m);
                return m;
            }
            return null;
        } catch (IOException e) {
            throw new IllegalStateException("Không thể đọc kết quả ma trận từ đĩa: " + e.getMessage(), e);
        }
    }

    private void resumeAsyncMatrixJob(AsyncJobRecord record) {
        long remainingMs = record.deadlineAt - System.currentTimeMillis();
        if (remainingMs <= 0) {
            record.error = "Bài toán đã hết thời hạn khi Master khởi động lại."; record.status = JobStatus.FAILED;
            stripHeavyRequestData(record);
            persistJobState(record); return;
        }
        try {
            MatrixJobPlan plan = planFromRequest(record.request);
            List<Task> tasks = plan.tasks(record.jobId, Math.max(1, record.totalTasks));
            Job job = new Job(record.jobId, record.title, tasks.get(0).getTaskType()); job.setTasks(tasks);
            Map<String, TaskResult> loaded = stateStore.loadJobResults(record.jobId);
            loaded.values().forEach(job::addResult);
            synchronized (record) { if (record.status == JobStatus.RECOVERING) record.status = JobStatus.RUNNING; }
            executeAsyncMatrixJob(record, plan, job, remainingMs);
        } catch (Exception e) {
            record.error = "Không thể phục hồi bài toán: " + e.getMessage(); record.status = JobStatus.FAILED;
            stripHeavyRequestData(record);
            persistJobState(record);
        }
    }

    private void executeAsyncMatrixJob(AsyncJobRecord rec, MatrixJobPlan plan, Job job) {
        executeAsyncMatrixJob(rec, plan, job, jobTimeoutMs);
    }
    private void executeAsyncMatrixJob(AsyncJobRecord rec, MatrixJobPlan plan, Job job, long timeoutMs) {
        ScheduledExecutorService monitor = Executors.newSingleThreadScheduledExecutor();
        monitor.scheduleAtFixedRate(() -> {
            Map<String, Object> snap = dispatcher.getJobSnapshot(rec.jobId);
            if (snap != null) {
                synchronized (rec) {
                    if (rec.status != JobStatus.RUNNING) return;
                    rec.completedTasks = (int) snap.getOrDefault("completedTasks", 0);
                    rec.progressPercent = (double) snap.getOrDefault("progressPercent", 0.0);
                    rec.completedUnits = ((Number) snap.get("completedUnits")).longValue();
                    @SuppressWarnings("unchecked")
                    Map<String, Long> completed = (Map<String, Long>) snap.get("workerCompletedTasks");
                    rec.workerCompletedTasks = Map.copyOf(completed);
                    @SuppressWarnings("unchecked")
                    Map<String, String> assignments = (Map<String, String>) snap.get("activeAssignments");
                    if (assignments != null) rec.activeWorkerAssignments = new ConcurrentHashMap<>(assignments);
                }
            }
        }, 80, 150, TimeUnit.MILLISECONDS);
        try {
            if (rec.status == JobStatus.FAILED || rec.status == JobStatus.CANCELLED) return;
            if (!dispatcher.execute(job, timeoutMs)) {
                if (rec.status == JobStatus.CANCELLED) return;
                throw new IllegalStateException(job.getFailureReason() != null ? job.getFailureReason()
                    : "Distributed computation failed or timed out. Check Worker logs and connections.");
            }
            Object output = plan.aggregate(job);
            List<String> finishedWorkerIds = job.getResults().values().stream().map(TaskResult::getWorkerId).distinct().sorted().toList();
            Map<String, Long> finishedWorkers = new TreeMap<>();
            job.getResults().values().forEach(r -> finishedWorkers.merge(r.getWorkerId(), 1L, Long::sum));
            List<String> finishedMachineIds = job.getResults().values().stream().map(r -> registry.getWorker(r.getWorkerId()))
                .filter(Objects::nonNull).map(w -> w.machineId).distinct().sorted().toList();
            // Release all intermediate task slices and job output reference immediately after aggregation.
            job.getResults().clear();
            job.setFinalOutput(null);
            for (Task t : job.getTasks()) t.releasePayload();
            rec.activeWorkerAssignments = Map.of();

            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("success", true);
            summary.put("operation", plan.operation);
            summary.put("isScalar", output instanceof Number);
            summary.put("totalChunks", rec.totalTasks);
            summary.put("chunkSize", (int) Math.ceil((double) plan.rowsA / Math.max(1, rec.totalTasks)) + " dong / chunk (toi da)");
            summary.put("transportMode", plan.usesExactGenerator ? "EXACT_GENERATOR_ZERO_COPY" : "SLICE_PAYLOAD");
            if (rec.partitionPlan != null) {
                summary.put("partitionPlan", rec.partitionPlan);
            }
            summary.put("workersOnline", registry.getAvailableWorkers().size());
            summary.put("workerIds", finishedWorkerIds);
            Map<String, String> workerDisplayNames = new LinkedHashMap<>();
            for (String wid : finishedWorkerIds) {
                workerDisplayNames.put(wid, resolveWorkerDisplayName(wid));
            }
            summary.put("workerDisplayNames", workerDisplayNames);
            rec.workerCompletedTasks = Map.copyOf(finishedWorkers);
            summary.put("workerCompletedTasks", finishedWorkers);
            summary.put("machineIds", finishedMachineIds);
            if (output instanceof Matrix matrix) {
                summary.put("rows", matrix.getRows());
                summary.put("cols", matrix.getCols());
                boolean fullResult = (long) matrix.getRows() * matrix.getCols() <= 10_000;
                List<Integer> rows = fullResult ? java.util.stream.IntStream.range(0, matrix.getRows()).boxed().toList() : pickSampleIndices(matrix.getRows());
                List<Integer> cols = fullResult ? java.util.stream.IntStream.range(0, matrix.getCols()).boxed().toList() : pickSampleIndices(matrix.getCols());
                List<List<Double>> grid = new ArrayList<>();
                for (int r : rows) {
                    List<Double> row = new ArrayList<>();
                    for (int c : cols) row.add(matrix.get(r, c));
                    grid.add(row);
                }
                summary.put("isSampled", !fullResult);
                if (fullResult) summary.put("result", grid);
                summary.put("sampleGrid", grid);
                summary.put("rowIndices", rows);
                summary.put("colIndices", cols);
                rec.result = grid;
                cacheResultMatrix(rec, matrix);
            } else {
                summary.put("isSampled", false);
                summary.put("resultScalar", output);
                if (output instanceof Double d) {
                    if (Double.isInfinite(d)) {
                        summary.put("overflow", true);
                        summary.put("note", "Định thức vượt quá giới hạn biểu diễn của số thực 64-bit IEEE 754 (Double.MAX_VALUE ~ 1.8e308).");
                    } else if (Double.isNaN(d)) {
                        summary.put("overflow", true);
                        summary.put("note", "Định thức không xác định (NaN) do bù trừ giữa các giá trị vô cực (+Infinity và -Infinity).");
                    }
                }
                rec.result = output;
            }
            long distElapsedMs = Math.max(1L, System.currentTimeMillis() - rec.startTime);
            summary.put("distributedTimeMs", System.currentTimeMillis() - rec.startTime);
            if (Boolean.TRUE.equals(rec.request.get("compareSequential"))) {
                Double seqTimeMs = measureSequentialBaseline(plan, summary);
                if (seqTimeMs != null) {
                    summary.put("sequentialTimeMs", Math.round(seqTimeMs * 100.0) / 100.0);
                    double speedup = seqTimeMs / (double) distElapsedMs;
                    summary.put("speedup", Math.round(speedup * 1000.0) / 1000.0);
                }
            }
            synchronized (rec) {
                if (rec.status != JobStatus.FAILED) {
                    rec.resultSummary = summary;
                    rec.completedTasks = rec.totalTasks;
                    rec.completedUnits = rec.totalUnits;
                    rec.progressPercent = 100.0;
                    // Publish completion after all result fields are available to the polling client.
                    rec.endTime = System.currentTimeMillis();
                    rec.durationMs = rec.endTime - rec.startTime;
                    stateStore.complete(rec.jobId, summary);
                    rec.status = JobStatus.COMPLETED;
                    recordSolveHistory(buildAsyncHistoryEntry(rec, plan, summary));
                }
            }
        } catch (Exception e) {
            synchronized (rec) {
                if (rec.status == JobStatus.RUNNING) {
                    rec.error = e.getMessage();
                    rec.status = JobStatus.FAILED;
                    rec.endTime = System.currentTimeMillis();
                    rec.durationMs = rec.endTime - rec.startTime;
                    persistJobState(rec);
                    recordSolveHistory(buildAsyncHistoryEntry(rec, plan, null));
                }
            }
        } finally {
            monitor.shutdownNow();
            rec.activeWorkerAssignments = Map.of();
            rec.endTime = System.currentTimeMillis();
            rec.durationMs = rec.endTime - rec.startTime;
            stripHeavyRequestData(rec);
            job.getResults().clear();
            job.setFinalOutput(null);
            for (Task t : job.getTasks()) t.releasePayload();
        }
    }

    public record BenchmarkMatrixOutcome(
            boolean success,
            int taskCount,
            String transportMode,
            Map<String, Object> partitionPlan,
            double distributedTimeMs
    ) {}

    public BenchmarkMatrixOutcome runMatrixPlanBenchmark(MatrixJobPlan plan) {
        String safeOp = switch (plan.operation) {
            case "+" -> "add";
            case "-" -> "sub";
            case "%" -> "mod";
            case "x", "*" -> "mul";
            default -> plan.operation.replaceAll("[^A-Za-z0-9._-]", "_");
        };
        String jobId = "bench-" + safeOp + "-" + UUID.randomUUID();
        AdaptivePartitionPlanner.PartitionDecision decision = planPartitionsForPlan(plan, 0);
        List<Task> tasks = plan.tasks(jobId, decision.taskCount());
        Job job = new Job(jobId, String.format("Benchmark [%s]: %dx%d", plan.operation, plan.rowsA, plan.colsA), tasks.get(0).getTaskType());
        job.setTasks(tasks);
        String transportMode = plan.usesExactGenerator ? "EXACT_GENERATOR_ZERO_COPY" : "SLICE_PAYLOAD";
        long startNs = System.nanoTime();
        boolean ok = false;
        try {
            if (dispatcher.execute(job, jobTimeoutMs)) {
                plan.aggregate(job);
                ok = true;
            }
        } finally {
            job.getResults().clear();
            job.setFinalOutput(null);
            for (Task t : job.getTasks()) t.releasePayload();
        }
        double elapsedMs = (System.nanoTime() - startNs) / 1_000_000.0;
        return new BenchmarkMatrixOutcome(ok, tasks.size(), transportMode, decision.toMap(), elapsedMs);
    }

    public Double measureSequentialBenchmark(MatrixJobPlan plan, Map<String, Object> summary) {
        return measureSequentialBaseline(plan, summary);
    }

    private Double measureSequentialBaseline(MatrixJobPlan plan, Map<String, Object> summary) {
        try {
            long cells = plan.maxCells();
            String op = plan.operation;
            if (cells <= 1_000_000L) {
                Matrix matA = plan.a != null ? plan.a
                        : new Matrix(com.pbl4.algorithm.matrix.MatrixGenerators.generateFull(plan.rowsA, plan.colsA, plan.specA));
                Matrix matB = !plan.binary ? null : (plan.b != null ? plan.b
                        : new Matrix(com.pbl4.algorithm.matrix.MatrixGenerators.generateFull(plan.rowsB, plan.colsB, plan.specB)));
                Runnable work = () -> {
                    switch (op) {
                        case "+" -> com.pbl4.algorithm.matrix.MatrixOperations.add(matA, matB);
                        case "-" -> com.pbl4.algorithm.matrix.MatrixOperations.subtract(matA, matB);
                        case "%" -> com.pbl4.algorithm.matrix.MatrixOperations.modulo(matA, matB);
                        case "x" -> com.pbl4.algorithm.matrix.MatrixOperations.multiply(matA, matB);
                        case "scalar" -> com.pbl4.algorithm.matrix.MatrixOperations.multiplyScalar(matA, plan.scalar);
                        case "t" -> com.pbl4.algorithm.matrix.MatrixOperations.transpose(matA);
                        case "inv" -> com.pbl4.algorithm.matrix.MatrixOperations.inverse(matA);
                        case "det" -> com.pbl4.algorithm.matrix.MatrixOperations.determinant(matA);
                        case "rank" -> com.pbl4.algorithm.matrix.MatrixOperations.rank(matA);
                        default -> throw new IllegalArgumentException("Unsupported op: " + op);
                    }
                };
                if (!Set.of("+", "-", "%", "x", "scalar", "t", "inv", "det", "rank").contains(op)) {
                    return null;
                }
                // Warmup pass to stabilize JIT and CPU frequency before taking median.
                long warmStart = System.nanoTime();
                work.run();
                double warmMs = (System.nanoTime() - warmStart) / 1_000_000.0;
                int rounds = warmMs > 400.0 ? 1 : 3;
                double[] samples = new double[rounds];
                for (int i = 0; i < rounds; i++) {
                    long seqStart = System.nanoTime();
                    work.run();
                    samples[i] = (System.nanoTime() - seqStart) / 1_000_000.0;
                }
                Arrays.sort(samples);
                summary.put("sequentialEstimated", false);
                summary.put("sequentialSamples", rounds);
                return samples[rounds / 2];
            }
            // For matrices > 1M cells up to 50M cells, calibrate sequentially on a representative row slice
            // with warmup + median so timings are stable without stalling for minutes.
            if (Set.of("+", "-", "%", "scalar", "t").contains(op)) {
                int totalRows = plan.rowsA;
                int cols = plan.colsA;
                int sampleRows = Math.max(1, Math.min(totalRows, (int) Math.max(1L, 500_000L / Math.max(1, cols))));
                double[][] aData = plan.a != null ? plan.a.getData()
                        : com.pbl4.algorithm.matrix.MatrixGenerators.generateSlice(0, sampleRows, cols, plan.specA);
                double[][] bData = !plan.binary ? null : (plan.b != null ? plan.b.getData()
                        : com.pbl4.algorithm.matrix.MatrixGenerators.generateSlice(0, sampleRows, cols, plan.specB));
                double[] rowBuf = new double[cols];
                Runnable pass = () -> {
                    for (int r = 0; r < sampleRows; r++) {
                        double[] ra = aData[r];
                        if ("+".equals(op)) {
                            double[] rb = bData[r];
                            for (int c = 0; c < cols; c++) rowBuf[c] = ra[c] + rb[c];
                        } else if ("-".equals(op)) {
                            double[] rb = bData[r];
                            for (int c = 0; c < cols; c++) rowBuf[c] = ra[c] - rb[c];
                        } else if ("%".equals(op)) {
                            double[] rb = bData[r];
                            for (int c = 0; c < cols; c++) rowBuf[c] = rb[c] == 0 ? 0.0 : ra[c] % rb[c];
                        } else if ("scalar".equals(op)) {
                            for (int c = 0; c < cols; c++) rowBuf[c] = ra[c] * plan.scalar;
                        } else {
                            for (int c = 0; c < cols; c++) rowBuf[c] = ra[c];
                        }
                    }
                };
                pass.run();
                double[] samples = new double[3];
                for (int i = 0; i < 3; i++) {
                    long seqStart = System.nanoTime();
                    pass.run();
                    samples[i] = (System.nanoTime() - seqStart) / 1_000_000.0;
                }
                Arrays.sort(samples);
                summary.put("sequentialEstimated", sampleRows < totalRows);
                summary.put("sequentialSamples", 3);
                return samples[1] * ((double) totalRows / sampleRows);
            }
            if ("x".equals(op)) {
                int totalRows = plan.rowsA;
                int inner = plan.colsA;
                int colsB = plan.colsB;
                long opsPerRow = Math.max(1L, (long) inner * colsB);
                // Always multiply against the FULL B matrix so L3 cache-miss behavior matches real sequential execution.
                int sampleRows = (int) Math.max(4L, Math.min(Math.min(totalRows, 32), Math.max(4L, 150_000_000L / opsPerRow)));
                sampleRows = Math.min(totalRows, sampleRows);
                double[][] aData = plan.a != null ? plan.a.getData()
                        : com.pbl4.algorithm.matrix.MatrixGenerators.generateSlice(0, sampleRows, inner, plan.specA);
                double[][] bData = plan.b != null ? plan.b.getData()
                        : com.pbl4.algorithm.matrix.MatrixGenerators.generateFull(plan.rowsB, colsB, plan.specB);
                final int rowsToRun = sampleRows;
                double[][] warmA = Arrays.copyOfRange(aData, 0, Math.min(2, rowsToRun));
                double[][] sampleA = (aData.length == rowsToRun) ? aData : Arrays.copyOfRange(aData, 0, rowsToRun);
                // Warmup against full B using the exact same cache-blocked kernel as Workers.
                com.pbl4.algorithm.matrix.MatrixOperations.multiplySlice(warmA, bData, colsB);
                double[] samples = new double[3];
                for (int i = 0; i < 3; i++) {
                    long seqStart = System.nanoTime();
                    com.pbl4.algorithm.matrix.MatrixOperations.multiplySlice(sampleA, bData, colsB);
                    samples[i] = (System.nanoTime() - seqStart) / 1_000_000.0;
                }
                Arrays.sort(samples);
                summary.put("sequentialEstimated", rowsToRun < totalRows);
                summary.put("sequentialSamples", 3);
                return samples[1] * ((double) totalRows / rowsToRun);
            }
            summary.put("sequentialNote", "Ma trận > 1.000.000 phần tử bỏ qua chạy tuần tự trực tiếp cho phép tính bậc 3.");
            return null;
        } catch (Exception e) {
            return null;
        }
    }

    private void persistJobState(AsyncJobRecord record) {
        try { stateStore.updateState(record.jobId, record.status.name(), record.error); }
        catch (IOException e) { System.err.println("[Master] Could not persist Job state " + record.jobId + ": " + e.getMessage()); }
    }
    private List<Integer> pickSampleIndices(int total) {
        List<Integer> list = new ArrayList<>();
        if (total <= 6) {
            for (int i = 0; i < total; i++) list.add(i);
            return list;
        }
        list.add(0);
        list.add(1);
        list.add(2);
        int mid = total / 2;
        if (!list.contains(mid) && mid < total - 3) {
            list.add(mid);
        }
        for (int i = Math.max(3, total - 3); i < total; i++) {
            if (!list.contains(i)) list.add(i);
        }
        return list;
    }

    public Map<String, Object> getJobProgress(String jobId) {
        AsyncJobRecord rec = asyncJobs.get(jobId);
        if (rec == null) return null;

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("jobId", rec.jobId);
        resp.put("title", rec.title);
        resp.put("operation", rec.operation);
        resp.put("status", rec.status.name());
        resp.put("totalTasks", rec.totalTasks);
        resp.put("completedTasks", rec.completedTasks);
        resp.put("progressPercent", rec.progressPercent);
        if (rec.partitionPlan != null) {
            resp.put("partitionPlan", rec.partitionPlan);
        }

        long now = System.currentTimeMillis();
        long elapsed = (rec.endTime > 0 ? rec.endTime : now) - rec.startTime;
        resp.put("elapsedMs", elapsed);

        resp.put("totalUnits", rec.totalUnits); resp.put("completedUnits", rec.completedUnits);
        if (rec.completedUnits > 0 && rec.status == JobStatus.RUNNING) {
            resp.put("etaMs", Math.round((double) elapsed * Math.max(0, rec.totalUnits - rec.completedUnits) / rec.completedUnits));
        } else {
            resp.put("etaMs", rec.status == JobStatus.COMPLETED ? 0 : null);
        }

        List<Map<String, Object>> rawEvents = new ArrayList<>(dispatcher.getRecentFailoverEvents());
        rawEvents.addAll(rec.failoverLogs);
        List<Map<String, Object>> events = new ArrayList<>(rawEvents.size());
        for (Map<String, Object> raw : rawEvents) {
            Map<String, Object> copy = new LinkedHashMap<>(raw);
            Object widObj = copy.get("workerId");
            if (widObj instanceof String wid) {
                copy.put("displayName", resolveWorkerDisplayName(wid));
            }
            events.add(copy);
        }
        resp.put("failoverEvents", events);

        List<WorkerInfo> allWorkers = registry.getAllWorkers();
        List<Map<String, Object>> fleet = new ArrayList<>();
        for (WorkerInfo w : allWorkers) {
            Map<String, Object> wMap = new LinkedHashMap<>();
            wMap.put("workerId", w.getWorkerId());
            wMap.put("displayName", w.displayName);
            wMap.put("machineId", w.machineId); wMap.put("machineName", w.machineName);
            wMap.put("hostParallelism", w.hostParallelism);
            wMap.put("processGroupId", w.processGroupId); wMap.put("groupParallelism", w.groupParallelism);
            wMap.put("jobCompletedTasks", rec.workerCompletedTasks.getOrDefault(w.getWorkerId(), 0L));
            wMap.put("status", w.getStatus().name());
            wMap.put("paused", w.paused); wMap.put("quarantined", w.quarantined);
            wMap.put("activeTasks", w.getActiveTasks());
            wMap.put("completedTasks", w.getCompletedTasks());
            wMap.put("assignedTask", rec.activeWorkerAssignments.get(w.getWorkerId()));
            scheduler.eligible(w);
            wMap.put("admissionReason", w.admissionReason);
            wMap.put("host", w.getHost());
            wMap.put("port", w.getPort());
            wMap.put("metrics", w.metrics);
            fleet.add(wMap);
        }
        resp.put("workerFleet", fleet);
        Map<String, Object> snapshot = dispatcher.getJobSnapshot(jobId);
        if (snapshot != null) {
            resp.put("queueSize", snapshot.get("queueSize"));
            resp.put("inflightCount", snapshot.get("inflightCount"));
            if (((Number) snapshot.get("inflightCount")).intValue() == 0)
                resp.put("waitingReason", scheduler.describeAvailability());
        }

        if (rec.status == JobStatus.COMPLETED) {
            Object publishedResult = rec.result;
            boolean isScalar = rec.resultSummary != null && Boolean.TRUE.equals(rec.resultSummary.get("isScalar"));
            if (publishedResult == null && !isScalar) {
                long rows = rec.resultSummary != null && rec.resultSummary.get("rows") instanceof Number n ? n.longValue()
                        : (rec.request.get("rowsA") instanceof Number n ? n.longValue() : 0L);
                long cols = rec.resultSummary != null && rec.resultSummary.get("cols") instanceof Number n ? n.longValue()
                        : ("x".equals(rec.operation) && rec.request.get("colsB") instanceof Number nb ? nb.longValue()
                        : (rec.request.get("colsA") instanceof Number n ? n.longValue() : 0L));
                if (rows * cols > 0 && rows * cols <= 10_000L) {
                    Matrix cached = rec.getCachedResultMatrix();
                    if (cached == null) {
                        synchronized (rec) {
                            cached = rec.getCachedResultMatrix();
                            if (cached == null) {
                                cached = loadAndCacheResultMatrix(rec);
                            }
                        }
                    }
                    publishedResult = cached;
                }
            }
            resp.put("result", publishedResult);
            if (rec.resultSummary != null) {
                Map<String, Object> summaryCopy = new LinkedHashMap<>(rec.resultSummary);
                Object widsObj = summaryCopy.get("workerIds");
                if (widsObj instanceof List<?> wids) {
                    Map<String, String> liveNames = new LinkedHashMap<>();
                    for (Object o : wids) {
                        if (o instanceof String wid) liveNames.put(wid, resolveWorkerDisplayName(wid));
                    }
                    summaryCopy.put("workerDisplayNames", liveNames);
                }
                resp.put("resultSummary", summaryCopy);
            } else {
                resp.put("resultSummary", null);
            }
            resp.put("durationMs", rec.durationMs);
        } else if (rec.status == JobStatus.FAILED || rec.status == JobStatus.CANCELLED) {
            resp.put("error", rec.error);
        }

        return resp;
    }

    public List<Map<String, Object>> getAsyncJobList() {
        return asyncJobs.values().stream().sorted(Comparator.comparingLong(rec -> rec.startTime)).map(rec -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("jobId", rec.jobId); row.put("title", rec.title); row.put("operation", rec.operation);
            row.put("status", rec.status.name()); row.put("totalTasks", rec.totalTasks); row.put("completedTasks", rec.completedTasks);
            row.put("progressPercent", rec.progressPercent); row.put("startedAt", rec.startTime); row.put("error", rec.error);
            return row;
        }).toList();
    }

    public Map<String, Object> getAsyncResultPage(String jobId, int startRow, int requestedRows) {
        return getAsyncResultPage(jobId, startRow, requestedRows, 0, 256);
    }

    public Map<String, Object> getAsyncResultPage(String jobId, int startRow, int requestedRows,
                                                  int startCol, int requestedCols) {
        AsyncJobRecord rec = asyncJobs.get(jobId);
        if (rec == null) return null;
        if (rec.status != JobStatus.COMPLETED) return Map.of("jobId", jobId, "status", rec.status.name());
        Matrix matrix = rec.getCachedResultMatrix();
        if (matrix != null) {
            cacheResultMatrix(rec, matrix);
        } else if (rec.resultSummary == null || !Boolean.TRUE.equals(rec.resultSummary.get("isScalar"))) {
            synchronized (rec) {
                matrix = rec.getCachedResultMatrix();
                if (matrix == null) {
                    matrix = loadAndCacheResultMatrix(rec);
                } else {
                    cacheResultMatrix(rec, matrix);
                }
            }
        }
        if (matrix == null) return Map.of("jobId", jobId, "status", "COMPLETED", "scalar", rec.result);
        if (matrix.getRows() <= 0 || matrix.getCols() <= 0) {
            return Map.of("jobId", jobId, "status", "COMPLETED", "rows", 0, "cols", 0,
                    "startRow", 0, "rowCount", 0, "startCol", 0, "colCount", 0, "result", List.of());
        }
        int safeStartRow = Math.max(0, Math.min(startRow, matrix.getRows() - 1));
        int safeStartCol = Math.max(0, Math.min(startCol, matrix.getCols() - 1));
        int safeRequestedRows = Math.max(1, requestedRows);
        int safeRequestedCols = Math.max(1, requestedCols);
        int cols = Math.min(Math.min(20_000, safeRequestedCols), matrix.getCols() - safeStartCol);
        int rowLimit = Math.min(Math.min(128, safeRequestedRows), Math.max(1, 20_000 / cols));
        int end = (int) Math.min(matrix.getRows(), (long) safeStartRow + rowLimit);
        List<List<Double>> dataRows = new ArrayList<>(end - safeStartRow);
        for (int r = safeStartRow; r < end; r++) {
            List<Double> row = new ArrayList<>(cols);
            for (int c = safeStartCol; c < safeStartCol + cols; c++) row.add(matrix.get(r, c));
            dataRows.add(row);
        }
        Map<String, Object> page = new LinkedHashMap<>();
        page.put("jobId", jobId); page.put("status", "COMPLETED"); page.put("rows", matrix.getRows()); page.put("cols", matrix.getCols());
        page.put("startRow", safeStartRow); page.put("rowCount", end - safeStartRow); page.put("startCol", safeStartCol); page.put("colCount", cols); page.put("result", dataRows);
        return page;
    }

    private SolveHistoryEntry buildAsyncHistoryEntry(AsyncJobRecord rec, MatrixJobPlan plan, Map<String, Object> summary) {
        SolveHistoryEntry entry = new SolveHistoryEntry();
        entry.historyId = rec.jobId;
        entry.mode = "ASYNC_MATRIX";
        entry.operation = plan != null ? plan.operation : rec.operation;
        entry.title = rec.title;
        if (plan != null) {
            entry.rowsA = plan.rowsA;
            entry.colsA = plan.colsA;
            entry.rowsB = plan.rowsB;
            entry.colsB = plan.colsB;
        }
        entry.status = rec.status.name();
        entry.totalTasks = rec.totalTasks;
        if (summary != null) {
            Object wids = summary.get("workerIds");
            if (wids instanceof List<?> list) {
                entry.workerIds = list.stream().map(String::valueOf).toList();
                entry.workersUsed = entry.workerIds.size();
            }
            Object mids = summary.get("machineIds");
            if (mids instanceof List<?> list) {
                entry.machineIds = list.stream().map(String::valueOf).toList();
            }
            if (summary.get("distributedTimeMs") instanceof Number n) entry.distributedTimeMs = n.doubleValue();
            if (summary.get("sequentialTimeMs") instanceof Number n) entry.sequentialTimeMs = n.doubleValue();
            if (summary.get("speedup") instanceof Number n) entry.speedup = n.doubleValue();
            if (summary.get("resultScalar") instanceof Number n) entry.scalarResult = n.doubleValue();
            Map<String, Object> compactSummary = new LinkedHashMap<>(summary);
            compactSummary.remove("result");
            compactSummary.remove("sampleGrid");
            entry.summary = compactSummary;
        } else {
            entry.distributedTimeMs = (double) Math.max(0L, rec.durationMs);
            entry.workersUsed = rec.workerCompletedTasks.size();
            entry.workerIds = new ArrayList<>(rec.workerCompletedTasks.keySet());
        }
        entry.error = rec.error;
        entry.recordedAt = rec.endTime > 0 ? rec.endTime : System.currentTimeMillis();
        return entry;
    }

    public boolean cancelAsyncJob(String jobId) {
        AsyncJobRecord rec = asyncJobs.get(jobId);
        if (rec != null) {
            synchronized (rec) {
                if (rec.status != JobStatus.RUNNING) return false;
                rec.error = "Bài toán đã bị hủy bởi người dùng.";
                rec.status = JobStatus.CANCELLED;
                rec.endTime = System.currentTimeMillis();
                rec.durationMs = rec.endTime - rec.startTime;
                dispatcher.cancel(jobId);
                stripHeavyRequestData(rec);
                persistJobState(rec);
                recordSolveHistory(buildAsyncHistoryEntry(rec, null, null));
                return true;
            }
        }
        return false;
    }
}
