package com.pbl4.master;

import com.pbl4.model.enums.LoadBalancingPolicy;
import com.pbl4.model.entity.WorkerInfo;
import com.pbl4.master.service.cluster.WorkerRegistry;
import com.pbl4.master.service.scheduler.TaskScheduler;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

public class LoadBalancingTest {

    @Test
    public void testRoundRobinDistribution() {
        WorkerRegistry registry = new WorkerRegistry();
        WorkerInfo w1 = new WorkerInfo("w1", "127.0.0.1", 1001, 2);
        WorkerInfo w2 = new WorkerInfo("w2", "127.0.0.1", 1002, 2);
        WorkerInfo w3 = new WorkerInfo("w3", "127.0.0.1", 1003, 2);

        registry.register(w1);
        registry.register(w2);
        registry.register(w3);

        TaskScheduler scheduler = new TaskScheduler(registry);
        scheduler.setPolicy(LoadBalancingPolicy.ROUND_ROBIN);

        WorkerInfo first = scheduler.selectWorker();
        WorkerInfo second = scheduler.selectWorker();
        WorkerInfo third = scheduler.selectWorker();
        WorkerInfo fourth = scheduler.selectWorker();

        assertNotNull(first);
        assertNotNull(second);
        assertNotNull(third);
        assertEquals(first.getWorkerId(), fourth.getWorkerId()); // Round robin cycles back

        registry.shutdown();
    }

    @Test
    public void testLeastLoadedDistribution() {
        WorkerRegistry registry = new WorkerRegistry();
        WorkerInfo w1 = new WorkerInfo("w1", "127.0.0.1", 1001, 2);
        WorkerInfo w2 = new WorkerInfo("w2", "127.0.0.1", 1002, 2);

        registry.register(w1);
        registry.register(w2);

        // Giả sử w1 đang có 3 task, w2 đang có 0 task
        w1.incrementActiveTasks();
        w1.incrementActiveTasks();
        w1.incrementActiveTasks();

        TaskScheduler scheduler = new TaskScheduler(registry);
        scheduler.setPolicy(LoadBalancingPolicy.LEAST_LOADED);

        WorkerInfo chosen = scheduler.selectWorker();
        assertEquals("w2", chosen.getWorkerId());

        registry.shutdown();
    }

    @Test
    public void testJarMismatchWorkerExcludedFromScheduling() {
        WorkerRegistry registry = new WorkerRegistry();
        WorkerInfo stale = new WorkerInfo("w-stale", "127.0.0.1", 1001, 2);
        stale.jarSha256 = "old-sha256";
        WorkerInfo matched = new WorkerInfo("w-matched", "127.0.0.1", 1002, 2);
        matched.jarSha256 = "new-sha256";

        registry.register(stale);
        registry.register(matched);

        TaskScheduler scheduler = new TaskScheduler(registry);
        scheduler.setExpectedJarSha256("new-sha256");

        assertFalse(scheduler.eligible(stale));
        assertEquals("JAR_MISMATCH", stale.admissionReason);
        assertTrue(scheduler.eligible(matched));
        assertEquals("READY", matched.admissionReason);
        assertEquals("w-matched", scheduler.selectWorker().getWorkerId());

        registry.shutdown();
    }

