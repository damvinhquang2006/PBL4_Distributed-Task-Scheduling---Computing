package com.pbl4.master.service.scheduler;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Computes an optimal, bounded number of sub-tasks for a distributed job.
 *
 * Key design principle:
 * - Never blindly split 1-to-1 across every logical Worker (e.g., 50+50 = 100 Workers on 2 laptops).
 * - Bound the task count to a moderate sweet spot based on real physical/effective compute capacity,
 *   operation complexity, broadcast/aggregation cost, and safe chunk memory size so a single Master
 *   never stalls splitting or merging hundreds of tiny sub-tasks.
 */
public final class AdaptivePartitionPlanner {
    public static final int MAX_AUTO_TASKS_MULTIPLY = 24;
    public static final int MAX_AUTO_TASKS_LIGHT = 20;
    public static final int MAX_AUTO_TASKS_INVERSE = 16;
    public static final int MAX_AUTO_TASKS_DETERMINANT = 24;
    public static final int MAX_AUTO_TASKS_RANK = 12;
    public static final int MAX_AUTO_TASKS_GRAPH = 16;
    public static final int MAX_EXPLICIT_TASKS = 128;

    private static final long TARGET_MAX_RESULT_CELLS_PER_TASK_HEAVY = 2_500_000L;
    private static final long TARGET_MAX_RESULT_CELLS_PER_TASK_LIGHT = 3_000_000L;
    private static final long MIN_CELLS_PER_LIGHT_TASK_WHEN_WIDE = 125_000L;

    private AdaptivePartitionPlanner() {
    }

    public record PlanInput(
            String operation,
            int workUnits,
            long outputCells,
            long maxCells,
            int effectiveCapacity,
            int activeMachines,
            int totalOnlineWorkers,
            int requestedTaskCount,
            boolean exactGenerator
    ) {}

