package com.pbl4.master.service.scheduler;

import com.pbl4.common.config.ResourceThresholds;
import com.pbl4.common.network.NetworkUtils;
import com.pbl4.model.entity.Message;
import com.pbl4.model.entity.ResourceMetrics;
import com.pbl4.model.entity.Task;
import com.pbl4.model.entity.WorkerInfo;
import com.pbl4.model.enums.LoadBalancingPolicy;
import com.pbl4.model.enums.WorkerStatus;

import com.pbl4.common.network.SocketMessenger;
import com.pbl4.master.service.cluster.WorkerRegistry;
import java.io.IOException;
import java.util.*;

public class TaskScheduler {
    public static final String DEFAULT_PERF_KEY = "GENERIC:default";
    private static final double EWMA_ALPHA = 0.35;
    private static final long EWMA_STALE_MS = 120_000L;
    private static final double SLOW_MACHINE_THROTTLE_RATIO = 2.0;
    private static final double TAIL_SKIP_SAFETY_FACTOR = 1.15;
    private static final int COLD_START_REMOTE_PROBES = 1;
    private static final double HEDGE_EWMA_FACTOR = 1.25;
    private static final double HEDGE_REMOTE_SPEEDUP_RATIO = 1.5;
    private static final double HEDGE_LOCAL_SPEEDUP_RATIO = 1.1;
    private static final long LOCAL_IPS_CACHE_TTL_MS = 15_000L;

    private final WorkerRegistry registry;
    private volatile LoadBalancingPolicy policy = LoadBalancingPolicy.ROUND_ROBIN;
    private volatile ResourceThresholds thresholds = ResourceThresholds.defaults();
    private volatile String expectedJarSha256;
    private String lastMachine = "";
    private final Map<String, String> lastWorker = new HashMap<>();
    private final Map<String, Integer> reservedMachines = new HashMap<>();
    private volatile Set<String> cachedLocalIps = Set.of();
    private volatile long cachedLocalIpsAtMs = 0L;
    private static final class MachinePerf {
        double ewmaMsPerUnit;
        int samples;
        long updatedAtMs;
        MachinePerf(double initialMsPerUnit, long nowMs) {
            this.ewmaMsPerUnit = initialMsPerUnit;
            this.samples = 1;
            this.updatedAtMs = nowMs;
        }
    }
    // Scoped as perfKey (operation:sizeBucket) -> machineId -> EWMA stats so different ops/sizes never pollute each other.
    private final Map<String, Map<String, MachinePerf>> machinePerf = new HashMap<>();
    private static class Gate { boolean cpu, ram, heap; }
    private final Map<String, Gate> gates = new HashMap<>();
    public TaskScheduler(WorkerRegistry registry) { this.registry = registry; }

    public static String perfKey(Task task) {
        if (task == null || task.getTaskType() == null) return DEFAULT_PERF_KEY;
        return perfKey(task.getTaskType().name(), task.problemDim);
    }

    public static String perfKey(String operation, int problemDim) {
        String op = (operation == null || operation.isBlank()) ? "GENERIC" : operation.trim().toUpperCase(Locale.ROOT);
        return op + ":" + sizeBucket(problemDim);
    }

    public static String sizeBucket(int dim) {
        if (dim <= 0) return "default";
        if (dim <= 128) return "xs";
        if (dim <= 384) return "sm";
        if (dim <= 768) return "md";
        if (dim <= 1536) return "lg";
        if (dim <= 3072) return "xl";
        return "xxl";
    }

    private static String normalizePerfKey(String perfKey) {
        return (perfKey == null || perfKey.isBlank()) ? DEFAULT_PERF_KEY : perfKey.trim();
    }

