package com.pbl4.master.repository;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.pbl4.model.entity.TaskResult;
import com.pbl4.common.util.JsonUtils;
import com.pbl4.common.util.MatrixBinaryCodec;
import com.pbl4.model.entity.SolveHistoryEntry;
import com.pbl4.model.dto.WalEventRecord;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.AtomicMoveNotSupportedException;
import java.security.MessageDigest;
import java.util.*;

/** Local append-only journal for accepted asynchronous matrix jobs, solve history, and committed task results. */
public final class MasterStateStore implements AutoCloseable {
    public record ResultArtifactRef(
            String taskId,
            String workerId,
            String attemptId,
            String artifact,
            String sha256,
            String artifactFormat,
            JsonNode meta
    ) {}

    public static final class StoredJob {
        public final String jobId;
        public final JsonNode request;
        public final long startedAt;
        public final long deadlineAt;
        public final int totalTasks;
        public String idempotencyKey;
        public String requestHash;
        public String state = "RUNNING";
        public String error;
        public JsonNode resultSummary;
        public final Map<String, TaskResult> results = new LinkedHashMap<>();
        public final Map<String, ResultArtifactRef> resultArtifacts = new LinkedHashMap<>();
        public final Set<String> completedTaskIds = new LinkedHashSet<>();
        public final Map<String, Map<String, Object>> attempts = new LinkedHashMap<>();

        StoredJob(String jobId, JsonNode request, long startedAt, long deadlineAt, int totalTasks) {
            this.jobId = jobId; this.request = request; this.startedAt = startedAt; this.deadlineAt = deadlineAt; this.totalTasks = totalTasks;
        }
    }

    public record ImportReport(
            int importedCount,
            int skippedDuplicates,
            int conflictCount,
            List<WalEventRecord> importedEvents,
            List<String> notes
    ) {}

    private final Path journal;
    private final Path directory;
    private final Path artifacts;
    private final FileChannel lockChannel;
    private final FileLock lock;
    private final FileChannel channel;
    private final Map<String, StoredJob> jobs = new LinkedHashMap<>();
    private final Map<String, String> idempotencyKeys = new HashMap<>();
    private final Map<String, String> requestHashes = new HashMap<>();
    private final Map<String, String> workerAliases = new LinkedHashMap<>();
    private final Map<String, SolveHistoryEntry> solveHistory = new LinkedHashMap<>();
    private long walLineCount = 0L;
    private boolean closed;

    public MasterStateStore(Path directory) throws IOException {
        Files.createDirectories(directory);
        this.directory = directory.toAbsolutePath().normalize();
        this.artifacts = this.directory.resolve("artifacts");
        Path lockPath = this.directory.resolve("master.lock");
        lockChannel = FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        FileLock acquired;
        try { acquired = lockChannel.tryLock(); }
        catch (OverlappingFileLockException e) { acquired = null; }
        if (acquired == null) {
            lockChannel.close();
            throw new IOException("Another Master owns the data directory " + this.directory);
        }
        lock = acquired;
        journal = this.directory.resolve("master-state.jsonl");
        FileChannel openedChannel = null;
        try {
            replay();
            channel = openedChannel = FileChannel.open(journal, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND);
            ensureLineBoundary();
            expirePreviousAttempts();
        } catch (IOException | RuntimeException e) {
            if (openedChannel != null) {
                try { openedChannel.close(); } catch (IOException closeError) { e.addSuppressed(closeError); }
            }
            try { lock.release(); } catch (IOException releaseError) { e.addSuppressed(releaseError); }
            try { lockChannel.close(); } catch (IOException closeError) { e.addSuppressed(closeError); }
            throw e;
        }
    }

    public synchronized Collection<StoredJob> jobs() { return List.copyOf(jobs.values()); }
    public synchronized boolean hasJob(String id) { return jobs.containsKey(id); }
    public synchronized Map<String, String> aliases() { return Map.copyOf(workerAliases); }
    public synchronized long getWalLineCount() { return walLineCount; }
    public Path getJournalPath() { return journal; }
    public Path getDirectoryPath() { return directory; }

    public synchronized List<SolveHistoryEntry> getSolveHistory(int limit, String modeFilter, String statusFilter) {
        List<SolveHistoryEntry> list = new ArrayList<>(solveHistory.values());
        list.sort(Comparator.comparingLong((SolveHistoryEntry e) -> e.recordedAt).reversed());
        List<SolveHistoryEntry> out = new ArrayList<>();
        for (SolveHistoryEntry entry : list) {
            if (modeFilter != null && !modeFilter.isBlank() && !modeFilter.equalsIgnoreCase(entry.mode)) continue;
            if (statusFilter != null && !statusFilter.isBlank() && !statusFilter.equalsIgnoreCase(entry.status)) continue;
            out.add(entry);
            if (limit > 0 && out.size() >= limit) break;
        }
        return out;
    }

    public synchronized void recordWorkerAlias(String workerId, String displayName) throws IOException {
        recordWorkerAliasWithEvent(workerId, displayName);
    }

