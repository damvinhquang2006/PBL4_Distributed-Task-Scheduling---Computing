package com.pbl4.common.network;

import java.io.IOException;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Network interface discovery and routing-based local IP resolution for LAN / Radmin VPN clusters.
 */
public final class NetworkUtils {
    private NetworkUtils() {
    }

    public static List<Map<String, Object>> listLocalIPv4Interfaces() {
        List<Map<String, Object>> rows = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface iface = ifaces.nextElement();
                if (!iface.isUp()) continue;
                String name = iface.getDisplayName() != null && !iface.getDisplayName().isBlank()
                        ? iface.getDisplayName()
                        : iface.getName();
                String alias = iface.getName() != null ? iface.getName() : name;
                String lower = (name + " " + alias).toLowerCase(Locale.ROOT);
                boolean radminByName = lower.contains("radmin");
                boolean virtualAdapter = lower.contains("vmware") || lower.contains("virtual")
                        || lower.contains("hyper-v") || lower.contains("vethernet")
                        || lower.contains("wsl") || lower.contains("docker") || lower.contains("vbox");

                Enumeration<InetAddress> addrs = iface.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (!(addr instanceof Inet4Address)) continue;
                    String ip = addr.getHostAddress();
                    boolean loopback = addr.isLoopbackAddress();
                    boolean linkLocal = addr.isLinkLocalAddress();
                    boolean radmin = radminByName || ip.startsWith("26.");
                    int priority = radmin ? 1
                            : (!loopback && !linkLocal && !virtualAdapter) ? 2
                            : (!loopback && !linkLocal) ? 3
                            : loopback ? 4 : 5;

                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("adapter", name);
                    row.put("alias", alias);
                    row.put("address", ip);
                    row.put("loopback", loopback);
                    row.put("linkLocal", linkLocal);
                    row.put("radmin", radmin);
                    row.put("virtualAdapter", virtualAdapter);
                    row.put("priority", priority);
                    rows.add(row);
                }
            }
        } catch (Exception ignored) {
        }
        rows.sort(Comparator
                .comparingInt((Map<String, Object> r) -> ((Number) r.get("priority")).intValue())
                .thenComparing(r -> String.valueOf(r.get("address"))));
        return rows;
    }

    public static String findRadminAddress() {
        for (Map<String, Object> row : listLocalIPv4Interfaces()) {
            if (Boolean.TRUE.equals(row.get("radmin")) && !Boolean.TRUE.equals(row.get("linkLocal"))) {
                return String.valueOf(row.get("address"));
            }
        }
        return null;
    }

    public static String findPreferredExternalAddress() {
        String radmin = findRadminAddress();
        if (radmin != null) return radmin;
        for (Map<String, Object> row : listLocalIPv4Interfaces()) {
            if (!Boolean.TRUE.equals(row.get("loopback"))
                    && !Boolean.TRUE.equals(row.get("linkLocal"))
                    && !Boolean.TRUE.equals(row.get("virtualAdapter"))) {
                return String.valueOf(row.get("address"));
            }
        }
        for (Map<String, Object> row : listLocalIPv4Interfaces()) {
            if (!Boolean.TRUE.equals(row.get("loopback")) && !Boolean.TRUE.equals(row.get("linkLocal"))) {
                return String.valueOf(row.get("address"));
            }
        }
        return "127.0.0.1";
    }

    public static Set<String> localAddresses() {
        Set<String> ips = new HashSet<>(Set.of("127.0.0.1", "::1", "0:0:0:0:0:0:0:1", "localhost"));
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface iface = ifaces.nextElement();
                if (!iface.isUp()) continue;
                Enumeration<InetAddress> addrs = iface.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    ips.add(addrs.nextElement().getHostAddress());
                }
            }
        } catch (Exception ignored) {
        }
        return ips;
    }

    public static boolean isLocalAddress(String host) {
        if (host == null || host.isBlank()) return false;
        String trimmed = host.strip();
        if (localAddresses().contains(trimmed)) return true;
        try {
            InetAddress addr = InetAddress.getByName(trimmed);
            return addr.isLoopbackAddress() || localAddresses().contains(addr.getHostAddress());
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Resolves the local IPv4 address that the OS routing table uses to reach {@code targetHost:targetPort}.
     * Automatically picks Radmin VPN IP for Radmin peers, LAN IP for Wi-Fi/Ethernet peers, or 127.0.0.1 for loopback.
     */
    public static String resolveLocalAddressForTarget(String targetHost, int targetPort) {
        if (targetHost == null || targetHost.isBlank()) {
            return "127.0.0.1";
        }
        String trimmed = targetHost.strip();
        int port = (targetPort >= 1 && targetPort <= 65535) ? targetPort : 5000;
        try {
            InetAddress target = InetAddress.getByName(trimmed);
            if (target.isLoopbackAddress()) {
                return "127.0.0.1";
            }

            // 1. Query OS routing table via connected UDP socket (instant, no packet required)
            try (DatagramSocket probe = new DatagramSocket()) {
                probe.connect(target, port);
                InetAddress local = probe.getLocalAddress();
                if (isUsableOutboundIpv4(local)) {
                    return local.getHostAddress();
                }
            } catch (Exception ignored) {
            }

            // 2. Fallback: actual TCP connect to discover outbound socket address
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress(target, port), 1500);
                InetAddress local = socket.getLocalAddress();
                if (isUsableOutboundIpv4(local)) {
                    return local.getHostAddress();
                }
            } catch (Exception ignored) {
            }

            // 3. Fallback: match subnet prefix (e.g., 26.x.x.x for Radmin, 192.168.1.x for LAN)
            String targetIp = target.getHostAddress();
            String subnetMatch = matchByPrefix(targetIp);
            if (subnetMatch != null) {
                return subnetMatch;
            }
        } catch (Exception ignored) {
        }
        return findPreferredExternalAddress();
    }

    public static boolean testTcpReachable(String host, int port, int timeoutMs) {
        if (host == null || host.isBlank() || port < 1 || port > 65535) return false;
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(host.strip(), port), Math.max(100, timeoutMs));
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private static boolean isUsableOutboundIpv4(InetAddress local) {
        return local instanceof Inet4Address
                && !local.isAnyLocalAddress()
                && !local.isLoopbackAddress()
                && !local.isLinkLocalAddress();
    }

    private static String matchByPrefix(String targetIp) {
        if (targetIp == null) return null;
        String[] parts = targetIp.split("\\.");
        if (parts.length != 4) return null;
        String prefix24 = parts[0] + "." + parts[1] + "." + parts[2] + ".";
        String prefix16 = parts[0] + "." + parts[1] + ".";
        String prefix8 = parts[0] + ".";
        List<Map<String, Object>> interfaces = listLocalIPv4Interfaces();
        for (String prefix : List.of(prefix24, prefix16, prefix8)) {
            for (Map<String, Object> row : interfaces) {
                String ip = String.valueOf(row.get("address"));
                if (!Boolean.TRUE.equals(row.get("loopback"))
                        && !Boolean.TRUE.equals(row.get("linkLocal"))
                        && ip.startsWith(prefix)) {
                    return ip;
                }
            }
        }
        return null;
    }
}
