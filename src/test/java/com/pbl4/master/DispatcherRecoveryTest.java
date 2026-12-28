package com.pbl4.master;

import com.pbl4.master.service.scheduler.JobDispatcher;
import com.pbl4.master.service.scheduler.TaskScheduler;
import com.pbl4.model.entity.Job;
import com.pbl4.model.entity.Message;
import com.pbl4.model.entity.Task;
import com.pbl4.model.entity.TaskResult;
import com.pbl4.model.entity.WorkerInfo;
import com.pbl4.model.enums.JobStatus;
import com.pbl4.model.enums.MessageType;
import com.pbl4.model.enums.TaskType;
import com.pbl4.model.enums.WorkerStatus;

import com.pbl4.master.service.cluster.WorkerRegistry;
import org.junit.jupiter.api.Test;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

class DispatcherRecoveryTest {
    static class CaptureScheduler extends TaskScheduler {
        final BlockingQueue<Task> sent = new LinkedBlockingQueue<>();
        CaptureScheduler(WorkerRegistry r) { super(r); }
        @Override public Message sendReservedTask(Task task, WorkerInfo w) { sent.add(task); return new Message(MessageType.TASK_ACCEPTED,"fake"); }
    }
    static WorkerInfo worker(String id) {
        WorkerInfo w = new WorkerInfo(id,"127.0.0.1",1,1); w.sessionId=id; return w;
    }
    static Job job() {
        String id=UUID.randomUUID().toString(); Job job=new Job(id,"test",TaskType.ARITHMETIC);
        job.addTask(new Task(id+"-1",id,TaskType.ARITHMETIC).addPayload("expression","1+2")); return job;
    }
    static TaskResult result(Task t,String worker,boolean success) {
        TaskResult r = success ? TaskResult.success(t.getTaskId(),t.getJobId(),worker) : TaskResult.failure(t.getTaskId(),t.getJobId(),worker,"bad input");
        r.attemptId=t.attemptId; r.masterSession=t.masterSession; r.workerSession=t.workerSession; r.addResult("value",3); return r;
    }
    @Test void workerLossRequeuesAndIgnoresLateDuplicateResults() throws Exception {
        WorkerRegistry registry=new WorkerRegistry(); CaptureScheduler scheduler=new CaptureScheduler(registry);
        ExecutorService caller=Executors.newSingleThreadExecutor();
        try(JobDispatcher dispatcher=new JobDispatcher("master",scheduler)) {
            WorkerInfo a=worker("a"),b=worker("b"); registry.register(a); registry.register(b);
            Job job=job(); Future<Boolean> finished=caller.submit(()->dispatcher.execute(job,5000));
            Task first=scheduler.sent.poll(2,TimeUnit.SECONDS); assertNotNull(first);
            a.setStatus(WorkerStatus.OFFLINE); dispatcher.workerFailed(a);
            Task second=scheduler.sent.poll(2,TimeUnit.SECONDS); assertNotNull(second); assertNotEquals(first.attemptId,second.attemptId);
            dispatcher.result(result(first,"a",true)); assertEquals(0,job.getResults().size());
            TaskResult valid=result(second,"b",true); dispatcher.result(valid); dispatcher.result(valid);
            assertTrue(finished.get(2,TimeUnit.SECONDS)); assertEquals(1,b.getCompletedTasks()); assertEquals(0,b.getActiveTasks());
            assertEquals(1,job.getResults().size()); assertNotEquals(JobStatus.COMPLETED,job.getStatus());
        } finally { caller.shutdownNow(); registry.shutdown(); }
    }
    @Test void queueWaitsForWorkerAndFailsOnComputationError() throws Exception {
        WorkerRegistry registry=new WorkerRegistry(); CaptureScheduler scheduler=new CaptureScheduler(registry);
        ExecutorService caller=Executors.newSingleThreadExecutor();
        try(JobDispatcher dispatcher=new JobDispatcher("master",scheduler)) {
            Job job=job(); Future<Boolean> finished=caller.submit(()->dispatcher.execute(job,4000));
            assertNull(scheduler.sent.poll(200,TimeUnit.MILLISECONDS)); registry.register(worker("a"));
            Task task=scheduler.sent.poll(2,TimeUnit.SECONDS); assertNotNull(task);
            dispatcher.result(result(task,"a",false)); assertFalse(finished.get(2,TimeUnit.SECONDS));
            assertEquals(JobStatus.FAILED,job.getStatus()); assertTrue(job.getResults().isEmpty());
        } finally { caller.shutdownNow(); registry.shutdown(); }
    }
    @Test void timeoutReleasesReservationAndPayload() throws Exception {
        WorkerRegistry registry=new WorkerRegistry(); CaptureScheduler scheduler=new CaptureScheduler(registry);
        try(JobDispatcher dispatcher=new JobDispatcher("master",scheduler)) {
            WorkerInfo w=worker("a"); registry.register(w); Job job=job();
            assertFalse(dispatcher.execute(job,300)); assertEquals(JobStatus.FAILED,job.getStatus());
            assertEquals(0,w.getActiveTasks()); assertTrue(job.getTasks().getFirst().getPayload().isEmpty());
        } finally { registry.shutdown(); }
    }
    @Test void repeatedTransportFailureStopsAfterThreeAttempts() {
        WorkerRegistry registry=new WorkerRegistry();
        TaskScheduler scheduler=new TaskScheduler(registry) {
            @Override public Message sendReservedTask(Task t,WorkerInfo w) throws java.io.IOException { throw new java.io.IOException("disconnected"); }
        };
        try(JobDispatcher dispatcher=new JobDispatcher("master",scheduler)) {
            registry.register(worker("a")); Job job=job(); assertFalse(dispatcher.execute(job,5000));
            assertEquals(3,job.getTasks().getFirst().getRetryCount());
        } finally { registry.shutdown(); }
    }

