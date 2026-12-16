package com.rover.gateway.core.perf;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 低开销多线程 HTTP/1.1 Keep-Alive 压测客户端：
 * 每个并发线程独占一条 TCP_NODELAY 长连接，避免客户端成为瓶颈，精确采集逐请求纳秒级延迟。
 */
final class KeepAliveBenchClient {

    private static final int SOCKET_TIMEOUT_MILLIS = 10_000;
    private static final int WARMUP_AWAIT_SECONDS = 30;
    private static final int IO_BUFFER_BYTES = 16 * 1024;
    private static final int HEADER_LINE_LIMIT = 4096;

    private KeepAliveBenchClient() {
    }

    /** 发送单次探针请求并解析完整状态码、响应头与正文，用于压测前验证功能正确性。 */
    static ProbeResponse probe(String host, int port, String uri, Map<String, String> headers) throws IOException {
        byte[] requestBytes = buildGetRequest(host, port, uri, headers);
        try (Socket socket = openSocket(host, port)) {
            OutputStream out = socket.getOutputStream();
            BufferedInputStream in = new BufferedInputStream(socket.getInputStream(), IO_BUFFER_BYTES);
            out.write(requestBytes);
            out.flush();
            return readFullResponse(in);
        }
    }

    /** 在固定并发与长连接下执行预热 + 正式采样，返回 QPS 与 P50/P95/P99 分位指标。 */
    static BenchmarkResult runConcurrent(
            String scenarioName,
            String host,
            int port,
            String uri,
            Map<String, String> headers,
            int concurrency,
            int warmupRequestsPerThread,
            int measuredRequestsPerThread) throws Exception {
        byte[] requestBytes = buildGetRequest(host, port, uri, headers);
        int totalMeasured = concurrency * measuredRequestsPerThread;
        long[][] perThreadLatencies = new long[concurrency][measuredRequestsPerThread];
        AtomicInteger successCount = new AtomicInteger();
        AtomicInteger errorCount = new AtomicInteger();
        CountDownLatch warmupReady = new CountDownLatch(concurrency);
        CountDownLatch startGate = new CountDownLatch(1);
        AtomicBoolean aborted = new AtomicBoolean();
        AtomicLong wallStartNanos = new AtomicLong();
        AtomicLong wallEndNanos = new AtomicLong();

        ExecutorService pool = Executors.newFixedThreadPool(concurrency);
        try {
            @SuppressWarnings("unchecked")
            Future<Void>[] futures = new Future[concurrency];
            for (int t = 0; t < concurrency; t++) {
                final int threadIdx = t;
                futures[t] = pool.submit(() -> {
                    executeWorker(
                            host,
                            port,
                            requestBytes,
                            warmupRequestsPerThread,
                            measuredRequestsPerThread,
                            perThreadLatencies[threadIdx],
                            successCount,
                            errorCount,
                            warmupReady,
                            startGate,
                            aborted);
                    return null;
                });
            }

            if (!warmupReady.await(WARMUP_AWAIT_SECONDS, TimeUnit.SECONDS)) {
                aborted.set(true);
                throw new IllegalStateException("压测工作线程预热等待超时（超过 " + WARMUP_AWAIT_SECONDS + " 秒）");
            }
            wallStartNanos.set(System.nanoTime());
            startGate.countDown();
            for (Future<Void> future : futures) {
                future.get();
            }
            wallEndNanos.set(System.nanoTime());
        } finally {
            aborted.set(true);
            startGate.countDown();
            pool.shutdown();
            if (!pool.awaitTermination(5, TimeUnit.SECONDS)) {
                pool.shutdownNow();
            }
        }

        long elapsedNanos = Math.max(1L, wallEndNanos.get() - wallStartNanos.get());
        long[] allLatencies = new long[totalMeasured];
        int cursor = 0;
        for (int t = 0; t < concurrency; t++) {
            long[] bucket = perThreadLatencies[t];
            System.arraycopy(bucket, 0, allLatencies, cursor, bucket.length);
            cursor += bucket.length;
        }
        return BenchmarkResult.fromSamples(
                scenarioName,
                concurrency,
                successCount.get(),
                errorCount.get(),
                elapsedNanos,
                allLatencies);
    }