    public record PartitionDecision(
            int taskCount,
            int maxAutoCap,
            int effectiveCapacity,
            int activeMachines,
            int totalOnlineWorkers,
            String strategy,
            String reason
    ) {
        public Map<String, Object> toMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("taskCount", taskCount);
            map.put("maxAutoCap", maxAutoCap);
            map.put("effectiveParallelism", effectiveCapacity);
            map.put("activeMachines", activeMachines);
            map.put("totalOnlineWorkers", totalOnlineWorkers);
            map.put("strategy", strategy);
            map.put("reason", reason);
            return map;
        }
    }

    public static PartitionDecision plan(PlanInput input) {
        int units = Math.max(1, input.workUnits());
        int effCap = Math.max(1, input.effectiveCapacity());
        int machines = Math.max(1, input.activeMachines());
        int onlineWorkers = Math.max(0, input.totalOnlineWorkers());
        String op = input.operation() == null ? "x" : input.operation().trim().toLowerCase(Locale.ROOT);
        if ("*".equals(op)) op = "x";

        int maxAutoCap = maxAutoCapFor(op);

        // Explicit user override (still clamped to safe bounds so Master cannot be DoS'd)
        if (input.requestedTaskCount() > 0) {
            int chosen = Math.min(units, Math.min(MAX_EXPLICIT_TASKS, input.requestedTaskCount()));
            return new PartitionDecision(
                    Math.max(1, chosen),
                    maxAutoCap,
                    effCap,
                    machines,
                    onlineWorkers,
                    "USER_EXPLICIT",
                    String.format("Người dùng yêu cầu %d tác vụ (áp dụng %d tác vụ, giới hạn an toàn Master tối đa %d).",
                            input.requestedTaskCount(), Math.max(1, chosen), MAX_EXPLICIT_TASKS)
            );
        }

        // Compute-slot target:
        // - For smaller clusters (effCap <= 8), 2x effectiveCapacity gives good load balancing & straggler tolerance
        //   without exceeding moderate Master overhead (e.g., 2+3=5 slots across 100 workers -> 10 tasks).
        // - For larger 2-machine clusters (effCap > 8, e.g., 15+15=30 cores), DO NOT double effCap to 60+:
        //   cap smoothly around effectiveCapacity / operation ceiling so Master splitting & merging stays fast.
        int baseComputeTasks;
        if (effCap <= 8) {
            baseComputeTasks = Math.min(maxAutoCap, effCap * 2);
        } else {
            baseComputeTasks = Math.min(maxAutoCap, Math.max(machines * 4, effCap));
        }

        int target;
        String strategy;
        String reason;

        switch (op) {
            case "+", "-", "%", "scalar", "t" -> {
                long outCells = Math.max(1L, input.outputCells());
                int memorySafeMin = outCells > 1_000_000L
                        ? (int) Math.min(maxAutoCap, (outCells + TARGET_MAX_RESULT_CELLS_PER_TASK_LIGHT - 1L) / TARGET_MAX_RESULT_CELLS_PER_TASK_LIGHT)
                        : 1;
                if (effCap > 8 && outCells < 1_000_000L) {
                    int workBounded = (int) Math.max(machines * 2L, (outCells + MIN_CELLS_PER_LIGHT_TASK_WHEN_WIDE - 1L) / MIN_CELLS_PER_LIGHT_TASK_WHEN_WIDE);
                    target = Math.min(baseComputeTasks, Math.min(maxAutoCap, workBounded));
                } else {
                    target = Math.max(baseComputeTasks, memorySafeMin);
                }
                target = clamp(target, 1, Math.min(units, maxAutoCap));
                strategy = "ADAPTIVE_BOUNDED_LINEAR";
                reason = String.format(
                        "Chia tối ưu %d tác vụ (trần Master %d) cho phép toán O(N²): cân bằng %d máy (%d luồng thật / %d Worker) và tránh nghẽn tách-gộp tại Master.",
                        target, maxAutoCap, machines, effCap, onlineWorkers);
            }
            case "inv" -> {
                // Each inverse task performs Gauss-Jordan elimination on [A^T | I_slice], so over-splitting duplicates A^T work.
                int invTarget = effCap <= 6 ? effCap * 2 : Math.min(maxAutoCap, Math.max(machines * 3, effCap));
                if (input.maxCells() <= 2_500L) {
                    invTarget = Math.min(invTarget, Math.max(machines * 2, Math.min(effCap, 8)));
                }
                target = clamp(invTarget, 1, Math.min(units, maxAutoCap));
                strategy = "ADAPTIVE_BOUNDED_INVERSE";
                reason = String.format(
                        "Chia tối ưu %d tác vụ (trần %d) cho nghịch đảo ma trận để hạn chế lặp lại khử Gauss-Jordan và truyền toàn bộ ma trận A.",
                        target, maxAutoCap);
            }
            case "rank" -> {
                // Master merges all local bases single-threaded; too many tasks inflate combinedBasis and stall Master merge.
                int rankTarget = effCap <= 6 ? Math.min(maxAutoCap, effCap * 2) : Math.min(maxAutoCap, Math.max(machines * 2, Math.min(effCap, 10)));
                target = clamp(rankTarget, 1, Math.min(units, maxAutoCap));
                strategy = "ADAPTIVE_BOUNDED_RANK";
                reason = String.format(
                        "Chia tối ưu %d tác vụ (trần %d) cho hạng ma trận để giảm chi phí khử cơ sở dòng toàn cục khi Master tổng hợp.",
                        target, maxAutoCap);
            }
            case "det" -> {
                int detTarget = effCap <= 8 ? Math.min(maxAutoCap, effCap * 2) : Math.min(maxAutoCap, Math.max(machines * 4, effCap));
                target = clamp(detTarget, 1, Math.min(units, maxAutoCap));
                strategy = "ADAPTIVE_BOUNDED_DETERMINANT";
                reason = String.format(
                        "Chia tối ưu %d nhóm cột cofactor (trần %d) cho %d máy (%d luồng thật), giảm tải broadcast ma trận từ Master.",
                        target, maxAutoCap, machines, effCap);
            }
            case "graph" -> {
                int graphTarget = effCap <= 8 ? Math.min(maxAutoCap, effCap * 2) : Math.min(maxAutoCap, Math.max(machines * 4, effCap));
                target = clamp(graphTarget, 1, Math.min(units, maxAutoCap));
                strategy = "ADAPTIVE_BOUNDED_GRAPH";
                reason = String.format(
                        "Chia tối ưu %d nhóm đỉnh nguồn Dijkstra (trần %d) để giảm truyền lại đồ thị và gom kết quả nhanh tại Master.",
                        target, maxAutoCap);
            }
            default -> {
                // Matrix multiply ("x"): balance high O(N^3) compute parallelism with bounded chunk count & safe result size.
                long outCells = Math.max(1L, input.outputCells());
                int memorySafeMin = outCells > 1_000_000L
                        ? (int) Math.min(maxAutoCap, (outCells + TARGET_MAX_RESULT_CELLS_PER_TASK_HEAVY - 1L) / TARGET_MAX_RESULT_CELLS_PER_TASK_HEAVY)
                        : 1;
                int mulTarget = Math.max(baseComputeTasks, memorySafeMin);
                // Avoid over-shredding small matrices on huge multi-machine clusters
                if (effCap > 8 && outCells < 40_000L) {
                    mulTarget = Math.min(mulTarget, Math.max(machines * 2, 8));
                }
                target = clamp(mulTarget, 1, Math.min(units, maxAutoCap));
                strategy = input.exactGenerator() ? "ADAPTIVE_BOUNDED_ZERO_COPY" : "ADAPTIVE_BOUNDED_MULTIPLY";
                reason = String.format(
                        "Chia tối ưu %d tác vụ (trần Master %d) dựa trên %d luồng thật / %d máy (không chia dàn trải %d Worker) để tránh nghẽn tách & gom kết quả tại Master%s.",
                        target, maxAutoCap, effCap, machines, onlineWorkers,
                        input.exactGenerator() ? " + truyền descriptor gọn (~300B)" : "");
            }
        }

        return new PartitionDecision(target, maxAutoCap, effCap, machines, onlineWorkers, strategy, reason);
    }

    public static int maxAutoCapFor(String op) {
        if (op == null) return MAX_AUTO_TASKS_MULTIPLY;
        return switch (op.trim().toLowerCase(Locale.ROOT)) {
            case "+", "-", "%", "scalar", "t" -> MAX_AUTO_TASKS_LIGHT;
            case "inv" -> MAX_AUTO_TASKS_INVERSE;
            case "det" -> MAX_AUTO_TASKS_DETERMINANT;
            case "rank" -> MAX_AUTO_TASKS_RANK;
            case "graph" -> MAX_AUTO_TASKS_GRAPH;
            default -> MAX_AUTO_TASKS_MULTIPLY;
        };
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }
}
