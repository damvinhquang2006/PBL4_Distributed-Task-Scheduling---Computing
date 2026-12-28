package com.pbl4.common;

import com.pbl4.algorithm.matrix.Matrix;
import com.pbl4.algorithm.matrix.MatrixGenerators;
import com.pbl4.common.network.SocketMessenger;
import com.pbl4.common.util.MatrixBinaryCodec;
import com.pbl4.master.controller.MasterServer;
import com.pbl4.master.repository.MasterStateStore;
import com.pbl4.master.service.job.MatrixJobPlan;
import com.pbl4.model.entity.Message;
import com.pbl4.model.entity.Task;
import com.pbl4.model.entity.TaskResult;
import com.pbl4.model.enums.MessageType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.StringReader;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class MatrixBinaryCodecAndCacheTest {

    @Test
    void losslessRoundTripForInt32Float64SpecialValuesAndTranspose() {
        // 1. Exact int32 matrix
        double[][] intMat = new double[20][30];
        for (int r = 0; r < 20; r++) {
            for (int c = 0; c < 30; c++) {
                intMat[r][c] = (r == 0 && c == 0) ? Integer.MIN_VALUE
                        : (r == 0 && c == 1) ? Integer.MAX_VALUE
                        : (r * 31 - c * 17);
            }
        }
        byte[] intEncoded = MatrixBinaryCodec.encode(intMat);
        assertTrue(MatrixBinaryCodec.isEncoded(intEncoded));
        double[][] intDecoded = MatrixBinaryCodec.decode(intEncoded);
        for (int r = 0; r < 20; r++) {
            assertArrayEquals(intMat[r], intDecoded[r], 0.0);
        }

        // 2. Float64 matrix including -0.0, NaN, Infinity, large numbers, fractions
        double[][] fltMat = new double[16][24];
        Random rng = new Random(123);
        for (int r = 0; r < 16; r++) {
            for (int c = 0; c < 24; c++) {
                fltMat[r][c] = rng.nextGaussian() * 1000.5;
            }
        }
        fltMat[0][0] = -0.0;
        fltMat[0][1] = 0.0;
        fltMat[0][2] = Double.POSITIVE_INFINITY;
        fltMat[0][3] = Double.NEGATIVE_INFINITY;
        fltMat[0][4] = Double.NaN;
        fltMat[0][5] = 1.0e120;
        byte[] fltEncoded = MatrixBinaryCodec.encode(fltMat);
        double[][] fltDecoded = MatrixBinaryCodec.decode(fltEncoded);
        for (int r = 0; r < 16; r++) {
            for (int c = 0; c < 24; c++) {
                assertEquals(Double.doubleToRawLongBits(fltMat[r][c]),
                        Double.doubleToRawLongBits(fltDecoded[r][c]),
                        "Bit mismatch at (" + r + "," + c + ")");
            }
        }

        // 3. Direct decodeInto with non-zero startRow
        double[][] dest = new double[30][30];
        MatrixBinaryCodec.decodeInto(intEncoded, dest, 5);
        for (int r = 0; r < 20; r++) {
            assertArrayEquals(intMat[r], dest[5 + r], 0.0);
        }

        // 4. Direct decodeTransposeInto with non-zero startRow (copies rows of intMat into dest[r][startRow + c])
        double[][] transDest = new double[20][35];
        MatrixBinaryCodec.decodeTransposeInto(intEncoded, transDest, 3);
        for (int r = 0; r < 20; r++) {
            for (int c = 0; c < 30; c++) {
                assertEquals(intMat[r][c], transDest[r][3 + c], 0.0);
            }
        }
    }

    @Test
    void compressesRealistic3000x3000MultiplySliceSubstantially() {
        int rows = 250;
        int cols = 3000;
        double[][] slice = new double[rows][cols];
        Random rng = new Random(42);
        for (int r = 0; r < rows; r++) {
            for (int c = 0; c < cols; c++) {
                // Typical product sum of 3000 elements in [1..10] * [1..10]: mean ~90,750, std ~1,300
                slice[r][c] = Math.round(90750.0 + rng.nextGaussian() * 1300.0);
            }
        }
        long t0 = System.nanoTime();
        byte[] encoded = MatrixBinaryCodec.encode(slice);
        long encMs = (System.nanoTime() - t0) / 1_000_000L;

        double[][] dest = new double[rows][cols];
        long t1 = System.nanoTime();
        MatrixBinaryCodec.decodeInto(encoded, dest, 0);
        long decMs = (System.nanoTime() - t1) / 1_000_000L;

        System.out.printf("[CodecBench] 250x3000 multiply slice: rawJSON~6000KB -> P4MB=%d bytes (%.2f MB) | enc=%dms | dec=%dms%n",
                encoded.length, encoded.length / (1024.0 * 1024.0), encMs, decMs);

        // Must be dramatically smaller than ~6.0 MB JSON
        assertTrue(encoded.length < 2_500_000, "Expected compressed slice < 2.5 MB, got " + encoded.length);
        assertEquals(slice[0][0], dest[0][0], 0.0);
        assertEquals(slice[rows - 1][cols - 1], dest[rows - 1][cols - 1], 0.0);
        assertEquals(slice[125][1500], dest[125][1500], 0.0);
    }

    @Test
    void socketMessengerBinaryFrameRoundTripAndSinglePassVersionCheck() throws Exception {
        // 1. Legacy message missing protocolVersion still becomes version 0 without readTree
        Message legacy = SocketMessenger.receiveMessage(
                new BufferedReader(new StringReader("{\"type\":\"HEARTBEAT\",\"senderId\":\"old\"}\n")));
        assertNotNull(legacy);
        assertEquals(0, legacy.protocolVersion);

        // 2. Binary-framed TASK_RESULT over TCP loopback
        double[][] slice = new double[32][64];
        for (int r = 0; r < 32; r++) {
            for (int c = 0; c < 64; c++) {
                slice[r][c] = r * 100.0 + c;
            }
        }
        TaskResult outResult = TaskResult.success("t-1", "j-1", "w-1")
                .addResult("startRow", 10)
                .addResult("rowCount", 32);
        MatrixBinaryCodec.attachSliceResult(outResult, slice);
        assertNotNull(outResult.getBinarySlice());
        assertNull(outResult.getResultValue("sliceResult"));

        AtomicReference<Message> receivedRef = new AtomicReference<>();
        try (ServerSocket server = new ServerSocket()) {
            server.bind(new InetSocketAddress("127.0.0.1", 0));
            Thread accept = new Thread(() -> {
                try (Socket s = server.accept();
                     var in = new BufferedInputStream(s.getInputStream(), 65536);
                     var out = new BufferedOutputStream(s.getOutputStream(), 65536)) {
                    Message req = SocketMessenger.receiveMessage(in);
                    receivedRef.set(req);
                    Message ack = new Message(MessageType.RESULT_ACK, "MASTER");
                    SocketMessenger.sendMessage(out, ack);
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            accept.start();

            Message wire = Message.taskResult("w-1", outResult);
            wire.masterSession = "ms";
            wire.workerSession = "ws";
            Message ack = SocketMessenger.sendAndReceive("127.0.0.1", server.getLocalPort(), wire, 5000);
            accept.join(5000);

            assertEquals(MessageType.RESULT_ACK, ack.getType());
            assertEquals(Message.CURRENT_VERSION, ack.protocolVersion);
            Message got = receivedRef.get();
            assertNotNull(got);
            assertEquals(Message.CURRENT_VERSION, got.protocolVersion);
            assertNotNull(got.getTaskResult());
            assertNotNull(got.getTaskResult().getBinarySlice());
            assertNull(got.getTaskResult().getResultValue("sliceResult"));
            double[][] decoded = MatrixBinaryCodec.decode(got.getTaskResult().getBinarySlice());
            assertArrayEquals(slice[0], decoded[0], 0.0);
            assertArrayEquals(slice[31], decoded[31], 0.0);
        }
    }

    @SuppressWarnings("unchecked")
    @Test
    void binaryArtifactPersistsToBinFileAndLazyReloadsAfterRestart(@TempDir Path tempDir) throws Exception {
        Path dataDir = tempDir.resolve("bin-master");
        String jobId = "bin-job";
        int n = 40;
        Map<String, Object> genA = Map.of("generator", "random-v1", "seed", 7, "min", 1, "max", 10, "val", 0);
        double[][] expected = MatrixGenerators.generateFull(n, n, MatrixGenerators.Spec.fromMap(genA));
        Map<String, Object> request = Map.of(
                "operation", "scalar", "rowsA", n, "colsA", n, "rowsB", 1, "colsB", 1,
                "scalar", 1.0, "genA", genA, "genB", Map.of(), "taskCount", 1
        );
        MatrixJobPlan plan = new MatrixJobPlan("scalar", n, n, 1, 1, genA, Map.of(), 1.0, null, null);
        Task task = plan.tasks(jobId, 1).get(0);

        try (MasterStateStore store = new MasterStateStore(dataDir)) {
            store.createJob(jobId, request, 100L, 200L, 1, null, null);
            TaskResult result = TaskResult.success(task.getTaskId(), jobId, "worker-a")
                    .addResult("startRow", 0)
                    .addResult("rowCount", n);
            MatrixBinaryCodec.attachSliceResult(result, expected);
            store.recordResult(jobId, result);
            store.complete(jobId, Map.of("distributedTimeMs", 12L, "workerIds", List.of("worker-a"), "isScalar", false));
        }

        Path binArtifact = dataDir.resolve("artifacts/results/" + jobId + "/" + task.getTaskId() + ".bin");
        assertTrue(Files.exists(binArtifact), "Expected compact .bin artifact on disk");

        MasterServer restored = new MasterServer(0, "127.0.0.1", dataDir);
        try {
            // Confirm restored completed job did NOT eagerly load its result matrix into RAM
            assertFalse(restored.getStateStore().getWalStore().jobs().iterator().next().results.containsKey(task.getTaskId()),
                    "StoredJob must not retain completed TaskResult payloads in heap");

            Map<String, Object> page = restored.getAsyncResultPage(jobId, 0, 10, 0, 10);
            assertEquals("COMPLETED", page.get("status"));
            assertEquals(n, page.get("rows"));
            List<List<Double>> rows = (List<List<Double>>) page.get("result");
            assertEquals(expected[0][0], rows.get(0).get(0), 0.0);
            assertEquals(expected[9][9], rows.get(9).get(9), 0.0);

            Map<String, Object> page2 = restored.getAsyncResultPage(jobId, 20, 5, 20, 5);
            List<List<Double>> rows2 = (List<List<Double>>) page2.get("result");
            assertEquals(expected[20][20], rows2.get(0).get(0), 0.0);
            assertEquals(expected[24][24], rows2.get(4).get(4), 0.0);
            assertTrue(restored.getJobProgress(jobId).get("result") instanceof Matrix);
        } finally {
            restored.stop();
        }
    }
}
