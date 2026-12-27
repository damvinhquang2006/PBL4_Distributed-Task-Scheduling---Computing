package com.pbl4.master.service.cluster;

import com.pbl4.master.controller.MasterServer;

import com.fasterxml.jackson.core.type.TypeReference;
import com.pbl4.model.entity.Message;
import com.pbl4.model.enums.MessageType;
import com.pbl4.model.entity.WorkerInfo;
import com.pbl4.model.enums.WorkerStatus;
import com.pbl4.common.util.JsonUtils;
import com.pbl4.common.network.NetworkUtils;
import com.pbl4.common.network.SocketMessenger;
import com.pbl4.worker.registry.LocalActiveWorkerRegistry;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Coordinates one-shot bidirectional cluster linking:
 * 1) Push all active local workers on this machine to a remote (or local) Master.
 * 2) Pull all active workers running on a peer machine into this Master (via peer HTTP API with direct TCP fallback).
 */
public final class ClusterLinkService {
    private static final int DEFAULT_MASTER_PORT = 5000;
    private static final int DEFAULT_HTTP_PORT = 8080;
    private static final int DEFAULT_WAIT_TIMEOUT_MS = 8_000;
    private static final int MAX_WAIT_TIMEOUT_MS = 30_000;

    private final MasterServer masterServer;

    public ClusterLinkService(MasterServer masterServer) {
        this.masterServer = Objects.requireNonNull(masterServer);
    }

    public Map<String, Object> getNetworkInfo(int httpPort) {
        String computerName = System.getenv().getOrDefault("COMPUTERNAME",
                System.getenv().getOrDefault("HOSTNAME", "local-machine"));
        List<Map<String, Object>> activeLocal = discoverLocalActiveWorkers();
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("computerName", computerName);
        resp.put("radminAddress", NetworkUtils.findRadminAddress());
        resp.put("preferredAddress", NetworkUtils.findPreferredExternalAddress());
        resp.put("interfaces", NetworkUtils.listLocalIPv4Interfaces());
        resp.put("masterPort", masterServer.getActualPort());
        resp.put("httpPort", httpPort);
        resp.put("running", masterServer.isRunning());
        resp.put("jarSha256", masterServer.getJarSha256());
        resp.put("activeLocalWorkerCount", activeLocal.size());
        resp.put("activeLocalWorkers", activeLocal);
        return resp;
    }

    public List<Map<String, Object>> discoverLocalActiveWorkers() {
        Path activeDir = masterServer.getActiveWorkersDirectory();
        Map<Integer, Map<String, Object>> byPort = new LinkedHashMap<>();

        for (LocalActiveWorkerRegistry.ActiveWorkerEntry entry : LocalActiveWorkerRegistry.discoverLive(activeDir)) {
            Map<String, Object> row = entry.toMap();
            row.put("source", "ACTIVE_REGISTRY");
            byPort.put(entry.port, row);
        }

        if (byPort.isEmpty()) {
            Set<String> localIps = NetworkUtils.localAddresses();
            for (WorkerInfo w : masterServer.getRegistry().getAllWorkers()) {
                if (w.getStatus() == WorkerStatus.OFFLINE) continue;
                if (!localIps.contains(w.getHost())) continue;
                byPort.putIfAbsent(w.getPort(), workerInfoToLocalRow(w));
            }
        }

        List<Map<String, Object>> rows = new ArrayList<>(byPort.values());
        rows.sort(Comparator.comparingInt(r -> ((Number) r.get("port")).intValue()));
        return rows;
    }