    public synchronized WalEventRecord recordWorkerAliasWithEvent(String workerId, String displayName) throws IOException {
        if (workerId == null || workerId.isBlank()) throw new IOException("workerId is required");
        String normalized = validateDisplayName(displayName);
        ObjectNode event = JsonUtils.getMapper().createObjectNode();
        event.put("schemaVersion", 1);
        event.put("type", "WORKER_ALIAS");
        event.put("workerId", workerId);
        event.put("displayName", normalized);
        event.put("updatedAt", System.currentTimeMillis());
        WalEventRecord rec = append(event);
        workerAliases.put(workerId, normalized);
        return rec;
    }

    public synchronized WalEventRecord recordSolveHistoryWithEvent(SolveHistoryEntry entry) throws IOException {
        if (entry == null || entry.historyId == null || entry.historyId.isBlank()) {
            throw new IOException("historyId is required");
        }
        if (entry.recordedAt <= 0) {
            entry.recordedAt = System.currentTimeMillis();
        }
        ObjectNode event = JsonUtils.getMapper().createObjectNode();
        event.put("schemaVersion", 1);
        event.put("type", "SOLVE_HISTORY");
        event.put("historyId", entry.historyId);
        event.set("entry", JsonUtils.getMapper().valueToTree(entry));
        WalEventRecord rec = append(event);
        solveHistory.put(entry.historyId, entry);
        return rec;
    }

    public static String validateDisplayName(String rawName) throws IOException {
        if (rawName == null) throw new IOException("displayName is required");
        String displayName = rawName.strip();
        if (displayName.isEmpty() || displayName.length() > 64 || displayName.chars().anyMatch(Character::isISOControl)) {
            throw new IOException("displayName must contain 1-64 visible characters");
        }
        return displayName;
    }

    public synchronized StoredJob findIdempotent(String key, String requestHash) throws IOException {
        if (key == null || key.isBlank()) return null;
        String id = idempotencyKeys.get(key);
        if (id == null) return null;
        if (!Objects.equals(requestHashes.get(key), requestHash)) throw new IOException("Idempotency-Key was already used with different input");
        return jobs.get(id);
    }

    public synchronized void createJob(String id, Map<String, Object> request, long startedAt, long deadlineAt, int totalTasks,
                                String idempotencyKey, String requestHash) throws IOException {
        createJobWithEvent(id, request, startedAt, deadlineAt, totalTasks, idempotencyKey, requestHash);
    }

    public synchronized WalEventRecord createJobWithEvent(String id, Map<String, Object> request, long startedAt, long deadlineAt, int totalTasks,
                                                          String idempotencyKey, String requestHash) throws IOException {
        if (id == null || request == null || totalTasks < 1 || deadlineAt < startedAt)
            throw new IOException("Invalid durable Job record");
        if (jobs.containsKey(id)) throw new IOException("Duplicate persisted job ID " + id);
        if (idempotencyKey != null && !idempotencyKey.isBlank() && idempotencyKeys.containsKey(idempotencyKey))
            throw new IOException("Idempotency-Key is already registered");
        byte[] inputBytes = JsonUtils.getMapper().writeValueAsBytes(request);
        String inputArtifact = writeArtifact("inputs/" + safeSegment(id) + ".json", inputBytes);
        ObjectNode event = event("CREATE", id);
        event.put("startedAt", startedAt); event.put("deadlineAt", deadlineAt); event.put("totalTasks", totalTasks);
        event.put("inputArtifact", inputArtifact); event.put("inputSha256", checksum(inputBytes));
        if (idempotencyKey != null && !idempotencyKey.isBlank()) { event.put("idempotencyKey", idempotencyKey); event.put("requestHash", requestHash); }
        WalEventRecord rec = append(event);
        StoredJob job = new StoredJob(id, JsonUtils.getMapper().valueToTree(request), startedAt, deadlineAt, totalTasks);
        job.idempotencyKey = idempotencyKey; job.requestHash = requestHash;
        jobs.put(id, job);
        if (idempotencyKey != null && !idempotencyKey.isBlank()) {
            idempotencyKeys.put(idempotencyKey, id); requestHashes.put(idempotencyKey, requestHash);
        }
        return rec;
    }

    public void recordResult(String jobId, TaskResult result) throws IOException {
        recordResultWithEvent(jobId, result);
    }

