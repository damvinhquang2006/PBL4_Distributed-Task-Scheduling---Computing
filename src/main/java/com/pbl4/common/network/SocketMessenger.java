package com.pbl4.common.network;

import com.pbl4.common.util.JsonUtils;
import com.pbl4.model.entity.Message;
import com.pbl4.model.entity.TaskResult;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

/**
 * Tiện ích gửi và nhận thông điệp Message qua TCP Socket.
 *
 * - Thông thường dùng JSON phân cách bằng dòng mới (\n).
 * - Khi {@link TaskResult} có dữ liệu nhị phân nén ({@code binarySlice}), tự động dùng khung nhị phân
 *   {@code P4B1} (magic 4B + jsonLen 4B + jsonBytes + binLen 4B + rawBytes) để loại bỏ hoàn toàn
 *   chi phí Base64 (+33%), tránh boxing {@code List<List<Double>>} và parse một lượt duy nhất.
 */
public class SocketMessenger {
    private static final byte[] BINARY_MAGIC = {'P', '4', 'B', '1'};
    private static final int STREAM_BUFFER_BYTES = 64 * 1024;
    private static final int MAX_JSON_BYTES = 64 * 1024 * 1024;
    private static final int MAX_BINARY_BYTES = 256 * 1024 * 1024;

    /**
     * Gửi một Message dạng JSON line qua BufferedWriter (tương thích ngược).
     */
    public static void sendMessage(BufferedWriter writer, Message message) throws IOException {
        String json = JsonUtils.toJson(message);
        writer.write(json);
        writer.newLine();
        writer.flush();
    }

    /**
     * Đọc một Message dạng JSON line từ BufferedReader (parse 1 lượt, không gọi readTree thừa).
     */
    public static Message receiveMessage(BufferedReader reader) throws IOException {
        String line = reader.readLine();
        if (line == null || line.trim().isEmpty()) {
            return null;
        }
        return decodeJsonMessage(line);
    }

    /**
     * Gửi một Message qua OutputStream nhị phân (tự động dùng khung P4B1 nếu có binarySlice).
     */
    public static void sendMessage(OutputStream out, Message message) throws IOException {
        byte[] binary = extractBinarySlice(message);
        byte[] jsonBytes = JsonUtils.getMapper().writeValueAsBytes(message);
        if (binary != null) {
            if (jsonBytes.length > MAX_JSON_BYTES || binary.length > MAX_BINARY_BYTES) {
                throw new IOException("Message frame exceeds protocol size limits");
            }
            DataOutputStream dos = (out instanceof DataOutputStream d) ? d : new DataOutputStream(out);
            dos.write(BINARY_MAGIC);
            dos.writeInt(jsonBytes.length);
            dos.write(jsonBytes);
            dos.writeInt(binary.length);
            dos.write(binary);
            dos.flush();
            return;
        }
        out.write(jsonBytes);
        out.write('\n');
        out.flush();
    }

    /**
     * Đọc một Message từ InputStream (tự động nhận diện khung nhị phân P4B1 hoặc JSON line).
     */
    public static Message receiveMessage(InputStream in) throws IOException {
        int first = in.read();
        if (first < 0) {
            return null;
        }
        if (first == BINARY_MAGIC[0]) {
            DataInputStream dis = new DataInputStream(in);
            int b1 = in.read();
            int b2 = in.read();
            int b3 = in.read();
            if (b1 == BINARY_MAGIC[1] && b2 == BINARY_MAGIC[2] && b3 == BINARY_MAGIC[3]) {
                int jsonLen = dis.readInt();
                if (jsonLen <= 0 || jsonLen > MAX_JSON_BYTES) {
                    throw new IOException("Invalid binary frame JSON length: " + jsonLen);
                }
                byte[] jsonBytes = new byte[jsonLen];
                dis.readFully(jsonBytes);
                int binLen = dis.readInt();
                if (binLen < 0 || binLen > MAX_BINARY_BYTES) {
                    throw new IOException("Invalid binary frame payload length: " + binLen);
                }
                byte[] binBytes = binLen == 0 ? new byte[0] : new byte[binLen];
                if (binLen > 0) {
                    dis.readFully(binBytes);
                }
                Message message = decodeJsonMessage(jsonBytes);
                if (binBytes.length > 0 && message.getTaskResult() != null) {
                    message.getTaskResult().setBinarySlice(binBytes);
                }
                return message;
            }
            ByteArrayOutputStream lineBuf = new ByteArrayOutputStream(256);
            lineBuf.write(first);
            if (b1 >= 0 && b1 != '\n') lineBuf.write(b1);
            if (b1 != '\n' && b2 >= 0 && b2 != '\n') lineBuf.write(b2);
            if (b1 != '\n' && b2 != '\n' && b3 >= 0 && b3 != '\n') lineBuf.write(b3);
            if (b1 != '\n' && b2 != '\n' && b3 != '\n' && b3 >= 0) {
                readLineBytes(in, lineBuf);
            }
            byte[] bytes = trimLineBytes(lineBuf.toByteArray());
            return bytes.length == 0 ? null : decodeJsonMessage(bytes);
        }
        if (first == '\n') {
            return null;
        }
        ByteArrayOutputStream lineBuf = new ByteArrayOutputStream(1024);
        lineBuf.write(first);
        readLineBytes(in, lineBuf);
        byte[] bytes = trimLineBytes(lineBuf.toByteArray());
        return bytes.length == 0 ? null : decodeJsonMessage(bytes);
    }