    private static boolean isLoopbackHost(String host) {
        if (host == null || host.isBlank()) return false;
        String h = host.trim();
        if ("localhost".equalsIgnoreCase(h) || "::1".equals(h) || "0:0:0:0:0:0:0:1".equals(h)) return true;
        if (!h.startsWith("127.")) return false;
        String[] parts = h.split("\\.");
        if (parts.length != 4) return false;
        for (int i = 1; i < 4; i++) {
            try {
                int octet = Integer.parseInt(parts[i]);
                if (octet < 0 || octet > 255) return false;
            } catch (NumberFormatException e) {
                return false;
            }
        }
        return true;
    }

    private Set<String> currentLocalIps(long nowMs) {
        Set<String> ips = cachedLocalIps;
        if (ips.isEmpty() || nowMs - cachedLocalIpsAtMs > LOCAL_IPS_CACHE_TTL_MS) {
            ips = NetworkUtils.localAddresses();
            cachedLocalIps = ips;
            cachedLocalIpsAtMs = nowMs;
        }
        return ips;
    }

    public boolean isLocalHost(String host) {
        if (host == null || host.isBlank()) return false;
        String h = host.trim();
        if (isLoopbackHost(h)) return true;
        return currentLocalIps(System.currentTimeMillis()).contains(h);
    }

    public boolean isLocalMachine(WorkerInfo worker) {
        return worker != null && isLocalHost(worker.getHost());
    }

