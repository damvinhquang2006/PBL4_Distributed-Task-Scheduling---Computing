package com.pbl4.common.config;

import java.util.Locale;

/**
 * Storage engine mode for Master durability and history persistence.
 * <ul>
 *   <li>{@link #DUAL}: Primary crash-safe WAL journal + SQLite relational history store with automatic fallback to WAL if SQLite disconnects.</li>
 *   <li>{@link #WAL_FALLBACK}: Runtime degraded state when SQLite is configured but currently unavailable/disconnected; Master runs 100% on WAL and catches up when SQLite returns.</li>
 *   <li>{@link #WAL_ONLY}: Pure append-only WAL journal mode (for laptops/nodes running without SQLite).</li>
 * </ul>
 */
public enum StorageMode {
    DUAL,
    WAL_FALLBACK,
    WAL_ONLY;

    public static StorageMode fromConfig(String raw) {
        if (raw == null || raw.isBlank()) {
            return DUAL;
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        return switch (normalized) {
            case "wal", "wal_only", "wal-only", "jsonl" -> WAL_ONLY;
            case "dual", "sqlite", "auto", "hybrid" -> DUAL;
            default -> throw new IllegalArgumentException("Unsupported storage mode: " + raw + " (expected: dual | wal)");
        };
    }
}