    /**
     * Gửi một Message đến địa chỉ host:port xác định và đóng kết nối (Fire and Forget).
     */
    public static void sendOneWay(String host, int port, Message message, int timeoutMs) throws IOException {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(host, port), timeoutMs);
            socket.setSoTimeout(timeoutMs);
            try (OutputStream out = new BufferedOutputStream(socket.getOutputStream(), STREAM_BUFFER_BYTES)) {
                sendMessage(out, message);
            }
        }
    }

    /**
     * Gửi một Message đến địa chỉ host:port và đợi phản hồi Message trả về (Request - Response).
     */
    public static Message sendAndReceive(String host, int port, Message request, int timeoutMs) throws IOException {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(host, port), timeoutMs);
            socket.setSoTimeout(timeoutMs);
            try (OutputStream out = new BufferedOutputStream(socket.getOutputStream(), STREAM_BUFFER_BYTES);
                 InputStream in = new BufferedInputStream(socket.getInputStream(), STREAM_BUFFER_BYTES)) {
                sendMessage(out, request);
                return receiveMessage(in);
            }
        }
    }

    private static byte[] extractBinarySlice(Message message) {
        if (message == null) return null;
        TaskResult result = message.getTaskResult();
        if (result == null) return null;
        byte[] slice = result.getBinarySlice();
        return (slice != null && slice.length > 0) ? slice : null;
    }

    private static Message decodeJsonMessage(String json) throws IOException {
        Message message = JsonUtils.getMapper().readValue(json, Message.class);
        if (!message.isProtocolVersionSpecified()) {
            message.protocolVersion = 0;
        }
        return message;
    }

    private static Message decodeJsonMessage(byte[] jsonBytes) throws IOException {
        Message message = JsonUtils.getMapper().readValue(jsonBytes, Message.class);
        if (!message.isProtocolVersionSpecified()) {
            message.protocolVersion = 0;
        }
        return message;
    }

    private static void readLineBytes(InputStream in, ByteArrayOutputStream out) throws IOException {
        int b;
        while ((b = in.read()) >= 0) {
            if (b == '\n') {
                return;
            }
            if (out.size() >= MAX_JSON_BYTES) {
                throw new IOException("JSON message line exceeds " + MAX_JSON_BYTES + " bytes");
            }
            out.write(b);
        }
    }

    private static byte[] trimLineBytes(byte[] raw) {
        int start = 0;
        int end = raw.length;
        while (start < end && (raw[start] == ' ' || raw[start] == '\t' || raw[start] == '\r')) {
            start++;
        }
        while (end > start && (raw[end - 1] == ' ' || raw[end - 1] == '\t' || raw[end - 1] == '\r')) {
            end--;
        }
        if (start == 0 && end == raw.length) {
            return raw;
        }
        byte[] trimmed = new byte[end - start];
        System.arraycopy(raw, start, trimmed, 0, trimmed.length);
        return trimmed;
    }
}