    @Test
    public void testEwmaPrefersFastMachineAndThrottlesSlowRemoteTail() {
        WorkerRegistry registry = new WorkerRegistry();
        try {
            WorkerInfo fast1 = new WorkerInfo("desktop-w1", "127.0.0.1", 5101, 1);
            fast1.machineId = "desktop"; fast1.hostParallelism = 3; fast1.sessionId = "f1";
            WorkerInfo fast2 = new WorkerInfo("desktop-w2", "127.0.0.1", 5102, 1);
            fast2.machineId = "desktop"; fast2.hostParallelism = 3; fast2.sessionId = "f2";
            WorkerInfo fast3 = new WorkerInfo("desktop-w3", "127.0.0.1", 5103, 1);
            fast3.machineId = "desktop"; fast3.hostParallelism = 3; fast3.sessionId = "f3";

            WorkerInfo slow1 = new WorkerInfo("laptop-w1", "26.154.107.197", 5101, 1);
            slow1.machineId = "laptop"; slow1.hostParallelism = 2; slow1.sessionId = "s1";
            WorkerInfo slow2 = new WorkerInfo("laptop-w2", "26.154.107.197", 5102, 1);
            slow2.machineId = "laptop"; slow2.hostParallelism = 2; slow2.sessionId = "s2";

            registry.register(fast1); registry.register(fast2); registry.register(fast3);
            registry.register(slow1); registry.register(slow2);

            TaskScheduler scheduler = new TaskScheduler(registry);
            // desktop: 10 ms/unit; laptop (Radmin VPN): 100 ms/unit (10x slower)
            scheduler.recordCompletion(fast1, 250, 2500);
            scheduler.recordCompletion(slow1, 250, 25000);
            assertEquals(10.0, scheduler.getMachineEwmaMsPerUnit("desktop"), 0.01);
            assertEquals(100.0, scheduler.getMachineEwmaMsPerUnit("laptop"), 0.01);

            // All 3 fast slots should fill before touching slow laptop
            assertEquals("desktop", scheduler.reserveWorkerForQueue(12, 250).machineId);
            assertEquals("desktop", scheduler.reserveWorkerForQueue(11, 250).machineId);
            assertEquals("desktop", scheduler.reserveWorkerForQueue(10, 250).machineId);

            // Only 2 tail tasks left: desktop drains in ceil((2+3)/3)*2.5s = 5.0s << laptop 25s -> hold back laptop!
            assertNull(scheduler.reserveWorkerForQueue(2, 250));

            // Huge queue (60 tasks): desktop alone needs ceil((60+3)/3)*2.5s = 52.5s > laptop 25s -> use laptop!
            WorkerInfo extra = scheduler.reserveWorkerForQueue(60, 250);
            assertNotNull(extra);
            assertEquals("laptop", extra.machineId);

            // Verify EWMA smoothing (alpha = 0.35): 0.35 * 20 + 0.65 * 10 = 13.5
            scheduler.recordCompletion(fast2, 100, 2000);
            assertEquals(13.5, scheduler.getMachineEwmaMsPerUnit("desktop"), 0.01);
            assertEquals(2, scheduler.getMachineEwmaSamples("desktop"));

            scheduler.resetPerformanceStats();
            assertNull(scheduler.getMachineEwmaMsPerUnit("desktop"));
        } finally {
            registry.shutdown();
        }
    }

    @Test
    public void testEwmaScopedByOperationAndSizeBucket() {
        WorkerRegistry registry = new WorkerRegistry();
        try {
            WorkerInfo desktop = new WorkerInfo("desktop-w1", "127.0.0.1", 5101, 1);
            desktop.machineId = "desktop"; desktop.hostParallelism = 4; desktop.sessionId = "d1";
            WorkerInfo laptop = new WorkerInfo("laptop-w1", "26.154.107.197", 5101, 1);
            laptop.machineId = "laptop"; laptop.hostParallelism = 4; laptop.sessionId = "l1";
            registry.register(desktop);
            registry.register(laptop);

            TaskScheduler scheduler = new TaskScheduler(registry);
            String mulXl = TaskScheduler.perfKey("MATRIX_MULTIPLY", 3000);
            String mulSm = TaskScheduler.perfKey("MATRIX_MULTIPLY", 256);
            String rankMd = TaskScheduler.perfKey("MATRIX_RANK", 400);
            String addXl = TaskScheduler.perfKey("MATRIX_ADD", 3000);

            assertEquals("MATRIX_MULTIPLY:xl", mulXl);
            assertEquals("MATRIX_MULTIPLY:sm", mulSm);
            assertEquals("MATRIX_RANK:md", rankMd);
            assertEquals("MATRIX_ADD:xl", addXl);

            // Laptop is slow on 3000x3000 multiply, fast on 400x400 rank
            scheduler.recordCompletion(desktop, mulXl, 250, 2500);
            scheduler.recordCompletion(laptop, mulXl, 250, 25000);
            scheduler.recordCompletion(laptop, rankMd, 100, 100);

            // Scoped profiles remain isolated
            assertEquals(100.0, scheduler.getMachineEwmaMsPerUnit("laptop", mulXl), 0.01);
            assertEquals(1.0, scheduler.getMachineEwmaMsPerUnit("laptop", rankMd), 0.01);
            assertNull(scheduler.getMachineEwmaMsPerUnit("laptop", mulSm));
            assertNull(scheduler.getMachineEwmaMsPerUnit("laptop", addXl));

            // Slow mulXl laptop must still be throttled on small tail even after fast rankMd sample
            WorkerInfo d = scheduler.reserveWorkerForQueue(12, 250, mulXl);
            assertEquals("desktop", d.machineId);
            assertNull(scheduler.reserveWorkerForQueue(1, 250, mulXl));
            scheduler.release(d);

            // On rankMd where laptop is measured fast (and desktop unmeasured), desktop (local) runs first
            // and laptop is already measured so it is eligible when desktop is busy
            WorkerInfo r1 = scheduler.reserveWorkerForQueue(4, 100, rankMd);
            assertNotNull(r1);
            scheduler.release(r1);
        } finally {
            registry.shutdown();
        }
    }

