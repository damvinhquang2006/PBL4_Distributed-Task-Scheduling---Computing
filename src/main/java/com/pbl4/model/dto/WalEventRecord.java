package com.pbl4.model.dto;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;

/**
 * Canonical WAL event record paired with its 1-based line number in master-state.jsonl.
 */
public record WalEventRecord(long lineNumber, String type, JsonNode payload) {
}