    private boolean isLocalMachine(String machineId, long nowMs) {
        List<WorkerInfo> members = registry.getAllWorkers().stream()
            .filter(w -> w.getStatus() != WorkerStatus.OFFLINE && machine(w).equals(machineId))
            .toList();
        if (members.isEmpty()) return false;
        Set<String> localIps = currentLocalIps(nowMs);
        for (WorkerInfo w : members) {
            String host = w.getHost();
            if (host != null && (isLoopbackHost(host) || localIps.contains(host.trim()))) {
                return true;
            }
        }
        return false;
    }
    public LoadBalancingPolicy getPolicy() { return policy; }
    public void setPolicy(LoadBalancingPolicy value) { policy = Objects.requireNonNull(value); }
    public void setThresholds(ResourceThresholds value) { thresholds = Objects.requireNonNull(value); }
    public void setExpectedJarSha256(String sha256) {
        this.expectedJarSha256 = (sha256 == null || sha256.isBlank()) ? null : sha256.strip();
    }
    public boolean isJarMismatch(WorkerInfo w) {
        return expectedJarSha256 != null && w != null && w.jarSha256 != null && !w.jarSha256.isBlank()
                && !expectedJarSha256.equals(w.jarSha256);
    }
    private boolean blocked(boolean old, Double value, double high, double low) {
        value = ResourceMetrics.valid(value);
        return value != null && (old ? value >= low : value >= high);
    }
    public synchronized boolean eligible(WorkerInfo w) {
        ResourceMetrics m = w.metrics == null ? new ResourceMetrics() : w.metrics;
        ResourceMetrics host = registry.getAllWorkers().stream()
            .filter(other -> machine(other).equals(machine(w)) && other.getStatus() != WorkerStatus.OFFLINE && other.metrics != null)
            .max(Comparator.comparingLong(WorkerInfo::getLastHeartbeatTime)).map(other -> other.metrics).orElse(m);
        ResourceThresholds t = thresholds;
        Gate gate = gates.computeIfAbsent(machine(w), id -> new Gate());
        gate.cpu = blocked(gate.cpu, host.cpu, t.cpuHigh(), t.cpuLow());
        gate.ram = blocked(gate.ram, host.ram, t.ramHigh(), t.ramLow());
        gate.heap = blocked(gate.heap, host.heap, t.heapHigh(), t.heapLow());
        w.cpuBlocked = gate.cpu; w.ramBlocked = gate.ram; w.heapBlocked = gate.heap;
        String reason = w.getStatus() == WorkerStatus.OFFLINE ? "OFFLINE" : w.paused ? "PAUSED" :
            isJarMismatch(w) ? "JAR_MISMATCH" :
            w.quarantined ? "QUARANTINED" :
            w.unavailableUntil > System.currentTimeMillis() ? "RETRY_BACKOFF" :
            Math.max(w.getActiveTasks(), m.runningTasks) >= w.getCapacity() ? "CAPACITY" :
            groupActive(group(w)) >= groupCapacity(group(w)) ? "HOST_CAPACITY" :
            machineActive(machine(w)) >= machineCapacity(machine(w)) ? "HOST_CAPACITY" :
            policy == LoadBalancingPolicy.RESOURCE_AWARE && w.cpuBlocked ? "CPU_HIGH" :
            policy == LoadBalancingPolicy.RESOURCE_AWARE && w.ramBlocked ? "RAM_HIGH" :
            policy == LoadBalancingPolicy.RESOURCE_AWARE && w.heapBlocked ? "HEAP_HIGH" : "READY";
        w.admissionReason = reason;
        return reason.equals("READY");
    }
    private static String machine(WorkerInfo w) { return w.machineId == null ? w.getWorkerId() : w.machineId; }
    private static String group(WorkerInfo w) {
        return machine(w) + "/" + (w.processGroupId == null || w.processGroupId.isBlank() ? "default" : w.processGroupId);
    }
    private int groupCapacity(String id) {
        return registry.getAllWorkers().stream().filter(w -> w.getStatus() != WorkerStatus.OFFLINE && group(w).equals(id))
            .mapToInt(w -> w.groupParallelism > 0 ? w.groupParallelism : w.hostParallelism).min().orElse(0);
    }
    public synchronized void quarantineGroup(WorkerInfo member, boolean quarantined) {
        for (WorkerInfo worker : registry.getAllWorkers()) if (group(worker).equals(group(member))) {
            worker.quarantined = quarantined;
            worker.quarantinedAtMillis = quarantined ? (worker.quarantinedAtMillis == 0 ? System.currentTimeMillis() : worker.quarantinedAtMillis) : 0;
            worker.quarantineSinceNanos = quarantined ? (worker.quarantineSinceNanos == 0 ? System.nanoTime() : worker.quarantineSinceNanos) : 0;
            if (!quarantined) { worker.groupRestartRequested = false; worker.groupRestartAttemptedAtMillis = 0; }
        }
    }
    public synchronized void markGroupRestartRequested(WorkerInfo member) {
        for (WorkerInfo worker : registry.getAllWorkers()) if (group(worker).equals(group(member))) {
            if (!worker.groupRestartRequested) {
                worker.groupRestartRequested = true; worker.groupRestartAttemptedAtMillis = System.currentTimeMillis();
            }
        }
    }
    public synchronized void clearGroupRestartRequested(WorkerInfo member) {
        for (WorkerInfo worker : registry.getAllWorkers()) if (group(worker).equals(group(member))) worker.groupRestartRequested = false;
    }
    private int groupActive(String id) {
        List<WorkerInfo> members = registry.getAllWorkers().stream().filter(w -> w.getStatus() != WorkerStatus.OFFLINE && group(w).equals(id)).toList();
        int reserved = members.stream().mapToInt(WorkerInfo::getActiveTasks).sum();
        int reported = members.stream().filter(w -> w.metrics != null).mapToInt(w -> w.metrics.hostRunningTasks).max().orElse(0);
        return Math.max(reserved, reported);
    }
    public synchronized int machineCapacity(String id) {
        List<WorkerInfo> members = registry.getAllWorkers().stream().filter(w -> w.getStatus() != WorkerStatus.OFFLINE && machine(w).equals(id)).toList();
        int capacity = members.stream().mapToInt(WorkerInfo::getCapacity).sum();
        int limit = members.stream().mapToInt(w -> w.hostParallelism > 0 ? w.hostParallelism : w.getCapacity()).min().orElse(0);
        Map<String, Integer> groupBudgets = new HashMap<>();
        members.forEach(w -> groupBudgets.merge(group(w), w.groupParallelism > 0 ? w.groupParallelism : w.hostParallelism, Math::min));
        int groupLimit = groupBudgets.values().stream().mapToInt(Integer::intValue).sum();
        return Math.min(capacity, Math.min(limit, groupLimit));
    }
    public synchronized int machineActive(String id) {
        List<WorkerInfo> members = registry.getAllWorkers().stream().filter(w -> w.getStatus() != WorkerStatus.OFFLINE && machine(w).equals(id)).toList();
        int tracked = members.stream().mapToInt(WorkerInfo::getActiveTasks).sum();
        int reported = members.stream().filter(w -> w.metrics != null).mapToInt(w -> w.metrics.hostRunningTasks).max().orElse(0);
        return Math.max(Math.max(tracked, reported), reservedMachines.getOrDefault(id, 0));
    }
    public synchronized int effectiveCapacity() {
        List<WorkerInfo> available = registry.getAvailableWorkers();
        return available.stream().map(TaskScheduler::machine).distinct()
            .mapToInt(id -> Math.min(machineCapacity(id), available.stream().filter(w -> machine(w).equals(id)).mapToInt(WorkerInfo::getCapacity).sum())).sum();
    }
    public synchronized String describeAvailability() {
        List<WorkerInfo> workers = registry.getAllWorkers();
        if (workers.isEmpty()) return "Chưa có Worker đăng ký với Master.";
        return workers.stream().sorted(Comparator.comparing(WorkerInfo::getWorkerId)).map(w -> {
            eligible(w);
            String label = (w.displayName != null && !w.displayName.isBlank() && !w.displayName.equals(w.getWorkerId()))
                ? w.displayName + " [" + w.getWorkerId() + "]"
                : w.getWorkerId();
            return label + " (" + w.getHost() + ":" + w.getPort() + "): " + w.admissionReason;
        }).collect(java.util.stream.Collectors.joining("; "));
    }
    public synchronized void recordCompletion(WorkerInfo worker, long workUnits, long wallTimeMs) {
        recordCompletion(worker, DEFAULT_PERF_KEY, workUnits, wallTimeMs);
    }