    private static WorkerInfo machineWorker(String id, String host, String machineId, int port, int hostCap) {
        WorkerInfo w = new WorkerInfo(id, host, port, 1);
        w.sessionId = id;
        w.machineId = machineId;
        w.machineName = machineId;
        w.hostParallelism = hostCap;
        return w;
    }

    @Test void speculativeHedgeBeatsSlowRemoteAndPenalizesStraggler() throws Exception {
        WorkerRegistry registry = new WorkerRegistry();
        CaptureScheduler scheduler = new CaptureScheduler(registry);
        ExecutorService caller = Executors.newSingleThreadExecutor();
        try (JobDispatcher dispatcher = new JobDispatcher("master", scheduler)) {
            dispatcher.setSpeculativeMinDelayMs(100);
            dispatcher.setSpeculativeFallbackDelayMs(150);

            WorkerInfo desktop = machineWorker("desktop-w1", "127.0.0.1", "desktop", 5101, 1);
            WorkerInfo laptop = machineWorker("laptop-w1", "26.154.107.197", "laptop", 5101, 1);
            registry.register(desktop);
            registry.register(laptop);

            String jobId = UUID.randomUUID().toString();
            Job job = new Job(jobId, "hedge-test", TaskType.MATRIX_MULTIPLY);
            Task t1 = new Task(jobId + "-1", jobId, TaskType.MATRIX_MULTIPLY); t1.workUnits = 250; t1.problemDim = 3000;
            Task t2 = new Task(jobId + "-2", jobId, TaskType.MATRIX_MULTIPLY); t2.workUnits = 250; t2.problemDim = 3000;
            Task t3 = new Task(jobId + "-3", jobId, TaskType.MATRIX_MULTIPLY); t3.workUnits = 250; t3.problemDim = 3000;
            job.setTasks(List.of(t1, t2, t3));
            String perfKey = TaskScheduler.perfKey(t1);

            Future<Boolean> done = caller.submit(() -> dispatcher.execute(job, 8000));

            // Cold start sends first task to local desktop, then 1 probe task to remote laptop
            Task first = scheduler.sent.poll(2, TimeUnit.SECONDS);
            Task probe = scheduler.sent.poll(2, TimeUnit.SECONDS);
            assertNotNull(first); assertNotNull(probe);
            assertEquals("desktop-w1", first.workerSession);
            assertEquals("laptop-w1", probe.workerSession);

            // Desktop finishes t1 and drains t3 quickly while laptop stays stuck on t2
            assertEquals(JobDispatcher.ResultDisposition.COMMITTED, dispatcher.result(result(first, "desktop-w1", true)));
            Task third = scheduler.sent.poll(2, TimeUnit.SECONDS);
            assertNotNull(third);
            assertEquals("desktop-w1", third.workerSession);
            assertEquals(JobDispatcher.ResultDisposition.COMMITTED, dispatcher.result(result(third, "desktop-w1", true)));

            // Now queue is empty and desktop is idle -> speculative hedge MUST fire for laptop's stuck task
            Task hedge = scheduler.sent.poll(2, TimeUnit.SECONDS);
            assertNotNull(hedge, "Expected speculative hedge task to launch on idle desktop");
            assertEquals(probe.getTaskId(), hedge.getTaskId());
            assertEquals("desktop-w1", hedge.workerSession);
            assertNotEquals(probe.attemptId, hedge.attemptId);
            assertEquals(1, t2.getRetryCount(), "Speculative hedge must not consume retryCount");

            // Desktop's hedge commits first -> job completes, laptop's late result is STALE
            assertEquals(JobDispatcher.ResultDisposition.COMMITTED, dispatcher.result(result(hedge, "desktop-w1", true)));
            assertEquals(JobDispatcher.ResultDisposition.STALE, dispatcher.result(result(probe, "laptop-w1", true)));
            assertTrue(done.get(2, TimeUnit.SECONDS));

            assertEquals(0, desktop.getActiveTasks());
            assertEquals(0, laptop.getActiveTasks());
            assertEquals(3, desktop.getCompletedTasks());
            assertEquals(0, laptop.getCompletedTasks());
            assertNotNull(scheduler.getMachineEwmaMsPerUnit("laptop", perfKey),
                "Beaten remote straggler must receive a lower-bound slow EWMA sample");
            assertTrue(scheduler.getMachineEwmaMsPerUnit("laptop", perfKey) > scheduler.getMachineEwmaMsPerUnit("desktop", perfKey));
            assertTrue(dispatcher.getRecentFailoverEvents().stream().anyMatch(e -> "HEDGE_WON".equals(e.get("type"))));
        } finally {
            caller.shutdownNow();
            registry.shutdown();
        }
    }