    private static void executeWorker(
            String host,
            int port,
            byte[] requestBytes,
            int warmupCount,
            int measuredCount,
            long[] latencies,
            AtomicInteger successCount,
            AtomicInteger errorCount,
            CountDownLatch warmupReady,
            CountDownLatch startGate,
            AtomicBoolean aborted) throws Exception {
        byte[] discardBuf = new byte[4096];
        Socket socket = null;
        boolean warmupSignaled = false;
        try {
            socket = openSocket(host, port);
            OutputStream out = socket.getOutputStream();
            BufferedInputStream in = new BufferedInputStream(socket.getInputStream(), IO_BUFFER_BYTES);
            for (int i = 0; i < warmupCount && !aborted.get(); i++) {
                ResponseMeta meta = exchangeFast(out, in, requestBytes, discardBuf);
                if (meta.closeRequested()) {
                    socket.close();
                    socket = openSocket(host, port);
                    out = socket.getOutputStream();
                    in = new BufferedInputStream(socket.getInputStream(), IO_BUFFER_BYTES);
                }
            }
            warmupSignaled = true;
            warmupReady.countDown();
            startGate.await();
            if (aborted.get()) {
                return;
            }

            int localSuccess = 0;
            int localErrors = 0;
            for (int i = 0; i < measuredCount && !aborted.get(); i++) {
                long reqStart = System.nanoTime();
                ResponseMeta meta = exchangeFast(out, in, requestBytes, discardBuf);
                latencies[i] = System.nanoTime() - reqStart;
                if (meta.statusCode() == 200) {
                    localSuccess++;
                } else {
                    localErrors++;
                }
                if (meta.closeRequested()) {
                    socket.close();
                    socket = openSocket(host, port);
                    out = socket.getOutputStream();
                    in = new BufferedInputStream(socket.getInputStream(), IO_BUFFER_BYTES);
                }
            }
            successCount.addAndGet(localSuccess);
            errorCount.addAndGet(localErrors);
        } catch (Throwable err) {
            aborted.set(true);
            throw err;
        } finally {
            if (!warmupSignaled) {
                warmupReady.countDown();
            }
            if (socket != null) {
                socket.close();
            }
        }
    }

    private static Socket openSocket(String host, int port) throws IOException {
        Socket socket = new Socket();
        socket.setTcpNoDelay(true);
        socket.setSoTimeout(SOCKET_TIMEOUT_MILLIS);
        socket.connect(new InetSocketAddress(host, port), SOCKET_TIMEOUT_MILLIS);
        return socket;
    }

    private static byte[] buildGetRequest(String host, int port, String uri, Map<String, String> headers) {
        StringBuilder sb = new StringBuilder(256);
        sb.append("GET ").append(uri).append(" HTTP/1.1\r\n");
        sb.append("Host: ").append(host).append(':').append(port).append("\r\n");
        sb.append("Connection: keep-alive\r\n");
        if (headers != null) {
            for (Map.Entry<String, String> entry : headers.entrySet()) {
                sb.append(entry.getKey()).append(": ").append(entry.getValue()).append("\r\n");
            }
        }
        sb.append("\r\n");
        return sb.toString().getBytes(StandardCharsets.US_ASCII);
    }

    private static ResponseMeta exchangeFast(
            OutputStream out,
            BufferedInputStream in,
            byte[] requestBytes,
            byte[] discardBuf) throws IOException {
        out.write(requestBytes);
        out.flush();
        String statusLine = readLine(in);
        int statusCode = parseStatusCode(statusLine);
        int contentLength = -1;
        boolean chunked = false;
        boolean closeRequested = false;

        while (true) {
            String line = readLine(in);
            if (line.isEmpty()) {
                break;
            }
            int colon = line.indexOf(':');
            if (colon <= 0) {
                continue;
            }
            String name = line.substring(0, colon).trim();
            String value = line.substring(colon + 1).trim();
            if ("Content-Length".equalsIgnoreCase(name)) {
                contentLength = Integer.parseInt(value);
            } else if ("Transfer-Encoding".equalsIgnoreCase(name)
                    && value.toLowerCase(Locale.ROOT).contains("chunked")) {
                chunked = true;
            } else if ("Connection".equalsIgnoreCase(name) && "close".equalsIgnoreCase(value)) {
                closeRequested = true;
            }
        }

        if (chunked) {
            drainChunked(in, discardBuf);
        } else if (contentLength > 0) {
            drainFixed(in, contentLength, discardBuf);
        }
        return new ResponseMeta(statusCode, closeRequested);
    }

    private static ProbeResponse readFullResponse(BufferedInputStream in) throws IOException {
        String statusLine = readLine(in);
        int statusCode = parseStatusCode(statusLine);
        Map<String, String> headers = new LinkedHashMap<>();
        int contentLength = -1;
        boolean chunked = false;

        while (true) {
            String line = readLine(in);
            if (line.isEmpty()) {
                break;
            }
            int colon = line.indexOf(':');
            if (colon <= 0) {
                continue;
            }
            String name = line.substring(0, colon).trim();
            String value = line.substring(colon + 1).trim();
            headers.put(name.toLowerCase(Locale.ROOT), value);
            if ("Content-Length".equalsIgnoreCase(name)) {
                contentLength = Integer.parseInt(value);
            } else if ("Transfer-Encoding".equalsIgnoreCase(name)
                    && value.toLowerCase(Locale.ROOT).contains("chunked")) {
                chunked = true;
            }
        }

        byte[] bodyBytes;
        if (chunked) {
            bodyBytes = readChunkedBody(in);
        } else if (contentLength > 0) {
            bodyBytes = readExact(in, contentLength);
        } else {
            bodyBytes = new byte[0];
        }
        return new ProbeResponse(statusCode, headers, new String(bodyBytes, StandardCharsets.UTF_8));
    }