    public synchronized void recordCompletion(WorkerInfo worker, String perfKey, long workUnits, long wallTimeMs) {
        if (worker == null || wallTimeMs < 0) return;
        String id = machine(worker);
        String key = normalizePerfKey(perfKey);
        long units = Math.max(1L, workUnits);
        double sampleMsPerUnit = Math.max(0.01, wallTimeMs / (double) units);
        long now = System.currentTimeMillis();
        Map<String, MachinePerf> byMachine = machinePerf.computeIfAbsent(key, ignored -> new HashMap<>());
        MachinePerf perf = byMachine.get(id);
        if (perf == null || now - perf.updatedAtMs > EWMA_STALE_MS) {
            byMachine.put(id, new MachinePerf(sampleMsPerUnit, now));
        } else {
            perf.ewmaMsPerUnit = EWMA_ALPHA * sampleMsPerUnit + (1.0 - EWMA_ALPHA) * perf.ewmaMsPerUnit;
            perf.samples++;
            perf.updatedAtMs = now;
        }
    }

    public synchronized void resetPerformanceStats() {
        machinePerf.clear();
    }

    public synchronized Double getMachineEwmaMsPerUnit(String machineId) {
        MachinePerf perf = latestActivePerf(machineId, System.currentTimeMillis());
        return perf == null ? null : perf.ewmaMsPerUnit;
    }

    public synchronized Double getMachineEwmaMsPerUnit(String machineId, String perfKey) {
        MachinePerf perf = activePerf(machineId, perfKey, System.currentTimeMillis());
        return perf == null ? null : perf.ewmaMsPerUnit;
    }

    public synchronized int getMachineEwmaSamples(String machineId) {
        MachinePerf perf = latestActivePerf(machineId, System.currentTimeMillis());
        return perf == null ? 0 : perf.samples;
    }