    @Test void primaryCompletesBeforeHedgeWithoutPenalizingBackup() throws Exception {
        WorkerRegistry registry = new WorkerRegistry();
        CaptureScheduler scheduler = new CaptureScheduler(registry);
        ExecutorService caller = Executors.newSingleThreadExecutor();
        try (JobDispatcher dispatcher = new JobDispatcher("master", scheduler)) {
            dispatcher.setSpeculativeMinDelayMs(100);
            dispatcher.setSpeculativeFallbackDelayMs(120);

            WorkerInfo desktop = machineWorker("desktop-w1", "127.0.0.1", "desktop", 5101, 1);
            WorkerInfo laptop = machineWorker("laptop-w1", "26.154.107.197", "laptop", 5101, 1);
            registry.register(desktop);
            registry.register(laptop);

            String jobId = UUID.randomUUID().toString();
            Job job = new Job(jobId, "primary-wins", TaskType.MATRIX_MULTIPLY);
            Task t1 = new Task(jobId + "-1", jobId, TaskType.MATRIX_MULTIPLY); t1.workUnits = 100; t1.problemDim = 500;
            Task t2 = new Task(jobId + "-2", jobId, TaskType.MATRIX_MULTIPLY); t2.workUnits = 100; t2.problemDim = 500;
            Task t3 = new Task(jobId + "-3", jobId, TaskType.MATRIX_MULTIPLY); t3.workUnits = 100; t3.problemDim = 500;
            job.setTasks(List.of(t1, t2, t3));
            String perfKey = TaskScheduler.perfKey(t1);

            Future<Boolean> done = caller.submit(() -> dispatcher.execute(job, 8000));
            Task first = scheduler.sent.poll(2, TimeUnit.SECONDS);
            Task probe = scheduler.sent.poll(2, TimeUnit.SECONDS);
            assertNotNull(first); assertNotNull(probe);
            assertEquals(JobDispatcher.ResultDisposition.COMMITTED, dispatcher.result(result(first, "desktop-w1", true)));
            Task third = scheduler.sent.poll(2, TimeUnit.SECONDS);
            assertNotNull(third);
            assertEquals(JobDispatcher.ResultDisposition.COMMITTED, dispatcher.result(result(third, "desktop-w1", true)));
            int desktopSamplesBeforeHedge = scheduler.getMachineEwmaSamples("desktop", perfKey);

            Task hedge = scheduler.sent.poll(2, TimeUnit.SECONDS);
            assertNotNull(hedge);
            assertEquals(JobDispatcher.ResultDisposition.COMMITTED, dispatcher.result(result(probe, "laptop-w1", true)));
            assertEquals(JobDispatcher.ResultDisposition.STALE, dispatcher.result(result(hedge, "desktop-w1", true)));
            assertTrue(done.get(2, TimeUnit.SECONDS));

            assertEquals(desktopSamplesBeforeHedge, scheduler.getMachineEwmaSamples("desktop", perfKey),
                "Losing speculative backup must NOT be penalized in EWMA");
            assertEquals(0, desktop.getActiveTasks());
            assertEquals(0, laptop.getActiveTasks());
        } finally {
            caller.shutdownNow();
            registry.shutdown();
        }
    }

