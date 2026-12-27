package com.pbl4.app;

import com.fasterxml.jackson.core.type.TypeReference;
import com.pbl4.common.util.JsonUtils;
import com.pbl4.common.network.NetworkUtils;
import com.pbl4.master.service.cluster.ClusterLinkService;
import com.pbl4.worker.registry.LocalActiveWorkerRegistry;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * CLI tool used by scripts/connect-workers.ps1 to connect all active workers
 * in one shot either:
 *   - Push mode (--to-master <IP_A>): all active workers on THIS machine connect to Master A.
 *   - Pull mode (--from-peer <IP_B>): THIS Master pulls all active workers from Machine B.
 *   - Local mode (--local): reconnect all active workers on THIS machine back to THIS local Master.
 */
public final class ClusterConnectorCli {
    private ClusterConnectorCli() {
    }

    public static void main(String[] args) throws Exception {
        String toMaster = null;
        String fromPeer = null;
        boolean toLocal = false;
        boolean jsonOut = false;
        int masterPort = 5000;
        int masterHttpPort = 8080;
        int localHttpPort = 8080;
        int peerHttpPort = 8080;
        int waitSeconds = 10;
        String workerHost = "auto";
        String masterHost = "auto";
        String portsSpec = null;

        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--local" -> toLocal = true;
                case "--json" -> jsonOut = true;
                case "--to-master" -> toMaster = nextArg(args, ++i, "--to-master");
                case "--from-peer" -> fromPeer = nextArg(args, ++i, "--from-peer");
                case "--masterPort" -> masterPort = Integer.parseInt(nextArg(args, ++i, "--masterPort"));
                case "--masterHttpPort" -> masterHttpPort = Integer.parseInt(nextArg(args, ++i, "--masterHttpPort"));
                case "--localHttpPort" -> localHttpPort = Integer.parseInt(nextArg(args, ++i, "--localHttpPort"));
                case "--peerHttpPort" -> peerHttpPort = Integer.parseInt(nextArg(args, ++i, "--peerHttpPort"));
                case "--waitSeconds" -> waitSeconds = Integer.parseInt(nextArg(args, ++i, "--waitSeconds"));
                case "--workerHost" -> workerHost = nextArg(args, ++i, "--workerHost");
                case "--masterHost" -> masterHost = nextArg(args, ++i, "--masterHost");
                case "--ports" -> portsSpec = nextArg(args, ++i, "--ports");
                default -> throw new IllegalArgumentException("Unknown option: " + args[i]);
            }
        }

        List<Integer> explicitPorts = parsePorts(portsSpec);
        int modes = (toMaster != null ? 1 : 0) + (fromPeer != null ? 1 : 0) + (toLocal ? 1 : 0);
        if (modes != 1) {
            System.err.println("Usage: ClusterConnectorCli (--to-master <IP_A> | --from-peer <IP_B> | --local) [options]");
            System.exit(2);
            return;
        }

        Map<String, Object> result;
        if (fromPeer != null) {
            result = runPullFromPeer(fromPeer, peerHttpPort, localHttpPort, masterHost, explicitPorts, waitSeconds);
        } else if (toLocal) {
            result = runPushToMaster("127.0.0.1", masterPort, localHttpPort, localHttpPort, "127.0.0.1", explicitPorts, waitSeconds, true);
        } else {
            result = runPushToMaster(toMaster, masterPort, masterHttpPort, localHttpPort, workerHost, explicitPorts, waitSeconds, false);
        }

        if (jsonOut) {
            System.out.println(JsonUtils.toJson(result));
        } else {
            printHumanSummary(result);
        }

        boolean ok = Boolean.TRUE.equals(result.get("success"));
        System.exit(ok ? 0 : 1);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> runPullFromPeer(String peerHost, int peerHttpPort, int localHttpPort,
                                                       String masterHost, List<Integer> explicitPorts, int waitSeconds) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("peerHost", peerHost);
        body.put("peerHttpPort", peerHttpPort);
        body.put("masterHost", masterHost);
        body.put("waitTimeoutMs", Math.max(2, waitSeconds) * 1000);
        if (!explicitPorts.isEmpty()) {
            body.put("peerWorkerPorts", explicitPorts);
        }
        try {
            HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
            HttpRequest req = HttpRequest.newBuilder(
                            URI.create("http://127.0.0.1:" + localHttpPort + "/api/peer/connect"))
                    .timeout(Duration.ofSeconds(Math.max(15, waitSeconds + 10)))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(JsonUtils.toJson(body)))
                    .build();
            HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
            Map<String, Object> parsed = JsonUtils.getMapper().readValue(resp.body(), new TypeReference<>() {});
            if (resp.statusCode() >= 400 && !parsed.containsKey("success")) {
                parsed.put("success", false);
            }
            return parsed;
        } catch (Exception e) {
            Map<String, Object> err = new LinkedHashMap<>();
            err.put("success", false);
            err.put("direction", "MASTER_PULL_PEER");
            err.put("peerHost", peerHost);
            err.put("error", "Khong the goi Master API cuc bo tai http://127.0.0.1:" + localHttpPort
                    + ". Hay chay .\\scripts\\run-all.ps1 tren may Master truoc. Chi tiet: " + e.getMessage());
            return err;
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> runPushToMaster(String masterHost, int masterPort, int masterHttpPort,
                                                       int localHttpPort, String workerHost,
                                                       List<Integer> explicitPorts, int waitSeconds, boolean toLocal) {
        Map<String, Object> result = null;

        // 1. Prefer calling this machine's local Master HTTP API so local Master cleanly marks migrated workers offline
        try {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("toLocal", toLocal);
            body.put("masterHost", masterHost);
            body.put("masterPort", masterPort);
            body.put("workerHost", workerHost);
            if (!explicitPorts.isEmpty()) {
                body.put("ports", explicitPorts);
            }
            HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
            HttpRequest req = HttpRequest.newBuilder(
                            URI.create("http://127.0.0.1:" + localHttpPort + "/api/workers/retarget"))
                    .timeout(Duration.ofSeconds(12))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(JsonUtils.toJson(body)))
                    .build();
            HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
            Map<String, Object> parsed = JsonUtils.getMapper().readValue(resp.body(), new TypeReference<>() {});
            if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                result = parsed;
            } else if (resp.statusCode() == 400 || resp.statusCode() == 409 || resp.statusCode() == 502) {
                parsed.putIfAbsent("success", false);
                return parsed;
            }
        } catch (Exception ignored) {
            // Local Master HTTP API is not running; fall back to direct local active worker registry.
        }

        // 2. Fallback when this machine only runs Workers (no local Master HTTP API)
        if (result == null) {
            result = directLocalRetarget(masterHost, masterPort, workerHost, explicitPorts, toLocal);
        }

        if (!Boolean.TRUE.equals(result.get("success"))) {
            return result;
        }

        // 3. Verify two-way registration on target Master HTTP API (if reachable)
        List<String> retargetedIds = new ArrayList<>();
        Object idsObj = result.get("retargetedWorkerIds");
        if (idsObj instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof String s && !s.isBlank()) retargetedIds.add(s);
            }
        }
        String effectiveMasterHost = String.valueOf(result.getOrDefault("masterHost", masterHost));
        int effectiveMasterPort = ((Number) result.getOrDefault("masterPort", masterPort)).intValue();
        int verifyHttpPort = toLocal ? localHttpPort : masterHttpPort;

        if (!retargetedIds.isEmpty()) {
            Map<String, Object> verification = waitForRemoteMasterRegistration(
                    effectiveMasterHost, verifyHttpPort, retargetedIds, Math.max(2, waitSeconds) * 1000L);
            if (Boolean.TRUE.equals(verification.get("httpReachable"))) {
                List<String> connected = (List<String>) verification.get("connectedWorkerIds");
                List<String> pending = (List<String>) verification.get("pendingWorkerIds");
                result.put("verifiedOnMaster", true);
                result.put("connectedCount", connected.size());
                result.put("connectedWorkerIds", connected);
                result.put("pendingWorkerIds", pending);
                result.put("allConnected", pending.isEmpty() && !connected.isEmpty());
                result.put("masterTotalWorkers", verification.get("masterTotalWorkers"));
                result.put("masterConnectedWorkers", verification.get("masterConnectedWorkers"));
                if (connected.isEmpty()) {
                    result.put("success", false);
                    result.put("diagnosticHint",
                            "Da gui lenh chuyen huong cho " + retargetedIds.size() + " Worker nhung Master "
                                    + effectiveMasterHost + ":" + effectiveMasterPort
                                    + " chua xac nhan dang ky. Kiem tra Windows Firewall chieu nguoc (tu Master "
                                    + effectiveMasterHost + " toi cong Worker cua may nay).");
                } else if (!pending.isEmpty()) {
                    result.put("diagnosticHint",
                            "Co " + connected.size() + "/" + retargetedIds.size() + " Worker da dang ky. "
                                    + "Cac Worker chua ket noi: " + String.join(", ", pending)
                                    + ". Kiem tra Windows Firewall cho dai cong Worker cua may nay.");
                }
            } else {
                result.put("verifiedOnMaster", false);
                result.put("verificationNote",
                        "Da gui lenh RETARGET_MASTER thanh cong cho " + retargetedIds.size()
                                + " Worker (khong doc duoc HTTP API Master tai http://" + effectiveMasterHost + ":"
                                + verifyHttpPort + " de doi chieu tu dong).");
            }
        }
        return result;
    }

    private static Map<String, Object> directLocalRetarget(String masterHost, int masterPort, String workerHost,
                                                           List<Integer> explicitPorts, boolean toLocal) {
        String targetHost = toLocal ? "127.0.0.1" : masterHost.strip();
        if (!NetworkUtils.testTcpReachable(targetHost, masterPort, 2500)) {
            Map<String, Object> err = new LinkedHashMap<>();
            err.put("success", false);
            err.put("direction", toLocal ? "RECONNECT_LOCAL" : "LOCAL_PUSH_TO_MASTER");
            err.put("error", "Khong the ket noi TCP toi Master " + targetHost + ":" + masterPort
                    + ". Kiem tra Master da chay va Firewall da mo cong " + masterPort + ".");
            return err;
        }
        String effectiveWorkerHost = (toLocal)
                ? "127.0.0.1"
                : (workerHost != null && !workerHost.isBlank() && !"auto".equalsIgnoreCase(workerHost)
                ? workerHost.strip()
                : NetworkUtils.resolveLocalAddressForTarget(targetHost, masterPort));

        Set<Integer> ports = new TreeSet<>(explicitPorts);
        Path dir = LocalActiveWorkerRegistry.defaultDirectory();
        for (LocalActiveWorkerRegistry.ActiveWorkerEntry entry : LocalActiveWorkerRegistry.discoverLive(dir)) {
            ports.add(entry.port);
        }
        List<Integer> portList = new ArrayList<>(ports);
        List<Map<String, Object>> workers = new ArrayList<>();
        List<String> workerIds = new ArrayList<>();
        List<Map<String, Object>> failures = new ArrayList<>();

        if (!portList.isEmpty()) {
            ExecutorService pool = Executors.newFixedThreadPool(Math.min(16, portList.size()));
            try {
                List<Future<Map<String, Object>>> futures = new ArrayList<>();
                for (int p : portList) {
                    futures.add(pool.submit(() -> ClusterLinkService.sendRetargetTcp("127.0.0.1", p, targetHost, masterPort, effectiveWorkerHost, 2500)));
                }
                for (int i = 0; i < portList.size(); i++) {
                    Map<String, Object> row = futures.get(i).get();
                    if (Boolean.TRUE.equals(row.get("ok"))) {
                        workers.add(row);
                        Object wid = row.get("workerId");
                        if (wid instanceof String s && !s.isBlank()) workerIds.add(s);
                    } else {
                        failures.add(row);
                    }
                }
            } catch (Exception e) {
                failures.add(Map.of("error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            } finally {
                pool.shutdownNow();
            }
        }

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("success", !workers.isEmpty());
        resp.put("direction", toLocal ? "RECONNECT_LOCAL" : "LOCAL_PUSH_TO_MASTER");
        resp.put("masterHost", targetHost);
        resp.put("masterPort", masterPort);
        resp.put("workerHost", effectiveWorkerHost);
        resp.put("discoveredCount", portList.size());
        resp.put("retargetedCount", workers.size());
        resp.put("failedCount", failures.size());
        resp.put("retargetedWorkerIds", workerIds);
        resp.put("workers", workers);
        resp.put("failures", failures);
        if (portList.isEmpty()) {
            resp.put("error", "Khong tim thay Worker nao dang hoat dong tren may nay. Hay chay .\\scripts\\run-all.ps1 truoc.");
        }
        return resp;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> waitForRemoteMasterRegistration(String masterHost, int masterHttpPort,
                                                                       List<String> expectedIds, long timeoutMs) {
        Map<String, Object> info = new LinkedHashMap<>();
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
        URI uri = URI.create("http://" + masterHost + ":" + masterHttpPort + "/api/cluster");
        long deadline = System.currentTimeMillis() + timeoutMs;
        boolean httpReachable = false;
        Set<String> connected = new LinkedHashSet<>();
        Object totalWorkers = null;
        Object connectedWorkers = null;

        while (System.currentTimeMillis() < deadline) {
            try {
                HttpRequest req = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(2)).GET().build();
                HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
                if (resp.statusCode() == 200) {
                    httpReachable = true;
                    Map<String, Object> snap = JsonUtils.getMapper().readValue(resp.body(), new TypeReference<>() {});
                    totalWorkers = snap.get("totalWorkers");
                    connectedWorkers = snap.get("connectedWorkers");
                    connected.clear();
                    Object workersObj = snap.get("workers");
                    if (workersObj instanceof List<?> list) {
                        for (Object item : list) {
                            if (item instanceof Map<?, ?> row) {
                                String wid = String.valueOf(row.get("workerId"));
                                boolean isOnline = !"OFFLINE".equalsIgnoreCase(String.valueOf(row.get("status")));
                                if (isOnline && expectedIds.contains(wid)) {
                                    connected.add(wid);
                                }
                            }
                        }
                    }
                    if (connected.size() == expectedIds.size()) {
                        break;
                    }
                }
            } catch (Exception ignored) {
                if (!httpReachable) {
                    // Retry briefly in case Master HTTP is slow, otherwise exit after a couple tries
                }
            }
            try {
                Thread.sleep(150);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }

        List<String> connectedList = new ArrayList<>();
        List<String> pendingList = new ArrayList<>();
        for (String id : expectedIds) {
            if (connected.contains(id)) connectedList.add(id);
            else pendingList.add(id);
        }
        info.put("httpReachable", httpReachable);
        info.put("connectedWorkerIds", connectedList);
        info.put("pendingWorkerIds", pendingList);
        info.put("masterTotalWorkers", totalWorkers);
        info.put("masterConnectedWorkers", connectedWorkers);
        return info;
    }

    @SuppressWarnings("unchecked")
    private static void printHumanSummary(Map<String, Object> result) {
        boolean ok = Boolean.TRUE.equals(result.get("success"));
        String direction = String.valueOf(result.getOrDefault("direction", "CLUSTER_LINK"));
        System.out.println("==================================================================");
        System.out.println("  KET QUA KET NOI CUM WORKER (" + direction + ")");
        System.out.println("==================================================================");
        if (result.get("error") != null) {
            System.out.println("  [LOI] " + result.get("error"));
        }
        if (result.get("masterHost") != null) {
            System.out.printf("  Master dich : %s:%s%n", result.get("masterHost"), result.get("masterPort"));
        }
        if (result.get("peerHost") != null) {
            System.out.printf("  May doi tac : %s (mode: %s)%n", result.get("peerHost"), result.getOrDefault("discoveryMode", "N/A"));
        }
        if (result.get("workerHost") != null) {
            System.out.printf("  IP Worker   : %s%n", result.get("workerHost"));
        }
        if (result.containsKey("discoveredCount")) {
            System.out.printf("  Tim thay    : %s Worker dang hoat dong%n", result.get("discoveredCount"));
        }
        if (result.containsKey("retargetedCount")) {
            System.out.printf("  Da chuyen   : %s Worker%n", result.get("retargetedCount"));
        }
        if (result.containsKey("connectedCount")) {
            System.out.printf("  Da dang ky  : %s/%s Worker ONLINE (xac thuc 2 chieu TCP)%n",
                    result.get("connectedCount"), result.getOrDefault("retargetedCount", result.get("connectedCount")));
        }
        if (result.get("masterConnectedWorkers") != null) {
            System.out.printf("  Tong cum Master: %s Worker dang ONLINE%n", result.get("masterConnectedWorkers"));
        }

        Object workersList = result.containsKey("connectedWorkers") ? result.get("connectedWorkers") : result.get("workers");
        if (workersList instanceof List<?> list && !list.isEmpty()) {
            System.out.println("  Danh sach Worker:");
            for (Object item : list) {
                if (item instanceof Map<?, ?> row) {
                    System.out.printf("    - %-28s | %s:%s%n",
                            row.get("workerId") != null ? row.get("workerId") : "?",
                            row.get("host") != null ? row.get("host") : "?",
                            row.get("port") != null ? row.get("port") : "?");
                }
            }
        }
        if (result.get("warnings") instanceof List<?> warns) {
            for (Object w : warns) {
                System.out.println("  [CANH BAO] " + w);
            }
        }
        if (result.get("diagnosticHint") != null) {
            System.out.println("  [GOI Y] " + result.get("diagnosticHint"));
        }
        if (result.get("verificationNote") != null) {
            System.out.println("  [GHI CHU] " + result.get("verificationNote"));
        }
        if (ok && result.get("masterHost") != null && !"127.0.0.1".equals(String.valueOf(result.get("masterHost")))) {
            System.out.printf("  Web UI chung: http://%s:5173%n", result.get("masterHost"));
        }
        System.out.println("==================================================================");
    }

    private static List<Integer> parsePorts(String spec) {
        if (spec == null || spec.isBlank()) return List.of();
        Set<Integer> ports = new TreeSet<>();
        for (String part : spec.split(",")) {
            String trimmed = part.strip();
            if (trimmed.isEmpty()) continue;
            if (trimmed.contains("-")) {
                String[] bounds = trimmed.split("-", 2);
                int start = Integer.parseInt(bounds[0].strip());
                int end = Integer.parseInt(bounds[1].strip());
                for (int p = Math.min(start, end); p <= Math.max(start, end); p++) {
                    if (p >= 1 && p <= 65535) ports.add(p);
                }
            } else {
                int p = Integer.parseInt(trimmed);
                if (p >= 1 && p <= 65535) ports.add(p);
            }
        }
        return new ArrayList<>(ports);
    }

    private static String nextArg(String[] args, int index, String flag) {
        if (index >= args.length) {
            throw new IllegalArgumentException("Missing value for " + flag);
        }
        return args[index];
    }
}