    public WalEventRecord recordResultWithEvent(String jobId, TaskResult result) throws IOException {
        if (result == null || !result.isSuccess() || !Objects.equals(jobId, result.getJobId())
            || result.getTaskId() == null || result.getTaskId().isBlank()) throw new IOException("Invalid successful TaskResult");
        String taskId = result.getTaskId();
        synchronized (this) {
            StoredJob job = required(jobId);
            if (job.completedTaskIds.contains(taskId) || job.results.containsKey(taskId)) return null;
        }
        // Write artifact concurrently outside the journal lock so Master does not serialize disk I/O.
        byte[] binarySlice = result.getBinarySlice();
        boolean isBinary = binarySlice != null && binarySlice.length > 0;
        String artifact;
        String sha;
        String artifactFormat;
        JsonNode metaNode = null;
        if (isBinary) {
            sha = checksum(binarySlice);
            artifact = writeArtifact("results/" + safeSegment(jobId) + "/" + safeSegment(taskId) + ".bin", binarySlice);
            artifactFormat = MatrixBinaryCodec.ARTIFACT_FORMAT;
            ObjectNode meta = JsonUtils.getMapper().createObjectNode();
            meta.put("executionTimeMs", result.getExecutionTimeMs());
            if (result.getResultData() != null && !result.getResultData().isEmpty()) {
                meta.set("resultData", JsonUtils.getMapper().valueToTree(result.getResultData()));
            }
            metaNode = meta;
        } else {
            byte[] resultBytes = JsonUtils.getMapper().writeValueAsBytes(result);
            sha = checksum(resultBytes);
            artifact = writeArtifact("results/" + safeSegment(jobId) + "/" + safeSegment(taskId) + ".json", resultBytes);
            artifactFormat = "JSON";
        }
        synchronized (this) {
            StoredJob job = required(jobId);
            if (job.completedTaskIds.contains(taskId) || job.results.containsKey(taskId)) return null;
            ObjectNode event = event("RESULT", jobId); event.put("taskId", taskId);
            if (result.attemptId != null) event.put("attemptId", result.attemptId);
            if (result.getWorkerId() != null) event.put("workerId", result.getWorkerId());
            event.put("attemptState", "SUCCEEDED");
            event.put("artifact", artifact); event.put("sha256", sha);
            if (isBinary) {
                event.put("artifactFormat", artifactFormat);
                event.set("meta", metaNode);
            }
            event.put("committedAt", System.currentTimeMillis());
            WalEventRecord rec = append(event);
            job.completedTaskIds.add(taskId);
            job.resultArtifacts.put(taskId, new ResultArtifactRef(
                    taskId, result.getWorkerId(), result.attemptId, artifact, sha, artifactFormat, metaNode));
            // Artifact is durably fsynced on disk; do not duplicate slice payloads in StoredJob heap.
            job.attempts.remove(taskId);
            return rec;
        }
    }

    public Map<String, TaskResult> loadJobResults(String jobId) throws IOException {
        List<ResultArtifactRef> refs;
        synchronized (this) {
            StoredJob job = jobs.get(jobId);
            if (job == null || job.resultArtifacts.isEmpty()) {
                return Map.of();
            }
            refs = List.copyOf(job.resultArtifacts.values());
        }
        Map<String, TaskResult> loaded = new LinkedHashMap<>(refs.size());
        for (ResultArtifactRef ref : refs) {
            if (ref.artifact() == null || ref.artifact().isBlank()) continue;
            byte[] bytes = readArtifact(ref.artifact(), ref.sha256());
            TaskResult result;
            if (MatrixBinaryCodec.ARTIFACT_FORMAT.equals(ref.artifactFormat())) {
                result = readBinaryTaskResult(jobId, ref.taskId(), ref.workerId(), ref.attemptId(), ref.meta(), bytes);
            } else {
                result = JsonUtils.getMapper().readValue(bytes, TaskResult.class);
            }
            loaded.put(result.getTaskId(), result);
        }
        return loaded;
    }

    private static TaskResult readBinaryTaskResult(String jobId, String taskId, String workerId,
                                                   String attemptId, JsonNode meta, byte[] bytes) throws IOException {
        TaskResult result = TaskResult.success(taskId, jobId, workerId);
        result.attemptId = attemptId;
        if (meta != null && meta.isObject()) {
            if (meta.has("executionTimeMs")) {
                result.setExecutionTimeMs(meta.path("executionTimeMs").asLong());
            }
            JsonNode rd = meta.get("resultData");
            if (rd != null && rd.isObject()) {
                Map<String, Object> map = JsonUtils.getMapper().convertValue(rd,
                        new com.fasterxml.jackson.core.type.TypeReference<>() {});
                result.setResultData(map);
            }
        }
        result.setBinarySlice(bytes);
        return result;
    }

    public synchronized void recordAttempt(String jobId, String taskId, String attemptId, String workerId,
                                    String workerSession, String masterEpoch, long assignedAt) throws IOException {
        recordAttemptWithEvent(jobId, taskId, attemptId, workerId, workerSession, masterEpoch, assignedAt);
    }

    public synchronized WalEventRecord recordAttemptWithEvent(String jobId, String taskId, String attemptId, String workerId,
                                                              String workerSession, String masterEpoch, long assignedAt) throws IOException {
        StoredJob job = required(jobId);
        if (taskId == null || taskId.isBlank() || attemptId == null || attemptId.isBlank()
            || workerId == null || workerId.isBlank() || workerSession == null || workerSession.isBlank()
            || masterEpoch == null || masterEpoch.isBlank()) throw new IOException("Invalid durable attempt record");
        if (job.completedTaskIds.contains(taskId) || job.results.containsKey(taskId)) return null;
        ObjectNode event = event("ATTEMPT", jobId); event.put("taskId", taskId); event.put("attemptId", attemptId);
        event.put("workerId", workerId); event.put("workerSession", workerSession); event.put("masterEpoch", masterEpoch);
        event.put("assignedAt", assignedAt);
        WalEventRecord rec = append(event);
        Map<String, Object> attempt = new LinkedHashMap<>(); attempt.put("attemptId", attemptId);
        attempt.put("workerId", workerId); attempt.put("workerSession", workerSession); attempt.put("masterEpoch", masterEpoch);
        attempt.put("assignedAt", assignedAt); attempt.put("state", "ASSIGNED"); job.attempts.put(taskId, attempt);
        return rec;
    }