    public synchronized int getMachineEwmaSamples(String machineId, String perfKey) {
        MachinePerf perf = activePerf(machineId, perfKey, System.currentTimeMillis());
        return perf == null ? 0 : perf.samples;
    }

    private MachinePerf activePerf(String machineId, String perfKey, long nowMs) {
        String key = normalizePerfKey(perfKey);
        Map<String, MachinePerf> byMachine = machinePerf.get(key);
        if (byMachine == null) return null;
        MachinePerf perf = byMachine.get(machineId);
        if (perf == null) return null;
        if (nowMs - perf.updatedAtMs > EWMA_STALE_MS) {
            byMachine.remove(machineId);
            if (byMachine.isEmpty()) machinePerf.remove(key);
            return null;
        }
        return perf;
    }

    private MachinePerf latestActivePerf(String machineId, long nowMs) {
        MachinePerf latest = null;
        Iterator<Map.Entry<String, Map<String, MachinePerf>>> it = machinePerf.entrySet().iterator();
        while (it.hasNext()) {
            Map<String, MachinePerf> byMachine = it.next().getValue();
            MachinePerf perf = byMachine.get(machineId);
            if (perf == null) continue;
            if (nowMs - perf.updatedAtMs > EWMA_STALE_MS) {
                byMachine.remove(machineId);
                if (byMachine.isEmpty()) it.remove();
                continue;
            }
            if (latest == null || perf.updatedAtMs >= latest.updatedAtMs) {
                latest = perf;
            }
        }
        return latest;
    }

    private double relativeCost(String machineId, String perfKey, double fastestEwma, long nowMs) {
        if (fastestEwma <= 0.0) return 1.0;
        MachinePerf perf = activePerf(machineId, perfKey, nowMs);
        if (perf == null) {
            // Unmeasured machines start optimistic (1.0) only after local machines are busy (probe-gated).
            return 1.0;
        }
        double ratio = perf.ewmaMsPerUnit / fastestEwma;
        return Math.max(1.0, Math.min(20.0, ratio));
    }

    private boolean shouldSkipSlowMachine(String candidateId, String perfKey, List<String> allOnlineMachineIds,
                                          Set<String> eligibleMachineIds,
                                          int remainingTasks, long nextTaskWorkUnits, long nowMs) {
        if (remainingTasks <= 0 || allOnlineMachineIds.size() <= 1) return false;
        MachinePerf candidate = activePerf(candidateId, perfKey, nowMs);
        if (candidate == null || candidate.samples < 1) return false;

        // Find the fastest currently active/eligible machine (never stall against a gated/CPU-blocked host).
        String fastestId = null;
        double fastestEwma = Double.POSITIVE_INFINITY;
        for (String id : allOnlineMachineIds) {
            if (id.equals(candidateId)) continue;
            if (!eligibleMachineIds.contains(id) && machineActive(id) <= 0) continue;
            MachinePerf p = activePerf(id, perfKey, nowMs);
            if (p != null && p.ewmaMsPerUnit < fastestEwma) {
                fastestEwma = p.ewmaMsPerUnit;
                fastestId = id;
            }
        }
        if (fastestId == null || !Double.isFinite(fastestEwma)) return false;
        if (candidate.ewmaMsPerUnit < fastestEwma * SLOW_MACHINE_THROTTLE_RATIO) return false;

        int fastCap = machineCapacity(fastestId);
        if (fastCap <= 0) return false;
        int fastActive = machineActive(fastestId);
        long unitWeight = Math.max(1L, nextTaskWorkUnits);
        double candidatePredictedMs = candidate.ewmaMsPerUnit * unitWeight;
        // Waves required for the fast machine alone to finish everything queued + its remaining in-flight load.
        double fastWaves = Math.ceil((remainingTasks + fastActive) / (double) fastCap);
        double fastPredictedDrainMs = fastWaves * fastestEwma * unitWeight;
        return candidatePredictedMs > fastPredictedDrainMs * TAIL_SKIP_SAFETY_FACTOR;
    }