    public Map<String, Object> retargetLocalWorkers(String masterHost, Integer masterPort, String workerHost,
                                                    Collection<Integer> explicitPorts, boolean toLocal) {
        String targetMasterHost;
        int targetMasterPort;
        String requestedWorkerHost;

        if (toLocal || "local".equalsIgnoreCase(masterHost == null ? "" : masterHost.strip())) {
            if (!masterServer.isTcpListening()) {
                throw new LocalWorkerManager.MasterNotRunningException("Master cuc bo chua san sang (TCP port chua mo).");
            }
            targetMasterHost = "127.0.0.1";
            targetMasterPort = (masterPort != null && masterPort >= 1 && masterPort <= 65535)
                    ? masterPort
                    : masterServer.getActualPort();
            requestedWorkerHost = "127.0.0.1";
        } else {
            if (masterHost == null || masterHost.isBlank()) {
                throw new IllegalArgumentException("masterHost is required (or set toLocal=true)");
            }
            targetMasterHost = masterHost.strip();
            validateNonWildcardHost(targetMasterHost, "masterHost");
            targetMasterPort = (masterPort == null || masterPort <= 0) ? DEFAULT_MASTER_PORT : masterPort;
            if (targetMasterPort < 1 || targetMasterPort > 65535) {
                throw new IllegalArgumentException("masterPort must be between 1 and 65535");
            }
            if (!NetworkUtils.testTcpReachable(targetMasterHost, targetMasterPort, 2500)) {
                throw new IllegalStateException(
                        "Khong the ket noi TCP toi Master " + targetMasterHost + ":" + targetMasterPort
                                + ". Kiem tra Master A da chay, Radmin VPN da ket noi va Windows Firewall da mo cong "
                                + targetMasterPort + ".");
            }
            if (workerHost != null && !workerHost.isBlank()
                    && !"auto".equalsIgnoreCase(workerHost.strip())
                    && !"0.0.0.0".equals(workerHost.strip())
                    && NetworkUtils.isLocalAddress(workerHost.strip())) {
                requestedWorkerHost = workerHost.strip();
            } else {
                requestedWorkerHost = NetworkUtils.resolveLocalAddressForTarget(targetMasterHost, targetMasterPort);
            }
        }

        Map<Integer, Map<String, Object>> discoveredByPort = new LinkedHashMap<>();
        for (Map<String, Object> row : discoverLocalActiveWorkers()) {
            int port = ((Number) row.get("port")).intValue();
            discoveredByPort.put(port, row);
        }
        if (explicitPorts != null) {
            for (Integer port : explicitPorts) {
                if (port != null && port >= 1 && port <= 65535) {
                    discoveredByPort.putIfAbsent(port, Map.of("port", port, "source", "EXPLICIT_PORT"));
                }
            }
        }

        List<Integer> targetPorts = new ArrayList<>(new TreeSet<>(discoveredByPort.keySet()));
        boolean pointingToThisMaster = NetworkUtils.isLocalAddress(targetMasterHost)
                && targetMasterPort == masterServer.getActualPort();

        List<Map<String, Object>> retargetedWorkers = new ArrayList<>();
        List<String> retargetedWorkerIds = new ArrayList<>();
        List<Map<String, Object>> failures = new ArrayList<>();

        if (!targetPorts.isEmpty()) {
            ExecutorService pool = Executors.newFixedThreadPool(Math.min(16, targetPorts.size()));
            try {
                List<Future<Map<String, Object>>> futures = new ArrayList<>(targetPorts.size());
                for (int port : targetPorts) {
                    futures.add(pool.submit(() -> sendRetargetTcp("127.0.0.1", port, targetMasterHost, targetMasterPort, requestedWorkerHost, 2500)));
                }
                for (int i = 0; i < targetPorts.size(); i++) {
                    int port = targetPorts.get(i);
                    try {
                        Map<String, Object> outcome = futures.get(i).get();
                        if (Boolean.TRUE.equals(outcome.get("ok"))) {
                            retargetedWorkers.add(outcome);
                            Object wid = outcome.get("workerId");
                            if (wid instanceof String s && !s.isBlank()) {
                                retargetedWorkerIds.add(s);
                            }
                        } else {
                            failures.add(outcome);
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        failures.add(Map.of("port", port, "error", "Interrupted"));
                        break;
                    } catch (ExecutionException e) {
                        failures.add(Map.of("port", port, "error", String.valueOf(e.getCause())));
                    }
                }
            } finally {
                pool.shutdownNow();
            }
        }

        int connectedLocallyCount = 0;
        if (!pointingToThisMaster && !retargetedWorkerIds.isEmpty()) {
            masterServer.getRegistry().markWorkersOffline(retargetedWorkerIds);
        } else if (pointingToThisMaster && !retargetedWorkerIds.isEmpty()) {
            connectedLocallyCount = waitForWorkersOnline(retargetedWorkerIds, 6_000).size();
        }

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("success", !retargetedWorkers.isEmpty());
        resp.put("direction", pointingToThisMaster ? "RECONNECT_LOCAL" : "LOCAL_PUSH_TO_MASTER");
        resp.put("masterHost", targetMasterHost);
        resp.put("masterPort", targetMasterPort);
        resp.put("workerHost", requestedWorkerHost);
        resp.put("jarSha256", masterServer.getJarSha256());
        resp.put("pointingToThisMaster", pointingToThisMaster);
        resp.put("discoveredCount", targetPorts.size());
        resp.put("retargetedCount", retargetedWorkers.size());
        resp.put("failedCount", failures.size());
        if (pointingToThisMaster) {
            resp.put("connectedCount", connectedLocallyCount);
        }
        resp.put("retargetedWorkerIds", retargetedWorkerIds);
        resp.put("workers", retargetedWorkers);
        resp.put("failures", failures);
        if (targetPorts.isEmpty()) {
            resp.put("message", "Khong tim thay Worker nao dang hoat dong tren may nay.");
        }
        return resp;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> connectPeerWorkers(String peerHost, Integer peerHttpPort, String masterHost,
                                                  Collection<Integer> peerWorkerPorts, Integer waitTimeoutMs) {
        if (!masterServer.isTcpListening()) {
            throw new LocalWorkerManager.MasterNotRunningException("Master TCP server is not running");
        }
        if (peerHost == null || peerHost.isBlank()) {
            throw new IllegalArgumentException("peerHost is required");
        }
        String targetPeerHost = peerHost.strip();
        validateNonWildcardHost(targetPeerHost, "peerHost");

        int targetPeerHttpPort = (peerHttpPort == null || peerHttpPort <= 0) ? DEFAULT_HTTP_PORT : peerHttpPort;
        if (targetPeerHttpPort < 1 || targetPeerHttpPort > 65535) {
            throw new IllegalArgumentException("peerHttpPort must be between 1 and 65535");
        }
        int thisMasterPort = masterServer.getActualPort();
        int timeoutMs = (waitTimeoutMs == null || waitTimeoutMs <= 0)
                ? DEFAULT_WAIT_TIMEOUT_MS
                : Math.min(MAX_WAIT_TIMEOUT_MS, Math.max(1000, waitTimeoutMs));

        String effectiveMasterHost;
        if (masterHost != null && !masterHost.isBlank()
                && !"auto".equalsIgnoreCase(masterHost.strip())
                && !"0.0.0.0".equals(masterHost.strip())) {
            effectiveMasterHost = masterHost.strip();
            validateNonWildcardHost(effectiveMasterHost, "masterHost");
        } else {
            effectiveMasterHost = NetworkUtils.resolveLocalAddressForTarget(targetPeerHost, targetPeerHttpPort);
        }

        List<String> warnings = new ArrayList<>();
        List<Map<String, Object>> retargetedWorkers = new ArrayList<>();
        List<String> retargetedWorkerIds = new ArrayList<>();
        List<Map<String, Object>> failures = new ArrayList<>();
        String discoveryMode = "PEER_HTTP_API";
        String peerHttpError = null;
        String peerJarSha256 = null;
        int discoveredCount = 0;

        boolean hasExplicitPorts = peerWorkerPorts != null && !peerWorkerPorts.isEmpty();

        // 1. Primary path: ask Peer Master HTTP API to retarget all active local workers on Machine B
        boolean peerHttpSucceeded = false;
        try {
            Map<String, Object> reqBody = new LinkedHashMap<>();
            reqBody.put("masterHost", effectiveMasterHost);
            reqBody.put("masterPort", thisMasterPort);
            reqBody.put("workerHost", targetPeerHost);
            if (hasExplicitPorts) {
                reqBody.put("ports", new ArrayList<>(peerWorkerPorts));
            }
            HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
            HttpRequest req = HttpRequest.newBuilder(
                            URI.create("http://" + targetPeerHost + ":" + targetPeerHttpPort + "/api/workers/retarget"))
                    .timeout(Duration.ofSeconds(8))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(JsonUtils.toJson(reqBody)))
                    .build();
            HttpResponse<String> response = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() >= 200 && response.statusCode() < 300) {
                Map<String, Object> peerResp = JsonUtils.getMapper().readValue(response.body(), new TypeReference<>() {});
                peerHttpSucceeded = true;
                Object sha = peerResp.get("jarSha256");
                if (sha instanceof String s && !s.isBlank()) {
                    peerJarSha256 = s;
                }
                discoveredCount = ((Number) peerResp.getOrDefault("discoveredCount", 0)).intValue();
                Object workersObj = peerResp.get("workers");
                if (workersObj instanceof List<?> list) {
                    for (Object item : list) {
                        if (item instanceof Map<?, ?> m) {
                            Map<String, Object> copy = (Map<String, Object>) m;
                            retargetedWorkers.add(copy);
                            Object wid = copy.get("workerId");
                            if (wid instanceof String s && !s.isBlank()) {
                                retargetedWorkerIds.add(s);
                            }
                        }
                    }
                }
                Object failObj = peerResp.get("failures");
                if (failObj instanceof List<?> list) {
                    for (Object item : list) {
                        if (item instanceof Map<?, ?> m) {
                            failures.add((Map<String, Object>) m);
                        }
                    }
                }
            } else {
                peerHttpError = "Peer HTTP " + response.statusCode() + ": " + response.body();
            }
        } catch (Exception e) {
            peerHttpError = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        }

        // 2. Fallback path: direct TCP RETARGET_MASTER from Master A -> Machine B worker ports
        if (!peerHttpSucceeded || (retargetedWorkers.isEmpty() && hasExplicitPorts)) {
            discoveryMode = peerHttpSucceeded ? "PEER_HTTP_API+DIRECT_TCP" : "DIRECT_WORKER_TCP";
            List<Integer> portsToProbe = buildDirectProbePortList(peerWorkerPorts);
            List<Map<String, Object>> directResults = retargetPeerPortsDirectly(
                    targetPeerHost, portsToProbe, effectiveMasterHost, thisMasterPort);
            for (Map<String, Object> row : directResults) {
                Object wid = row.get("workerId");
                if (wid instanceof String s && !s.isBlank() && !retargetedWorkerIds.contains(s)) {
                    retargetedWorkerIds.add(s);
                    retargetedWorkers.add(row);
                }
            }
            discoveredCount = Math.max(discoveredCount, retargetedWorkers.size());
        }

        Boolean jarMatches = null;
        if (peerJarSha256 != null && masterServer.getJarSha256() != null) {
            jarMatches = peerJarSha256.equals(masterServer.getJarSha256());
            if (!jarMatches) {
                warnings.add("Canh bao: JAR SHA256 cua may " + targetPeerHost
                        + " khac voi Master hien tai. Nen dong bo cung file JAR giua 2 may.");
            }
        }

        // 3. Wait for full two-way registration on THIS Master (Worker B -> Master A:5000 + Master A -> Worker B PING/PONG)
        Set<String> connectedSet = waitForWorkersOnline(retargetedWorkerIds, timeoutMs);
        List<String> connectedWorkerIds = new ArrayList<>();
        List<String> pendingWorkerIds = new ArrayList<>();
        List<Map<String, Object>> connectedWorkers = new ArrayList<>();

        for (String wid : retargetedWorkerIds) {
            if (connectedSet.contains(wid)) {
                connectedWorkerIds.add(wid);
                WorkerInfo info = masterServer.getRegistry().getWorker(wid);
                if (info != null) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("workerId", info.getWorkerId());
                    row.put("displayName", masterServer.resolveWorkerDisplayName(info.getWorkerId()));
                    row.put("machineId", info.machineId);
                    row.put("machineName", info.machineName);
                    row.put("host", info.getHost());
                    row.put("port", info.getPort());
                    row.put("status", info.getStatus().name());
                    row.put("paused", info.paused);
                    connectedWorkers.add(row);
                }
            } else {
                pendingWorkerIds.add(wid);
            }
        }