    public synchronized void updateAttemptState(String jobId, String taskId, String attemptId, String state,
                                         long changedAt, String reason) throws IOException {
        updateAttemptStateWithEvent(jobId, taskId, attemptId, state, changedAt, reason);
    }

    public synchronized WalEventRecord updateAttemptStateWithEvent(String jobId, String taskId, String attemptId, String state,
                                                                   long changedAt, String reason) throws IOException {
        StoredJob job = required(jobId);
        Map<String, Object> current = job.attempts.get(taskId);
        if (current == null || !Objects.equals(current.get("attemptId"), attemptId)) return null;
        if (Objects.equals(current.get("state"), state)) return null;
        ObjectNode event = event("ATTEMPT_STATE", jobId); event.put("taskId", taskId); event.put("attemptId", attemptId);
        event.put("state", state); event.put("changedAt", changedAt); if (reason != null) event.put("reason", reason);
        WalEventRecord rec = append(event);
        current.put("state", state); current.put("changedAt", changedAt); if (reason != null) current.put("reason", reason);
        return rec;
    }

    public synchronized void updateState(String jobId, String state, String error) throws IOException {
        updateStateWithEvent(jobId, state, error);
    }

    public synchronized WalEventRecord updateStateWithEvent(String jobId, String state, String error) throws IOException {
        StoredJob job = required(jobId);
        ObjectNode event = event("STATE", jobId); event.put("state", state);
        if (error != null) event.put("error", error);
        event.put("updatedAt", System.currentTimeMillis());
        WalEventRecord rec = append(event);
        job.state = state; job.error = error;
        if ("FAILED".equals(state) || "CANCELLED".equals(state)) {
            job.results.clear();
        }
        return rec;
    }

    public synchronized void complete(String jobId, Map<String, Object> summary) throws IOException {
        completeWithEvent(jobId, summary);
    }

    public synchronized WalEventRecord completeWithEvent(String jobId, Map<String, Object> summary) throws IOException {
        StoredJob job = required(jobId);
        int committed = Math.max(job.completedTaskIds.size(), job.results.size());
        if (committed != job.totalTasks) throw new IOException("Cannot complete Job before every task result is committed");
        ObjectNode event = event("COMPLETE", jobId);
        event.set("summary", JsonUtils.getMapper().valueToTree(summary));
        event.put("updatedAt", System.currentTimeMillis());
        WalEventRecord rec = append(event);
        job.resultSummary = event.get("summary"); job.state = "COMPLETED"; job.error = null;
        // All result artifacts are durably on disk; release boxed TaskResult payloads from Master RAM.
        job.results.clear();
        return rec;
    }

    private StoredJob required(String id) throws IOException {
        StoredJob job = jobs.get(id); if (job == null) throw new IOException("Unknown persisted job " + id); return job;
    }

    private WalEventRecord append(ObjectNode event) throws IOException {
        if (closed) throw new IOException("Master state store is closed");
        byte[] json = (JsonUtils.toJson(event) + "\n").getBytes(StandardCharsets.UTF_8);
        ByteBuffer buffer = ByteBuffer.wrap(json);
        while (buffer.hasRemaining()) channel.write(buffer);
        channel.force(true);
        walLineCount++;
        return new WalEventRecord(walLineCount, event.path("type").asText(), event);
    }

    private ObjectNode event(String type, String jobId) {
        ObjectNode event = JsonUtils.getMapper().createObjectNode();
        event.put("schemaVersion", 1); event.put("type", type); event.put("jobId", jobId); return event;
    }