    private WorkerInfo pickWorkerOnMachine(List<WorkerInfo> available, String chosen) {
        List<WorkerInfo> members = available.stream().filter(w -> machine(w).equals(chosen)).toList();
        if (policy == LoadBalancingPolicy.LEAST_LOADED) {
            double load = members.stream().mapToDouble(w -> (double) w.getActiveTasks() / w.getCapacity()).min().orElseThrow();
            members = members.stream().filter(w -> Math.abs((double) w.getActiveTasks() / w.getCapacity() - load) < 1e-9).toList();
        }
        String previous = lastWorker.getOrDefault(chosen, "");
        WorkerInfo worker = members.stream().filter(w -> w.getWorkerId().compareTo(previous) > 0).findFirst().orElse(members.get(0));
        lastWorker.put(chosen, worker.getWorkerId());
        return worker;
    }

    public synchronized WorkerInfo selectWorker() {
        return selectWorkerForQueue(Integer.MAX_VALUE, 1L, DEFAULT_PERF_KEY);
    }

    public synchronized WorkerInfo selectWorkerForQueue(int remainingTasks, long nextTaskWorkUnits) {
        return selectWorkerForQueue(remainingTasks, nextTaskWorkUnits, DEFAULT_PERF_KEY);
    }

    public synchronized WorkerInfo selectWorkerForQueue(int remainingTasks, long nextTaskWorkUnits, String perfKey) {
        List<WorkerInfo> available = registry.getAvailableWorkers().stream().filter(this::eligible)
            .sorted(Comparator.comparing(WorkerInfo::getWorkerId)).toList();
        if (available.isEmpty()) return null;

        long now = System.currentTimeMillis();
        String key = normalizePerfKey(perfKey);
        List<String> onlineMachineIds = registry.getAvailableWorkers().stream()
            .filter(w -> !w.paused && !w.quarantined && !isJarMismatch(w) && w.getStatus() != WorkerStatus.OFFLINE)
            .map(TaskScheduler::machine).distinct().sorted().toList();

        List<String> ids = available.stream().map(TaskScheduler::machine).distinct().sorted().toList();

        // Cold-start protection: when local machine(s) exist, never blindly split 50/50 onto an unmeasured remote
        // machine (e.g., Radmin VPN). Prefer idle local machines first, then allow at most 1 probe task on each
        // unmeasured remote machine while remaining queue has extra work to overlap.
        boolean hasAnyLocalOnline = onlineMachineIds.stream().anyMatch(id -> isLocalMachine(id, now));
        if (hasAnyLocalOnline) {
            boolean hasEligibleLocal = ids.stream().anyMatch(id -> isLocalMachine(id, now));
            boolean anyLocalBusy = onlineMachineIds.stream().anyMatch(id -> isLocalMachine(id, now) && machineActive(id) > 0);
            List<String> gated = new ArrayList<>(ids.size());
            for (String id : ids) {
                boolean remoteUnmeasured = !isLocalMachine(id, now) && activePerf(id, key, now) == null;
                if (remoteUnmeasured) {
                    if (hasEligibleLocal) continue;
                    if (machineActive(id) >= COLD_START_REMOTE_PROBES) continue;
                    if (remainingTasks <= 1 && anyLocalBusy) continue;
                }
                gated.add(id);
            }
            if (gated.isEmpty()) return null;
            ids = gated;
        }

        double fastestEwma = Double.POSITIVE_INFINITY;
        for (String id : onlineMachineIds) {
            MachinePerf p = activePerf(id, key, now);
            if (p != null && p.ewmaMsPerUnit < fastestEwma) {
                fastestEwma = p.ewmaMsPerUnit;
            }
        }
        final double baselineEwma = Double.isFinite(fastestEwma) ? fastestEwma : 0.0;

        // Avoid handing tail tasks to a much slower remote machine when fast machine(s) will drain faster alone.
        if (baselineEwma > 0.0 && remainingTasks < Integer.MAX_VALUE) {
            Set<String> eligibleMachineIds = new HashSet<>(ids);
            List<String> filtered = ids.stream()
                .filter(id -> !shouldSkipSlowMachine(id, key, onlineMachineIds, eligibleMachineIds, remainingTasks, nextTaskWorkUnits, now))
                .toList();
            if (filtered.isEmpty()) {
                return null; // Let the fast machine drain the remaining queue without creating a straggler tail.
            }
            ids = filtered;
        }

        final List<String> candidateIds = ids;
        double best;
        List<String> tied;
        if (baselineEwma > 0.0) {
            // Speed-weighted projected finish time: (active / capacity + 1/capacity) * relativeCost
            best = candidateIds.stream()
                .mapToDouble(id -> {
                    int cap = Math.max(1, machineCapacity(id));
                    double projectedLoad = (machineActive(id) + 1.0) / cap;
                    return projectedLoad * relativeCost(id, key, baselineEwma, now);
                }).min().orElseThrow();
            tied = candidateIds.stream()
                .filter(id -> {
                    int cap = Math.max(1, machineCapacity(id));
                    double score = ((machineActive(id) + 1.0) / cap) * relativeCost(id, key, baselineEwma, now);
                    return Math.abs(score - best) < 1e-9;
                }).toList();
        } else {
            best = candidateIds.stream().mapToDouble(id -> (double) machineActive(id) / machineCapacity(id)).min().orElseThrow();
            tied = candidateIds.stream().filter(id -> Math.abs((double) machineActive(id) / machineCapacity(id) - best) < 1e-9).toList();
        }

        String chosen = tied.stream().filter(id -> id.compareTo(lastMachine) > 0).findFirst().orElse(tied.get(0));
        lastMachine = chosen;
        return pickWorkerOnMachine(available, chosen);
    }