    @Test void primaryFailureWhileHedgeRunningDoesNotRequeue() throws Exception {
        WorkerRegistry registry = new WorkerRegistry();
        CaptureScheduler scheduler = new CaptureScheduler(registry);
        ExecutorService caller = Executors.newSingleThreadExecutor();
        try (JobDispatcher dispatcher = new JobDispatcher("master", scheduler)) {
            dispatcher.setSpeculativeMinDelayMs(100);
            dispatcher.setSpeculativeFallbackDelayMs(120);

            WorkerInfo desktop = machineWorker("desktop-w1", "127.0.0.1", "desktop", 5101, 1);
            WorkerInfo laptop = machineWorker("laptop-w1", "26.154.107.197", "laptop", 5101, 1);
            registry.register(desktop);
            registry.register(laptop);

            String jobId = UUID.randomUUID().toString();
            Job job = new Job(jobId, "primary-fails-hedged", TaskType.MATRIX_MULTIPLY);
            Task t1 = new Task(jobId + "-1", jobId, TaskType.MATRIX_MULTIPLY); t1.workUnits = 100; t1.problemDim = 500;
            Task t2 = new Task(jobId + "-2", jobId, TaskType.MATRIX_MULTIPLY); t2.workUnits = 100; t2.problemDim = 500;
            Task t3 = new Task(jobId + "-3", jobId, TaskType.MATRIX_MULTIPLY); t3.workUnits = 100; t3.problemDim = 500;
            job.setTasks(List.of(t1, t2, t3));

            Future<Boolean> done = caller.submit(() -> dispatcher.execute(job, 8000));
            Task first = scheduler.sent.poll(2, TimeUnit.SECONDS);
            Task probe = scheduler.sent.poll(2, TimeUnit.SECONDS);
            assertNotNull(first); assertNotNull(probe);
            assertEquals(JobDispatcher.ResultDisposition.COMMITTED, dispatcher.result(result(first, "desktop-w1", true)));
            Task third = scheduler.sent.poll(2, TimeUnit.SECONDS);
            assertNotNull(third);
            assertEquals(JobDispatcher.ResultDisposition.COMMITTED, dispatcher.result(result(third, "desktop-w1", true)));

            Task hedge = scheduler.sent.poll(2, TimeUnit.SECONDS);
            assertNotNull(hedge);

            laptop.setStatus(WorkerStatus.OFFLINE);
            dispatcher.workerFailed(laptop);
            // Must NOT requeue probe while hedge is still active
            assertNull(scheduler.sent.poll(200, TimeUnit.MILLISECONDS));
            assertEquals(1, t2.getRetryCount());

            assertEquals(JobDispatcher.ResultDisposition.COMMITTED, dispatcher.result(result(hedge, "desktop-w1", true)));
            assertTrue(done.get(2, TimeUnit.SECONDS));
            assertEquals(0, desktop.getActiveTasks());
            assertEquals(0, laptop.getActiveTasks());
        } finally {
            caller.shutdownNow();
            registry.shutdown();
        }
    }