    private String writeArtifact(String relative, byte[] bytes) throws IOException {
        Path target = artifactPath(relative); Files.createDirectories(target.getParent());
        Path temporary = target.resolveSibling(target.getFileName() + "." + UUID.randomUUID() + ".tmp");
        try {
            try (FileChannel output = FileChannel.open(temporary, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                ByteBuffer buffer = ByteBuffer.wrap(bytes); while (buffer.hasRemaining()) output.write(buffer); output.force(true);
            }
            try { Files.move(temporary, target, java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING); }
            catch (AtomicMoveNotSupportedException e) { Files.move(temporary, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING); }
        } finally { Files.deleteIfExists(temporary); }
        return relative.replace('\\', '/');
    }

    private Path artifactPath(String relative) throws IOException {
        Path path = artifacts.resolve(relative).normalize();
        if (!path.startsWith(artifacts)) throw new IOException("Invalid artifact path in Master journal");
        return path;
    }

    private static String safeSegment(String value) throws IOException {
        if (value == null || !value.matches("[A-Za-z0-9._-]{1,160}")) throw new IOException("Invalid artifact identifier");
        return value;
    }

    private static String checksum(byte[] bytes) throws IOException {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (java.security.NoSuchAlgorithmException e) { throw new IOException("SHA-256 unavailable", e); }
    }

    private byte[] readArtifact(String relative, String expectedChecksum) throws IOException {
        Path path = artifactPath(relative);
        byte[] bytes = Files.readAllBytes(path);
        if (!Objects.equals(checksum(bytes), expectedChecksum)) throw new IOException("Master artifact checksum mismatch: " + relative);
        return bytes;
    }

    private void replay() throws IOException {
        if (!Files.exists(journal)) return;
        long size = Files.size(journal);
        boolean hasTrailingNewline = size == 0;
        if (size > 0) try (FileChannel input = FileChannel.open(journal, StandardOpenOption.READ)) {
            ByteBuffer last = ByteBuffer.allocate(1); input.read(last, size - 1); last.flip(); hasTrailingNewline = last.get() == (byte) '\n';
        }
        Set<String> referencedArtifacts = new HashSet<>();
        long validOffset = 0;
        try (BufferedReader reader = Files.newBufferedReader(journal, StandardCharsets.UTF_8)) {
            String line; long lineNo = 0;
            while ((line = reader.readLine()) != null) {
                lineNo++;
                if (line.isBlank()) { validOffset += line.getBytes(StandardCharsets.UTF_8).length + 1L; continue; }
                JsonNode e;
                try { e = JsonUtils.getMapper().readTree(line); }
                catch (Exception ex) {
                    if (!hasTrailingNewline && !reader.ready()) {
                        try (FileChannel repair = FileChannel.open(journal, StandardOpenOption.WRITE)) { repair.truncate(validOffset); repair.force(true); }
                        break; // Discard only a torn final append; all earlier corruption is fatal.
                    }
                    throw new IOException("Invalid Master journal at line " + lineNo, ex);
                }
                int schemaVersion = e.path("schemaVersion").asInt(0);
                if (schemaVersion < 0 || schemaVersion > 1) throw new IOException("Unsupported Master journal schema " + schemaVersion + " at line " + lineNo);
                String type = e.path("type").asText();
                if ("WORKER_ALIAS".equals(type)) {
                    String workerId = e.path("workerId").asText();
                    String displayName = e.path("displayName").asText();
                    if (workerId == null || workerId.isBlank()) {
                        throw new IOException("Missing workerId in Master journal line " + lineNo);
                    }
                    workerAliases.put(workerId, validateDisplayName(displayName));
                    walLineCount = lineNo;
                    validOffset += line.getBytes(StandardCharsets.UTF_8).length + ((reader.ready() || hasTrailingNewline) ? 1L : 0L);
                    continue;
                }
                if ("SOLVE_HISTORY".equals(type)) {
                    JsonNode entryNode = e.get("entry");
                    if (entryNode == null || entryNode.isNull()) {
                        throw new IOException("Missing entry in SOLVE_HISTORY line " + lineNo);
                    }
                    SolveHistoryEntry entry = JsonUtils.getMapper().treeToValue(entryNode, SolveHistoryEntry.class);
                    if (entry.historyId != null && !entry.historyId.isBlank()) {
                        solveHistory.put(entry.historyId, entry);
                    }
                    walLineCount = lineNo;
                    validOffset += line.getBytes(StandardCharsets.UTF_8).length + ((reader.ready() || hasTrailingNewline) ? 1L : 0L);
                    continue;
                }
                String id = e.path("jobId").asText();
                if (id.isBlank()) throw new IOException("Missing jobId in Master journal line " + lineNo);
                switch (type) {
                    case "CREATE" -> {
                        if (jobs.containsKey(id)) throw new IOException("Duplicate CREATE for Job " + id + " at line " + lineNo);
                        JsonNode request = e.get("request");
                        long startedAt = e.path("startedAt").asLong();
                        if (e.hasNonNull("inputArtifact") && !e.path("remoteArtifact").asBoolean(false)) {
                            String artifact = e.path("inputArtifact").asText(); referencedArtifacts.add(artifact);
                            byte[] bytes = readArtifact(artifact, e.path("inputSha256").asText());
                            request = JsonUtils.getMapper().readTree(bytes);
                        }
                        StoredJob job = new StoredJob(id, request, startedAt,
                            e.path("deadlineAt").asLong(startedAt), e.path("totalTasks").asInt());
                        job.idempotencyKey = e.path("idempotencyKey").asText(null); job.requestHash = e.path("requestHash").asText(null);
                        jobs.put(id, job);
                        if (job.idempotencyKey != null) {
                            if (idempotencyKeys.containsKey(job.idempotencyKey)) throw new IOException("Duplicate idempotency key in journal at line " + lineNo);
                            idempotencyKeys.put(job.idempotencyKey, id); requestHashes.put(job.idempotencyKey, job.requestHash);
                        }
                    }
                    case "RESULT" -> {
                        StoredJob j = requireReplay(id, lineNo);
                        if (e.path("remoteArtifact").asBoolean(false)) {
                            String taskId = e.path("taskId").asText();
                            if (!taskId.isBlank()) {
                                j.completedTaskIds.add(taskId);
                                j.attempts.remove(taskId);
                            }
                        } else {
                            String artifact = e.hasNonNull("artifact") ? e.path("artifact").asText() : null;
                            String sha = e.hasNonNull("sha256") ? e.path("sha256").asText() : null;
                            String artifactFormat = e.path("artifactFormat").asText("JSON");
                            JsonNode meta = e.get("meta");
                            String taskId = e.path("taskId").asText("");
                            String workerId = e.path("workerId").asText(null);
                            String attemptId = e.path("attemptId").asText(null);
                            if (artifact != null) {
                                referencedArtifacts.add(artifact);
                                Path artPath = artifactPath(artifact);
                                if (!Files.isRegularFile(artPath)) {
                                    throw new IOException("Missing Master artifact: " + artifact);
                                }
                                if (taskId.isBlank()) {
                                    if (MatrixBinaryCodec.ARTIFACT_FORMAT.equals(artifactFormat)) {
                                        throw new IOException("Missing taskId for binary artifact at line " + lineNo);
                                    }
                                    TaskResult parsed = JsonUtils.getMapper().readValue(readArtifact(artifact, sha), TaskResult.class);
                                    taskId = parsed.getTaskId();
                                    if (workerId == null) workerId = parsed.getWorkerId();
                                    if (attemptId == null) attemptId = parsed.attemptId;
                                }
                                j.completedTaskIds.add(taskId);
                                j.resultArtifacts.put(taskId, new ResultArtifactRef(
                                        taskId, workerId, attemptId, artifact, sha, artifactFormat, meta));
                            } else {
                                TaskResult result = JsonUtils.getMapper().treeToValue(e.get("result"), TaskResult.class);
                                j.completedTaskIds.add(result.getTaskId());
                                j.results.put(result.getTaskId(), result);
                            }
                            j.attempts.remove(taskId.isBlank() ? e.path("taskId").asText() : taskId);
                        }
                    }
                    case "ATTEMPT" -> {
                        StoredJob j = requireReplay(id, lineNo); Map<String, Object> attempt = new LinkedHashMap<>();
                        attempt.put("attemptId", e.path("attemptId").asText()); attempt.put("workerId", e.path("workerId").asText());
                        attempt.put("workerSession", e.path("workerSession").asText()); attempt.put("masterEpoch", e.path("masterEpoch").asText());
                        attempt.put("assignedAt", e.path("assignedAt").asLong()); attempt.put("state", "ASSIGNED"); j.attempts.put(e.path("taskId").asText(), attempt);
                    }
                    case "ATTEMPT_STATE" -> {
                        StoredJob j = requireReplay(id, lineNo); Map<String, Object> attempt = j.attempts.get(e.path("taskId").asText());
                        if (attempt != null && Objects.equals(attempt.get("attemptId"), e.path("attemptId").asText())) {
                            attempt.put("state", e.path("state").asText()); attempt.put("changedAt", e.path("changedAt").asLong());
                            if (e.hasNonNull("reason")) attempt.put("reason", e.path("reason").asText());
                        }
                    }
                    case "STATE" -> {
                        StoredJob j = requireReplay(id, lineNo);
                        j.state = e.path("state").asText("RUNNING");
                        j.error = e.hasNonNull("error") ? e.path("error").asText() : null;
                        if ("FAILED".equals(j.state) || "CANCELLED".equals(j.state)) {
                            j.results.clear();
                        }
                    }
                    case "COMPLETE" -> {
                        StoredJob j = requireReplay(id, lineNo);
                        j.resultSummary = e.get("summary");
                        j.state = "COMPLETED";
                        j.error = null;
                        // Keep lightweight artifact refs for lazy reload; free in-memory result payloads.
                        j.results.clear();
                    }
                    default -> throw new IOException("Unknown Master journal event " + type + " at line " + lineNo);
                }
                walLineCount = lineNo;
                validOffset += line.getBytes(StandardCharsets.UTF_8).length + ((reader.ready() || hasTrailingNewline) ? 1L : 0L);
            }
        }
        cleanupOrphanArtifacts(referencedArtifacts);
    }

    private void ensureLineBoundary() throws IOException {
        long size = channel.size(); if (size == 0) return;
        ByteBuffer last = ByteBuffer.allocate(1);
        try (FileChannel input = FileChannel.open(journal, StandardOpenOption.READ)) {
            long position = size - 1;
            while (last.hasRemaining()) {
                int count = input.read(last, position);
                if (count < 0) throw new IOException("Master journal changed while checking its final line");
                position += count;
            }
        }
        last.flip();
        if (last.get() != (byte) '\n') {
            ByteBuffer newline = StandardCharsets.UTF_8.encode("\n");
            while (newline.hasRemaining()) channel.write(newline); channel.force(true);
        }
    }

    private void cleanupOrphanArtifacts(Set<String> referenced) throws IOException {
        if (!Files.exists(artifacts)) return;
        try (var files = Files.walk(artifacts)) {
            for (Path path : files.filter(Files::isRegularFile).toList()) {
                String relative = artifacts.relativize(path).toString().replace('\\', '/');
                if (!referenced.contains(relative)) Files.deleteIfExists(path);
            }
        }
    }

    private void expirePreviousAttempts() throws IOException {
        long now = System.currentTimeMillis();
        for (StoredJob job : jobs.values()) for (Map.Entry<String, Map<String, Object>> entry : List.copyOf(job.attempts.entrySet())) {
            Object attemptId = entry.getValue().get("attemptId");
            if (attemptId != null) updateAttemptState(job.jobId, entry.getKey(), String.valueOf(attemptId),
                "EXPIRED", now, "Master epoch restarted; unfinished task will be scheduled again");
        }
    }

    private StoredJob requireReplay(String id, long lineNo) throws IOException {
        StoredJob job = jobs.get(id); if (job == null) throw new IOException("Journal event precedes CREATE at line " + lineNo); return job;
    }

    /**
     * Reads WAL events strictly after {@code afterLine} (1-based line number) for catch-up sync to SQLite or peer Masters.
     */
    public synchronized List<WalEventRecord> readWalEventsAfter(long afterLine, int maxEvents) throws IOException {
        if (!Files.exists(journal)) return List.of();
        List<WalEventRecord> events = new ArrayList<>();
        try (BufferedReader reader = Files.newBufferedReader(journal, StandardCharsets.UTF_8)) {
            String line;
            long lineNo = 0;
            while ((line = reader.readLine()) != null) {
                lineNo++;
                if (lineNo <= afterLine || line.isBlank()) continue;
                JsonNode node = JsonUtils.getMapper().readTree(line);
                if ("CREATE".equals(node.path("type").asText()) && node.hasNonNull("inputArtifact") && !node.hasNonNull("request")) {
                    String artifact = node.path("inputArtifact").asText();
                    Path artPath = artifactPathSafe(artifact);
                    if (Files.exists(artPath) && node instanceof ObjectNode obj) {
                        byte[] bytes = Files.readAllBytes(artPath);
                        obj.set("request", JsonUtils.getMapper().readTree(bytes));
                    }
                }
                events.add(new WalEventRecord(lineNo, node.path("type").asText(), node));
                if (maxEvents > 0 && events.size() >= maxEvents) break;
            }
        }
        return events;
    }

    /**
     * Idempotently imports WAL events from another laptop/Master without duplicating or corrupting local history.
     */
    public synchronized ImportReport importExternalEvents(List<JsonNode> externalEvents) throws IOException {
        if (externalEvents == null || externalEvents.isEmpty()) {
            return new ImportReport(0, 0, 0, List.of(), List.of());
        }
        int imported = 0;
        int skipped = 0;
        int conflicts = 0;
        List<WalEventRecord> appended = new ArrayList<>();
        List<String> notes = new ArrayList<>();

        for (JsonNode raw : externalEvents) {
            if (raw == null || !raw.isObject()) continue;
            ObjectNode node = raw.deepCopy();
            String type = node.path("type").asText("");
            if (type.isBlank()) continue;

            switch (type) {
                case "WORKER_ALIAS" -> {
                    String workerId = node.path("workerId").asText("");
                    String displayName = node.path("displayName").asText("");
                    if (workerId.isBlank() || displayName.isBlank()) continue;
                    String existing = workerAliases.get(workerId);
                    if (Objects.equals(existing, displayName.strip())) {
                        skipped++;
                        continue;
                    }
                    String normalized = validateDisplayName(displayName);
                    node.put("schemaVersion", 1);
                    node.put("displayName", normalized);
                    if (!node.hasNonNull("updatedAt")) node.put("updatedAt", System.currentTimeMillis());
                    appended.add(append(node));
                    workerAliases.put(workerId, normalized);
                    imported++;
                }
                case "SOLVE_HISTORY" -> {
                    JsonNode entryNode = node.get("entry");
                    if (entryNode == null || entryNode.isNull()) continue;
                    SolveHistoryEntry entry = JsonUtils.getMapper().treeToValue(entryNode, SolveHistoryEntry.class);
                    if (entry.historyId == null || entry.historyId.isBlank()) continue;
                    if (solveHistory.containsKey(entry.historyId)) {
                        skipped++;
                        continue;
                    }
                    node.put("schemaVersion", 1);
                    appended.add(append(node));
                    solveHistory.put(entry.historyId, entry);
                    imported++;
                }
                case "CREATE" -> {
                    String id = node.path("jobId").asText("");
                    if (id.isBlank()) continue;
                    long startedAt = node.path("startedAt").asLong();
                    int totalTasks = Math.max(1, node.path("totalTasks").asInt(1));
                    StoredJob existing = jobs.get(id);
                    if (existing != null) {
                        if (existing.startedAt == startedAt && existing.totalTasks == totalTasks) {
                            skipped++;
                        } else {
                            conflicts++;
                            notes.add("Job conflict skipped for jobId=" + id);
                        }
                        continue;
                    }
                    String idemKey = node.path("idempotencyKey").asText(null);
                    if (idemKey != null && idempotencyKeys.containsKey(idemKey)) {
                        skipped++;
                        continue;
                    }
                    if (node.hasNonNull("inputArtifact") && !Files.exists(artifactPathSafe(node.path("inputArtifact").asText()))) {
                        node.put("remoteArtifact", true);
                    }
                    node.put("schemaVersion", 1);
                    appended.add(append(node));
                    StoredJob job = new StoredJob(id, node.get("request"), startedAt,
                            node.path("deadlineAt").asLong(startedAt), totalTasks);
                    job.idempotencyKey = idemKey;
                    job.requestHash = node.path("requestHash").asText(null);
                    jobs.put(id, job);
                    if (idemKey != null && !idemKey.isBlank()) {
                        idempotencyKeys.put(idemKey, id);
                        requestHashes.put(idemKey, job.requestHash);
                    }
                    imported++;
                }
                case "ATTEMPT" -> {
                    String id = node.path("jobId").asText("");
                    String taskId = node.path("taskId").asText("");
                    String attemptId = node.path("attemptId").asText("");
                    StoredJob job = jobs.get(id);
                    if (job == null || taskId.isBlank() || attemptId.isBlank()) continue;
                    Map<String, Object> existingAttempt = job.attempts.get(taskId);
                    if (job.completedTaskIds.contains(taskId)
                            || (existingAttempt != null && Objects.equals(existingAttempt.get("attemptId"), attemptId))) {
                        skipped++;
                        continue;
                    }
                    node.put("schemaVersion", 1);
                    appended.add(append(node));
                    Map<String, Object> attempt = new LinkedHashMap<>();
                    attempt.put("attemptId", attemptId);
                    attempt.put("workerId", node.path("workerId").asText());
                    attempt.put("workerSession", node.path("workerSession").asText());
                    attempt.put("masterEpoch", node.path("masterEpoch").asText());
                    attempt.put("assignedAt", node.path("assignedAt").asLong());
                    attempt.put("state", "ASSIGNED");
                    job.attempts.put(taskId, attempt);
                    imported++;
                }
                case "ATTEMPT_STATE" -> {
                    String id = node.path("jobId").asText("");
                    String taskId = node.path("taskId").asText("");
                    String attemptId = node.path("attemptId").asText("");
                    String state = node.path("state").asText("");
                    StoredJob job = jobs.get(id);
                    if (job == null) continue;
                    Map<String, Object> attempt = job.attempts.get(taskId);
                    if (attempt == null || !Objects.equals(attempt.get("attemptId"), attemptId)
                            || Objects.equals(attempt.get("state"), state)) {
                        skipped++;
                        continue;
                    }
                    node.put("schemaVersion", 1);
                    appended.add(append(node));
                    attempt.put("state", state);
                    attempt.put("changedAt", node.path("changedAt").asLong());
                    if (node.hasNonNull("reason")) attempt.put("reason", node.path("reason").asText());
                    imported++;
                }
                case "RESULT" -> {
                    String id = node.path("jobId").asText("");
                    String taskId = node.path("taskId").asText("");
                    StoredJob job = jobs.get(id);
                    if (job == null || taskId.isBlank()) continue;
                    if (job.completedTaskIds.contains(taskId)) {
                        skipped++;
                        continue;
                    }
                    if (node.hasNonNull("artifact") && !Files.exists(artifactPathSafe(node.path("artifact").asText()))) {
                        node.put("remoteArtifact", true);
                    }
                    node.put("schemaVersion", 1);
                    appended.add(append(node));
                    job.completedTaskIds.add(taskId);
                    job.attempts.remove(taskId);
                    imported++;
                }
                case "STATE" -> {
                    String id = node.path("jobId").asText("");
                    String state = node.path("state").asText("");
                    StoredJob job = jobs.get(id);
                    if (job == null || state.isBlank() || Objects.equals(job.state, state)) {
                        skipped++;
                        continue;
                    }
                    node.put("schemaVersion", 1);
                    appended.add(append(node));
                    job.state = state;
                    job.error = node.hasNonNull("error") ? node.path("error").asText() : null;
                    imported++;
                }
                case "COMPLETE" -> {
                    String id = node.path("jobId").asText("");
                    StoredJob job = jobs.get(id);
                    if (job == null) continue;
                    if ("COMPLETED".equals(job.state)) {
                        skipped++;
                        continue;
                    }
                    node.put("schemaVersion", 1);
                    appended.add(append(node));
                    job.resultSummary = node.get("summary");
                    job.state = "COMPLETED";
                    job.error = null;
                    job.results.clear();
                    imported++;
                }
                default -> {
                    // Ignore unknown event types safely
                }
            }
        }
        return new ImportReport(imported, skipped, conflicts, appended, notes);
    }

    private Path artifactPathSafe(String relative) {
        try {
            return artifactPath(relative);
        } catch (IOException e) {
            return artifacts.resolve("__invalid__");
        }
    }

    @Override public synchronized void close() throws IOException {
        if (closed) return; closed = true;
        try { channel.close(); }
        finally { try { lock.release(); } finally { lockChannel.close(); } }
    }
}