    @Test
    public void testColdStartPrefersLocalAndLimitsUnmeasuredRemoteToOneProbe() {
        WorkerRegistry registry = new WorkerRegistry();
        try {
            for (int i = 1; i <= 3; i++) {
                WorkerInfo d = new WorkerInfo("desktop-w" + i, "127.0.0.1", 5100 + i, 1);
                d.machineId = "desktop"; d.hostParallelism = 3; d.sessionId = "d" + i;
                WorkerInfo l = new WorkerInfo("laptop-w" + i, "26.154.107.197", 5100 + i, 1);
                l.machineId = "laptop"; l.hostParallelism = 3; l.sessionId = "l" + i;
                registry.register(d);
                registry.register(l);
            }

            TaskScheduler scheduler = new TaskScheduler(registry);
            String key = TaskScheduler.perfKey("MATRIX_MULTIPLY", 3000);

            // First 3 slots MUST all go to local desktop (no blind 50/50 split onto unmeasured Radmin laptop)
            WorkerInfo w1 = scheduler.reserveWorkerForQueue(12, 250, key);
            WorkerInfo w2 = scheduler.reserveWorkerForQueue(11, 250, key);
            WorkerInfo w3 = scheduler.reserveWorkerForQueue(10, 250, key);
            assertEquals("desktop", w1.machineId);
            assertEquals("desktop", w2.machineId);
            assertEquals("desktop", w3.machineId);

            // If only 1 task remains while desktop is busy, hold it instead of gambling on unmeasured remote
            assertNull(scheduler.reserveWorkerForQueue(1, 250, key));

            // With enough queue (>= 2), send AT MOST 1 probe task to unmeasured laptop
            WorkerInfo probe = scheduler.reserveWorkerForQueue(9, 250, key);
            assertNotNull(probe);
            assertEquals("laptop", probe.machineId);

            // While probe is still unmeasured and in-flight, do NOT send tasks 5 or 6 to laptop
            assertNull(scheduler.reserveWorkerForQueue(8, 250, key));
            assertNull(scheduler.reserveWorkerForQueue(7, 250, key));

            // Once laptop finishes its probe cleanly with good speed, remaining slots unlock immediately
            scheduler.recordCompletion(w1, key, 250, 2500);
            scheduler.recordCompletion(probe, key, 250, 3000);
            scheduler.release(probe);

            WorkerInfo l1 = scheduler.reserveWorkerForQueue(8, 250, key);
            WorkerInfo l2 = scheduler.reserveWorkerForQueue(7, 250, key);
            WorkerInfo l3 = scheduler.reserveWorkerForQueue(6, 250, key);
            assertEquals("laptop", l1.machineId);
            assertEquals("laptop", l2.machineId);
            assertEquals("laptop", l3.machineId);

            // Remote-only cluster (local paused): unmeasured remote gets full capacity without 1-probe cap
            scheduler.resetPerformanceStats();
            scheduler.release(w1); scheduler.release(w2); scheduler.release(w3);
            scheduler.release(l1); scheduler.release(l2); scheduler.release(l3);
            for (int i = 1; i <= 3; i++) registry.getWorker("desktop-w" + i).paused = true;

            assertEquals("laptop", scheduler.reserveWorkerForQueue(3, 250, key).machineId);
            assertEquals("laptop", scheduler.reserveWorkerForQueue(2, 250, key).machineId);
            assertEquals("laptop", scheduler.reserveWorkerForQueue(1, 250, key).machineId);
        } finally {
            registry.shutdown();
        }
    }