        String diagnosticHint = null;
        if (retargetedWorkers.isEmpty()) {
            diagnosticHint = "Khong tim thay Worker nao dang hoat dong tren may " + targetPeerHost
                    + ". Hay dam bao may B da chay .\\scripts\\run-all.ps1 (hoac start-lan-workers.ps1), "
                    + "da ket noi Radmin VPN va mo Firewall cong " + targetPeerHttpPort + " / 5101-5264 tren may B.";
        } else if (!pendingWorkerIds.isEmpty()) {
            diagnosticHint = "Da gui lenh ket noi toi " + retargetedWorkers.size() + " Worker tren " + targetPeerHost
                    + " nhung moi co " + connectedWorkerIds.size() + " Worker dang ky thanh cong. "
                    + "Kiem tra Windows Firewall hai chieu: cong TCP " + thisMasterPort + " tren Master (" + effectiveMasterHost
                    + ") va cong Worker tren may " + targetPeerHost + ".";
        }

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("success", !connectedWorkerIds.isEmpty());
        resp.put("allConnected", !retargetedWorkerIds.isEmpty() && pendingWorkerIds.isEmpty());
        resp.put("direction", "MASTER_PULL_PEER");
        resp.put("masterHost", effectiveMasterHost);
        resp.put("masterPort", thisMasterPort);
        resp.put("peerHost", targetPeerHost);
        resp.put("peerHttpPort", targetPeerHttpPort);
        resp.put("discoveryMode", discoveryMode);
        if (peerHttpError != null) {
            resp.put("peerHttpError", peerHttpError);
        }
        resp.put("discoveredCount", discoveredCount);
        resp.put("retargetedCount", retargetedWorkerIds.size());
        resp.put("connectedCount", connectedWorkerIds.size());
        resp.put("connectedWorkerIds", connectedWorkerIds);
        resp.put("pendingWorkerIds", pendingWorkerIds);
        resp.put("connectedWorkers", connectedWorkers);
        resp.put("jarMatches", jarMatches);
        resp.put("warnings", warnings);
        resp.put("failures", failures);
        if (diagnosticHint != null) {
            resp.put("diagnosticHint", diagnosticHint);
        }
        return resp;
    }

    private Set<String> waitForWorkersOnline(List<String> expectedWorkerIds, int timeoutMs) {
        if (expectedWorkerIds == null || expectedWorkerIds.isEmpty()) {
            return Collections.emptySet();
        }
        Set<String> targetIds = new LinkedHashSet<>(expectedWorkerIds);
        long deadline = System.currentTimeMillis() + timeoutMs;
        Set<String> online = new LinkedHashSet<>();
        while (System.currentTimeMillis() < deadline) {
            online.clear();
            for (String wid : targetIds) {
                WorkerInfo info = masterServer.getRegistry().getWorker(wid);
                if (info != null && info.getStatus() != WorkerStatus.OFFLINE) {
                    online.add(wid);
                }
            }
            if (online.size() == targetIds.size()) {
                return online;
            }
            try {
                Thread.sleep(60);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        online.clear();
        for (String wid : targetIds) {
            WorkerInfo info = masterServer.getRegistry().getWorker(wid);
            if (info != null && info.getStatus() != WorkerStatus.OFFLINE) {
                online.add(wid);
            }
        }
        return online;
    }

    private List<Map<String, Object>> retargetPeerPortsDirectly(String peerHost, List<Integer> ports,
                                                                String targetMasterHost, int targetMasterPort) {
        if (ports.isEmpty()) return List.of();
        int threads = Math.min(32, ports.size());
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        List<Map<String, Object>> retargeted = new ArrayList<>();
        try {
            List<Callable<Map<String, Object>>> tasks = new ArrayList<>(ports.size());
            for (int port : ports) {
                tasks.add(() -> {
                    if (!NetworkUtils.testTcpReachable(peerHost, port, 400)) {
                        return null;
                    }
                    Map<String, Object> outcome = sendRetargetTcp(peerHost, port, targetMasterHost, targetMasterPort, peerHost, 2000);
                    return Boolean.TRUE.equals(outcome.get("ok")) ? outcome : null;
                });
            }
            List<Future<Map<String, Object>>> futures = pool.invokeAll(tasks);
            for (Future<Map<String, Object>> f : futures) {
                try {
                    Map<String, Object> row = f.get();
                    if (row != null) retargeted.add(row);
                } catch (ExecutionException ignored) {
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            pool.shutdownNow();
        }
        retargeted.sort(Comparator.comparingInt(r -> ((Number) r.getOrDefault("port", 0)).intValue()));
        return retargeted;
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> sendRetargetTcp(String workerConnectHost, int workerPort,
                                                      String targetMasterHost, int targetMasterPort,
                                                      String advertisedWorkerHost, int timeoutMs) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("port", workerPort);
        try {
            Message req = Message.retargetMaster(targetMasterHost, targetMasterPort, advertisedWorkerHost);
            Message ack = SocketMessenger.sendAndReceive(workerConnectHost, workerPort, req, timeoutMs);
            if (ack == null) {
                out.put("ok", false);
                out.put("error", "No response from worker on port " + workerPort);
                return out;
            }
            if (ack.protocolVersion != Message.CURRENT_VERSION) {
                out.put("ok", false);
                out.put("error", "Incompatible protocol version: " + ack.protocolVersion);
                return out;
            }
            if (ack.getType() != MessageType.RETARGET_ACK) {
                out.put("ok", false);
                out.put("error", ack.getContent() != null ? ack.getContent() : ("Rejected: " + ack.getType()));
                return out;
            }
            if (ack.getContent() != null && !ack.getContent().isBlank()) {
                Map<String, Object> details = JsonUtils.fromJson(ack.getContent(), Map.class);
                out.putAll(details);
            }
            out.put("ok", true);
            return out;
        } catch (Exception e) {
            out.put("ok", false);
            out.put("error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            return out;
        }
    }

    private static List<Integer> buildDirectProbePortList(Collection<Integer> explicitPorts) {
        Set<Integer> ports = new TreeSet<>();
        if (explicitPorts != null && !explicitPorts.isEmpty()) {
            for (Integer p : explicitPorts) {
                if (p != null && p >= 1 && p <= 65535) ports.add(p);
            }
            return new ArrayList<>(ports);
        }
        for (int p = 5101; p <= 5150; p++) ports.add(p);
        for (int p = 5201; p <= 5232; p++) ports.add(p);
        return new ArrayList<>(ports);
    }

    private static Map<String, Object> workerInfoToLocalRow(WorkerInfo w) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("workerId", w.getWorkerId());
        row.put("machineId", w.machineId);
        row.put("machineName", w.machineName);
        row.put("host", w.getHost());
        row.put("port", w.getPort());
        row.put("source", "MASTER_REGISTRY");
        return row;
    }

    private static void validateNonWildcardHost(String host, String fieldName) {
        try {
            InetAddress addr = InetAddress.getByName(host);
            if (addr.isAnyLocalAddress()) {
                throw new IllegalArgumentException(fieldName + " cannot be a wildcard address (0.0.0.0)");
            }
        } catch (IOException e) {
            throw new IllegalArgumentException("Invalid " + fieldName + ": " + host, e);
        }
    }
}