    private static int parseStatusCode(String statusLine) throws IOException {
        int firstSpace = statusLine.indexOf(' ');
        if (firstSpace < 0 || firstSpace + 4 > statusLine.length()) {
            throw new IOException("非法 HTTP 状态行: " + statusLine);
        }
        return Integer.parseInt(statusLine.substring(firstSpace + 1, firstSpace + 4));
    }

    private static String readLine(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder(64);
        int prev = -1;
        int count = 0;
        while (true) {
            int ch = in.read();
            if (ch < 0) {
                throw new EOFException("对端提前关闭连接");
            }
            if (ch == '\n' && prev == '\r') {
                sb.setLength(sb.length() - 1);
                return sb.toString();
            }
            if (++count > HEADER_LINE_LIMIT) {
                throw new IOException("HTTP 响应头单行超长");
            }
            sb.append((char) ch);
            prev = ch;
        }
    }

    private static void drainFixed(InputStream in, int length, byte[] buf) throws IOException {
        int remaining = length;
        while (remaining > 0) {
            int read = in.read(buf, 0, Math.min(remaining, buf.length));
            if (read < 0) {
                throw new EOFException("响应体未读完连接即关闭");
            }
            remaining -= read;
        }
    }

    private static void drainChunked(InputStream in, byte[] buf) throws IOException {
        while (true) {
            String sizeLine = readLine(in);
            int semi = sizeLine.indexOf(';');
            String hex = (semi >= 0 ? sizeLine.substring(0, semi) : sizeLine).trim();
            int chunkSize = Integer.parseInt(hex, 16);
            if (chunkSize == 0) {
                while (!readLine(in).isEmpty()) {
                    // 消费可选 trailer 头直到空行
                }
                return;
            }
            drainFixed(in, chunkSize, buf);
            readLine(in);
        }
    }

    private static byte[] readExact(InputStream in, int length) throws IOException {
        byte[] data = new byte[length];
        int offset = 0;
        while (offset < length) {
            int read = in.read(data, offset, length - offset);
            if (read < 0) {
                throw new EOFException("响应体未读完连接即关闭");
            }
            offset += read;
        }
        return data;
    }

    private static byte[] readChunkedBody(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        while (true) {
            String sizeLine = readLine(in);
            int semi = sizeLine.indexOf(';');
            String hex = (semi >= 0 ? sizeLine.substring(0, semi) : sizeLine).trim();
            int chunkSize = Integer.parseInt(hex, 16);
            if (chunkSize == 0) {
                while (!readLine(in).isEmpty()) {
                    // 消费可选 trailer 头
                }
                return out.toByteArray();
            }
            out.write(readExact(in, chunkSize));
            readLine(in);
        }
    }

    private static long percentile(long[] sorted, double p) {
        int idx = (int) Math.ceil(p * sorted.length) - 1;
        int clamped = Math.max(0, Math.min(sorted.length - 1, idx));
        return sorted[clamped];
    }

    private record ResponseMeta(int statusCode, boolean closeRequested) {
    }

    record ProbeResponse(int statusCode, Map<String, String> headers, String body) {
        String header(String name) {
            return headers.get(name.toLowerCase(Locale.ROOT));
        }
    }

    record BenchmarkResult(
            String scenario,
            int concurrency,
            int totalRequests,
            int successCount,
            int errorCount,
            long elapsedNanos,
            double qps,
            double avgLatencyMicros,
            double p50Millis,
            double p95Millis,
            double p99Millis,
            long[] sortedLatenciesNanos) {

        static BenchmarkResult fromSamples(
                String scenario,
                int concurrency,
                int successCount,
                int errorCount,
                long elapsedNanos,
                long[] samples) {
            Arrays.sort(samples);
            long latencySumNanos = 0L;
            for (long sample : samples) {
                latencySumNanos += sample;
            }
            int total = samples.length;
            double elapsedSeconds = Math.max(1L, elapsedNanos) / 1_000_000_000.0d;
            return new BenchmarkResult(
                    scenario,
                    concurrency,
                    total,
                    successCount,
                    errorCount,
                    elapsedNanos,
                    total / elapsedSeconds,
                    (latencySumNanos / (double) total) / 1_000.0d,
                    percentile(samples, 0.50d) / 1_000_000.0d,
                    percentile(samples, 0.95d) / 1_000_000.0d,
                    percentile(samples, 0.99d) / 1_000_000.0d,
                    samples);
        }

        /** 合并 ABBA 对称轮次的原始样本，精确重算总 QPS 与全样本分位数。 */
        static BenchmarkResult combine(String scenario, BenchmarkResult first, BenchmarkResult second) {
            long[] merged = new long[first.sortedLatenciesNanos.length + second.sortedLatenciesNanos.length];
            System.arraycopy(first.sortedLatenciesNanos, 0, merged, 0, first.sortedLatenciesNanos.length);
            System.arraycopy(
                    second.sortedLatenciesNanos,
                    0,
                    merged,
                    first.sortedLatenciesNanos.length,
                    second.sortedLatenciesNanos.length);
            return fromSamples(
                    scenario,
                    first.concurrency,
                    first.successCount + second.successCount,
                    first.errorCount + second.errorCount,
                    first.elapsedNanos + second.elapsedNanos,
                    merged);
        }
    }
}