    /**
     * Atomically reserves a faster idle machine to run a speculative/hedged copy of an in-flight task
     * stuck on {@code stragglerMachineId} once {@code elapsedMs} exceeds the dynamic threshold.
     */
    public synchronized WorkerInfo reserveHedgeWorkerIfDue(String stragglerMachineId, String perfKey,
                                                          long taskWorkUnits, long elapsedMs,
                                                          long minDelayMs, long fallbackDelayMs) {
        if (stragglerMachineId == null || stragglerMachineId.isBlank()) return null;
        List<WorkerInfo> available = registry.getAvailableWorkers().stream().filter(this::eligible)
            .sorted(Comparator.comparing(WorkerInfo::getWorkerId)).toList();
        if (available.isEmpty()) return null;

        long now = System.currentTimeMillis();
        String key = normalizePerfKey(perfKey);
        boolean stragglerLocal = isLocalMachine(stragglerMachineId, now);
        MachinePerf stragglerPerf = activePerf(stragglerMachineId, key, now);
        long units = Math.max(1L, taskWorkUnits);

        List<String> eligibleMachineIds = available.stream().map(TaskScheduler::machine).distinct().sorted().toList();
        String bestMachine = null;
        double bestScore = Double.POSITIVE_INFINITY;
        boolean bestLocal = false;

        for (String candidateId : eligibleMachineIds) {
            if (candidateId.equals(stragglerMachineId)) continue;
            boolean candidateLocal = isLocalMachine(candidateId, now);
            MachinePerf candidatePerf = activePerf(candidateId, key, now);

            boolean eligibleForHedge;
            if (candidateLocal) {
                if (!stragglerLocal) {
                    // Local machine may always hedge a lagging remote task (unless measured significantly slower).
                    eligibleForHedge = candidatePerf == null || stragglerPerf == null
                        || candidatePerf.ewmaMsPerUnit * HEDGE_LOCAL_SPEEDUP_RATIO < stragglerPerf.ewmaMsPerUnit;
                } else {
                    // Local-to-local hedge only when candidate is strictly measured faster.
                    eligibleForHedge = candidatePerf != null && stragglerPerf != null
                        && candidatePerf.ewmaMsPerUnit * HEDGE_LOCAL_SPEEDUP_RATIO < stragglerPerf.ewmaMsPerUnit;
                }
            } else {
                // Remote machine may hedge another machine only when both are measured and remote is clearly faster.
                eligibleForHedge = candidatePerf != null && stragglerPerf != null
                    && candidatePerf.ewmaMsPerUnit * HEDGE_REMOTE_SPEEDUP_RATIO < stragglerPerf.ewmaMsPerUnit;
            }
            if (!eligibleForHedge) continue;

            long thresholdMs;
            if (candidatePerf != null) {
                long expectedMs = (long) Math.ceil(candidatePerf.ewmaMsPerUnit * units * HEDGE_EWMA_FACTOR);
                thresholdMs = Math.max(minDelayMs, expectedMs);
            } else if (candidateLocal && !stragglerLocal) {
                thresholdMs = Math.max(minDelayMs, fallbackDelayMs);
            } else {
                continue;
            }
            if (elapsedMs < thresholdMs) continue;

            int cap = Math.max(1, machineCapacity(candidateId));
            double loadFactor = (machineActive(candidateId) + 1.0) / cap;
            double score = candidatePerf != null ? loadFactor * candidatePerf.ewmaMsPerUnit : loadFactor * 1000.0;
            if (bestMachine == null
                || (candidateLocal && !bestLocal && Math.abs(score - bestScore) < 1e-6)
                || score < bestScore - 1e-9) {
                bestMachine = candidateId;
                bestScore = score;
                bestLocal = candidateLocal;
            }
        }

        if (bestMachine == null) return null;
        WorkerInfo worker = pickWorkerOnMachine(available, bestMachine);
        worker.incrementActiveTasks();
        reservedMachines.merge(machine(worker), 1, Integer::sum);
        return worker;
    }