    @Test void concurrentCommitReturnsRetryAndOnlyCommitsOnce() throws Exception {
        WorkerRegistry registry = new WorkerRegistry();
        CaptureScheduler scheduler = new CaptureScheduler(registry);
        ExecutorService caller = Executors.newFixedThreadPool(2);
        CountDownLatch inCommit = new CountDownLatch(1);
        CountDownLatch allowCommit = new CountDownLatch(1);
        java.util.concurrent.atomic.AtomicInteger commitCount = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicReference<String> hedgedTaskId = new java.util.concurrent.atomic.AtomicReference<>();
        try (JobDispatcher dispatcher = new JobDispatcher("master", scheduler)) {
            dispatcher.setSpeculativeMinDelayMs(100);
            dispatcher.setSpeculativeFallbackDelayMs(120);
            dispatcher.setResultCommitter(r -> {
                commitCount.incrementAndGet();
                if ("desktop-w1".equals(r.getWorkerId()) && r.getTaskId().equals(hedgedTaskId.get())) {
                    inCommit.countDown();
                    try { allowCommit.await(5, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                }
            });

            WorkerInfo desktop = machineWorker("desktop-w1", "127.0.0.1", "desktop", 5101, 1);
            WorkerInfo laptop = machineWorker("laptop-w1", "26.154.107.197", "laptop", 5101, 1);
            registry.register(desktop);
            registry.register(laptop);

            String jobId = UUID.randomUUID().toString();
            Job job = new Job(jobId, "commit-race", TaskType.MATRIX_MULTIPLY);
            Task t1 = new Task(jobId + "-1", jobId, TaskType.MATRIX_MULTIPLY); t1.workUnits = 100; t1.problemDim = 500;
            Task t2 = new Task(jobId + "-2", jobId, TaskType.MATRIX_MULTIPLY); t2.workUnits = 100; t2.problemDim = 500;
            Task t3 = new Task(jobId + "-3", jobId, TaskType.MATRIX_MULTIPLY); t3.workUnits = 100; t3.problemDim = 500;
            job.setTasks(List.of(t1, t2, t3));

            Future<Boolean> done = caller.submit(() -> dispatcher.execute(job, 8000));
            Task first = scheduler.sent.poll(2, TimeUnit.SECONDS);
            Task probe = scheduler.sent.poll(2, TimeUnit.SECONDS);
            assertNotNull(first); assertNotNull(probe);
            assertEquals(JobDispatcher.ResultDisposition.COMMITTED, dispatcher.result(result(first, "desktop-w1", true)));
            Task third = scheduler.sent.poll(2, TimeUnit.SECONDS);
            assertNotNull(third);
            assertEquals(JobDispatcher.ResultDisposition.COMMITTED, dispatcher.result(result(third, "desktop-w1", true)));

            Task hedge = scheduler.sent.poll(2, TimeUnit.SECONDS);
            assertNotNull(hedge);
            hedgedTaskId.set(hedge.getTaskId());

            Future<JobDispatcher.ResultDisposition> hedgeCommit = caller.submit(() -> dispatcher.result(result(hedge, "desktop-w1", true)));
            assertTrue(inCommit.await(2, TimeUnit.SECONDS));
            assertEquals(JobDispatcher.ResultDisposition.RETRY, dispatcher.result(result(probe, "laptop-w1", true)));
            allowCommit.countDown();
            assertEquals(JobDispatcher.ResultDisposition.COMMITTED, hedgeCommit.get(2, TimeUnit.SECONDS));
            assertEquals(JobDispatcher.ResultDisposition.STALE, dispatcher.result(result(probe, "laptop-w1", true)));
            assertTrue(done.get(2, TimeUnit.SECONDS));
            assertEquals(3, commitCount.get(), "Exactly one commit each for t1, t2, and t3");
        } finally {
            allowCommit.countDown();
            caller.shutdownNow();
            registry.shutdown();
        }
    }
}
