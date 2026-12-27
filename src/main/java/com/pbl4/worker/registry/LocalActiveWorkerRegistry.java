package com.pbl4.worker.registry;

import com.pbl4.common.config.WorkerConfig;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.pbl4.common.util.JsonUtils;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

/**
 * Tracks all running WorkerNode instances on the local machine across JVMs
 * so one-shot cluster linking can discover every active worker regardless of
 * which Master it is currently attached to.
 */
public final class LocalActiveWorkerRegistry {
    public static final String SYS_PROP_DIR = "pbl4.activeWorkersDir";

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static final class ActiveWorkerEntry {
        public String workerId;
        public String machineId;
        public String machineName;
        public String host;
        public String bindHost;
        public int port;
        public String masterHost;
        public int masterPort;
        public long pid;
        public String sessionId;
        public long updatedAt;

        public ActiveWorkerEntry() {
        }

        public ActiveWorkerEntry(String workerId, String machineId, String machineName, String host, String bindHost,
                                 int port, String masterHost, int masterPort, long pid, String sessionId, long updatedAt) {
            this.workerId = workerId;
            this.machineId = machineId;
            this.machineName = machineName;
            this.host = host;
            this.bindHost = bindHost;
            this.port = port;
            this.masterHost = masterHost;
            this.masterPort = masterPort;
            this.pid = pid;
            this.sessionId = sessionId;
            this.updatedAt = updatedAt;
        }

        public Map<String, Object> toMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("workerId", workerId);
            map.put("machineId", machineId);
            map.put("machineName", machineName);
            map.put("host", host);
            map.put("bindHost", bindHost);
            map.put("port", port);
            map.put("masterHost", masterHost);
            map.put("masterPort", masterPort);
            map.put("pid", pid);
            map.put("sessionId", sessionId);
            map.put("updatedAt", updatedAt);
            return map;
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static final class ProcessWorkerFile {
        public long pid;
        public long updatedAt;
        public List<ActiveWorkerEntry> workers = new ArrayList<>();
    }

    private static final long CURRENT_PID = ProcessHandle.current().pid();
    private static final Map<Path, Map<Integer, ActiveWorkerEntry>> IN_PROCESS = new ConcurrentHashMap<>();
    private static final AtomicBoolean HOOK_REGISTERED = new AtomicBoolean();

    private LocalActiveWorkerRegistry() {
    }

    public static Path defaultDirectory() {
        String configured = System.getProperty(SYS_PROP_DIR);
        if (configured != null && !configured.isBlank()) {
            return Path.of(configured.strip()).toAbsolutePath().normalize();
        }
        return Path.of("data", "active-workers").toAbsolutePath().normalize();
    }

    public static void register(Path directory, WorkerConfig config, String sessionId) {
        if (config == null || config.getPort() < 1) return;
        Path dir = normalizeDir(directory);
        ensureShutdownHook();
        Map<Integer, ActiveWorkerEntry> byPort = IN_PROCESS.computeIfAbsent(dir, k -> new ConcurrentHashMap<>());
        byPort.put(config.getPort(), new ActiveWorkerEntry(
                config.getWorkerId(),
                config.getMachineId(),
                config.getMachineName(),
                config.getHost(),
                config.getBindHost(),
                config.getPort(),
                config.getMasterHost(),
                config.getMasterPort(),
                CURRENT_PID,
                sessionId,
                System.currentTimeMillis()
        ));
        flushProcessFile(dir, byPort);
    }

    public static void unregister(Path directory, int port) {
        Path dir = normalizeDir(directory);
        Map<Integer, ActiveWorkerEntry> byPort = IN_PROCESS.get(dir);
        if (byPort == null) return;
        byPort.remove(port);
        flushProcessFile(dir, byPort);
    }

    public static List<ActiveWorkerEntry> discoverLive(Path directory) {
        Path dir = normalizeDir(directory);
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        Map<Integer, ActiveWorkerEntry> mergedByPort = new LinkedHashMap<>();
        try (Stream<Path> files = Files.list(dir)) {
            List<Path> candidates = files
                    .filter(p -> {
                        String name = p.getFileName().toString();
                        return name.startsWith("pid-") && name.endsWith(".json");
                    })
                    .sorted()
                    .toList();
            for (Path file : candidates) {
                ProcessWorkerFile parsed = readProcessFile(file);
                if (parsed == null) {
                    continue;
                }
                if (parsed.pid <= 0 || ProcessHandle.of(parsed.pid).isEmpty()) {
                    try {
                        Files.deleteIfExists(file);
                    } catch (IOException ignored) {
                    }
                    continue;
                }
                if (parsed.workers == null) continue;
                for (ActiveWorkerEntry entry : parsed.workers) {
                    if (entry == null || entry.port < 1 || entry.port > 65535) continue;
                    ActiveWorkerEntry existing = mergedByPort.get(entry.port);
                    if (existing == null || entry.updatedAt >= existing.updatedAt) {
                        mergedByPort.put(entry.port, entry);
                    }
                }
            }
        } catch (IOException ignored) {
        }
        List<ActiveWorkerEntry> result = new ArrayList<>(mergedByPort.values());
        result.sort(Comparator.comparingInt(e -> e.port));
        return result;
    }

    private static Path normalizeDir(Path directory) {
        return (directory == null ? defaultDirectory() : directory).toAbsolutePath().normalize();
    }

    private static Path fileForCurrentPid(Path dir) {
        return dir.resolve("pid-" + CURRENT_PID + ".json");
    }

    private static synchronized void flushProcessFile(Path dir, Map<Integer, ActiveWorkerEntry> byPort) {
        Path target = fileForCurrentPid(dir);
        if (byPort.isEmpty()) {
            try {
                Files.deleteIfExists(target);
            } catch (IOException ignored) {
            }
            return;
        }
        try {
            Files.createDirectories(dir);
            ProcessWorkerFile doc = new ProcessWorkerFile();
            doc.pid = CURRENT_PID;
            doc.updatedAt = System.currentTimeMillis();
            doc.workers = byPort.values().stream()
                    .sorted(Comparator.comparingInt(e -> e.port))
                    .toList();
            String json = JsonUtils.toJson(doc);
            Files.writeString(target, json, StandardCharsets.UTF_8);
        } catch (IOException ignored) {
        }
    }

    private static ProcessWorkerFile readProcessFile(Path file) {
        try {
            String text = Files.readString(file, StandardCharsets.UTF_8);
            if (text == null || text.isBlank()) return null;
            return JsonUtils.fromJson(text, ProcessWorkerFile.class);
        } catch (IOException e) {
            return null;
        }
    }

    private static void ensureShutdownHook() {
        if (HOOK_REGISTERED.compareAndSet(false, true)) {
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                for (Path dir : IN_PROCESS.keySet()) {
                    try {
                        Files.deleteIfExists(fileForCurrentPid(dir));
                    } catch (IOException ignored) {
                    }
                }
            }, "active-worker-registry-cleanup"));
        }
    }
}