    @Test
    public void testHedgePolicyOnlyDispatchesToFasterBackup() {
        WorkerRegistry registry = new WorkerRegistry();
        try {
            WorkerInfo local = new WorkerInfo("desktop-w1", "127.0.0.1", 5101, 1);
            local.machineId = "desktop"; local.hostParallelism = 2; local.sessionId = "d1";
            WorkerInfo remote = new WorkerInfo("laptop-w1", "26.154.107.197", 5101, 1);
            remote.machineId = "laptop"; remote.hostParallelism = 2; remote.sessionId = "l1";
            registry.register(local);
            registry.register(remote);

            TaskScheduler scheduler = new TaskScheduler(registry);
            String key = TaskScheduler.perfKey("MATRIX_MULTIPLY", 3000);
            scheduler.recordCompletion(local, key, 250, 1000); // 4 ms/unit

            // Unmeasured remote must NOT hedge local
            assertNull(scheduler.reserveHedgeWorkerIfDue("desktop", key, 250, 10_000, 250, 2000));

            // Slow remote must NOT hedge local
            scheduler.recordCompletion(remote, key, 250, 5000); // 20 ms/unit
            assertNull(scheduler.reserveHedgeWorkerIfDue("desktop", key, 250, 10_000, 250, 2000));

            // Local MUST wait until threshold (1000 * 1.25 = 1250 ms) before hedging slow remote
            assertNull(scheduler.reserveHedgeWorkerIfDue("laptop", key, 250, 800, 250, 2000));
            WorkerInfo backup = scheduler.reserveHedgeWorkerIfDue("laptop", key, 250, 1300, 250, 2000);
            assertNotNull(backup);
            assertEquals("desktop", backup.machineId);
            scheduler.release(backup);
        } finally {
            registry.shutdown();
        }
    }

    @Test
    public void testTaskSplitterPopulatesProblemDim() {
        var mat = new com.pbl4.algorithm.matrix.Matrix(10, 20);
        var b = new com.pbl4.algorithm.matrix.Matrix(20, 30);
        assertEquals(30, com.pbl4.master.service.job.TaskSplitter.splitMatrixMultiply("j1", mat, b, 2).get(0).problemDim);
        assertEquals(20, com.pbl4.master.service.job.TaskSplitter.splitMatrixAddSub(
                "j2", mat, mat, com.pbl4.model.enums.TaskType.MATRIX_ADD, 2).get(0).problemDim);
        assertEquals(20, com.pbl4.master.service.job.TaskSplitter.splitMatrixRank("j3", mat, 2).get(0).problemDim);
        var sq = new com.pbl4.algorithm.matrix.Matrix(15, 15);
        assertEquals(15, com.pbl4.master.service.job.TaskSplitter.splitMatrixInverse("j4", sq, 2).get(0).problemDim);
        assertEquals(15, com.pbl4.master.service.job.TaskSplitter.splitMatrixDeterminant("j5", sq, 2).get(0).problemDim);
        var exact = com.pbl4.master.service.job.TaskSplitter.splitExactGeneratorMatrix(
                "j6", "x", 3000, 3000, 3000, 3000,
                java.util.Map.of("generator", "random-v1", "seed", 1L),
                java.util.Map.of("generator", "random-v1", "seed", 2L), 1.0, 6);
        assertEquals(3000, exact.get(0).problemDim);
    }
}