    /** Selection and reservation share one lock across all jobs. */
    public synchronized WorkerInfo reserveWorker() {
        return reserveWorkerForQueue(Integer.MAX_VALUE, 1L, DEFAULT_PERF_KEY);
    }
    public synchronized WorkerInfo reserveWorkerForQueue(int remainingTasks, long nextTaskWorkUnits) {
        return reserveWorkerForQueue(remainingTasks, nextTaskWorkUnits, DEFAULT_PERF_KEY);
    }
    public synchronized WorkerInfo reserveWorkerForQueue(int remainingTasks, long nextTaskWorkUnits, String perfKey) {
        WorkerInfo worker = selectWorkerForQueue(remainingTasks, nextTaskWorkUnits, perfKey);
        if (worker != null) {
            worker.incrementActiveTasks();
            reservedMachines.merge(machine(worker), 1, Integer::sum);
        }
        return worker;
    }
    public synchronized void release(WorkerInfo worker) {
        worker.decrementActiveTasks();
        reservedMachines.computeIfPresent(machine(worker), (id, count) -> Math.max(0, count - 1));
    }
    public Message sendReservedTask(Task task, WorkerInfo target) throws IOException {
        Message request = Message.assignTask(target.getWorkerId(), task);
        request.masterSession = task.masterSession; request.workerSession = task.workerSession;
        // Retry an ambiguous delivery using the SAME attempt ID; the Worker deduplicates it.
        IOException failure = null;
        for (int i = 0; i < 2; i++) {
            try {
                Message reply = SocketMessenger.sendAndReceive(target.getHost(), target.getPort(), request, 15_000);
                if (reply == null || reply.protocolVersion != Message.CURRENT_VERSION
                    || !Objects.equals(reply.workerSession, task.workerSession)
                    || !Objects.equals(reply.masterSession, task.masterSession)) throw new IOException("Missing/incompatible task ACK");
                return reply;
            } catch (IOException e) { failure = e; }
        }
        throw failure;
    }
}
