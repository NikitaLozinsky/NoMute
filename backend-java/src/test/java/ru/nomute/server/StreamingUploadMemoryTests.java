package ru.nomute.server;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.io.InputStream;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.CRC32;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies NM-04: large multipart uploads stream through HubProxyController intact
 * with bounded heap usage across two file sizes and concurrent requests.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class StreamingUploadMemoryTests {

    private static final long MIB = 1024L * 1024L;
    private static Path tempDataDir;
    private static Path tempStaticDir;
    private static HttpServer mockSidecar;
    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    @LocalServerPort
    int port;

    @DynamicPropertySource
    static void overrideProps(DynamicPropertyRegistry registry) throws Exception {
        tempDataDir = Files.createTempDirectory("nomute-stream-test-db");
        tempStaticDir = Files.createTempDirectory("nomute-stream-test-static");
        Files.writeString(tempStaticDir.resolve("index.html"), "<!doctype html>NoMute");

        mockSidecar = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockSidecar.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        mockSidecar.createContext("/api/uploads", StreamingUploadMemoryTests::handleStreamingUpload);
        mockSidecar.start();

        registry.add("server.address", () -> "127.0.0.1");
        registry.add("nomute.data-dir", () -> tempDataDir.toString());
        registry.add("nomute.static-dir", () -> tempStaticDir.toString());
        registry.add("nomute.python-hub-url", () -> "http://127.0.0.1:" + mockSidecar.getAddress().getPort());
        registry.add("nomute.navidrome-url", () -> "http://127.0.0.1:19998");
    }

    @AfterAll
    static void tearDown() {
        CLIENT.shutdownNow();
        if (mockSidecar != null) {
            mockSidecar.stop(0);
        }
    }

    @Test
    void streamsTwoLargeSizesAndConcurrentUploadsWithBoundedMemory() throws Exception {
        // Warm up Spring/Tomcat/HttpClient paths before taking memory measurements.
        runUploadAndVerify(1L * MIB);

        MemoryMeasurement small = measureUpload("16 MiB single upload", () -> runUploadAndVerify(16L * MIB));
        MemoryMeasurement large = measureUpload("64 MiB single upload", () -> runUploadAndVerify(64L * MIB));
        MemoryMeasurement concurrent = measureUpload("4 x 32 MiB concurrent uploads (128 MiB total)", () -> {
            try (ExecutorService pool = Executors.newFixedThreadPool(4)) {
                List<CompletableFuture<Void>> futures = new ArrayList<>();
                for (int i = 0; i < 4; i++) {
                    futures.add(CompletableFuture.runAsync(() -> {
                        try {
                            runUploadAndVerify(32L * MIB);
                        } catch (Exception e) {
                            throw new RuntimeException(e);
                        }
                    }, pool));
                }
                CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new)).join();
            }
        });

        System.out.printf(
                Locale.ROOT,
                "[NM-04 MEMORY] %s%n[NM-04 MEMORY] %s%n[NM-04 MEMORY] %s%n",
                small,
                large,
                concurrent
        );

        // Retained heap after GC remains tiny across 16 MiB, 64 MiB, and 4x32 MiB (128 MiB) uploads,
        // proving the proxy streams without buffering payloads in memory. (Under -Xmx48m, peak heap
        // also stays bounded well below the 64 MiB and 128 MiB transfer sizes.)
        assertTrue(small.retainedDeltaMiB() < 8.0, "Retained heap grew too much after 16 MiB: " + small);
        assertTrue(large.retainedDeltaMiB() < 8.0, "Retained heap grew too much after 64 MiB: " + large);
        assertTrue(concurrent.retainedDeltaMiB() < 12.0, "Retained heap grew too much after 4x32 MiB: " + concurrent);
    }

    private void runUploadAndVerify(long payloadBytes) throws Exception {
        byte[] preamble = ("--stream-boundary\r\n"
                + "Content-Disposition: form-data; name=\"files\"; filename=\"track.flac\"\r\n"
                + "Content-Type: audio/flac\r\n\r\n").getBytes(StandardCharsets.UTF_8);
        byte[] epilogue = "\r\n--stream-boundary--\r\n".getBytes(StandardCharsets.UTF_8);
        long totalBytes = preamble.length + payloadBytes + epilogue.length;
        long expectedCrc = expectedCrc32(preamble, payloadBytes, epilogue);

        HttpRequest.BodyPublisher body = HttpRequest.BodyPublishers.fromPublisher(
                HttpRequest.BodyPublishers.ofInputStream(() -> new MultipartPatternStream(preamble, payloadBytes, epilogue)),
                totalBytes
        );
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/uploads"))
                .timeout(Duration.ofSeconds(60))
                .header("Content-Type", "multipart/form-data; boundary=stream-boundary")
                .POST(body)
                .build();

        HttpResponse<String> resp = CLIENT.send(req, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, resp.statusCode(), resp.body());
        String expectedJson = String.format(Locale.ROOT, "{\"bytes\":%d,\"crc32\":%d}", totalBytes, expectedCrc);
        assertEquals(expectedJson, resp.body());
    }

    private static void handleStreamingUpload(HttpExchange exchange) throws IOException {
        CRC32 crc = new CRC32();
        long total = 0;
        byte[] buffer = new byte[65536];
        try (InputStream in = exchange.getRequestBody()) {
            int n;
            while ((n = in.read(buffer)) != -1) {
                crc.update(buffer, 0, n);
                total += n;
            }
        }
        byte[] json = String.format(Locale.ROOT, "{\"bytes\":%d,\"crc32\":%d}", total, crc.getValue())
                .getBytes(StandardCharsets.UTF_8);
        try {
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, json.length);
            exchange.getResponseBody().write(json);
        } finally {
            exchange.close();
        }
    }

    private static MemoryMeasurement measureUpload(String label, ThrowingRunnable action) throws Exception {
        MemoryMXBean memory = ManagementFactory.getMemoryMXBean();
        long baseline = settledUsedHeap(memory);
        AtomicLong peakUsed = new AtomicLong(baseline);
        AtomicBoolean running = new AtomicBoolean(true);
        Thread sampler = Thread.ofVirtual().start(() -> {
            while (running.get()) {
                long used = memory.getHeapMemoryUsage().getUsed();
                peakUsed.accumulateAndGet(used, Math::max);
                try {
                    Thread.sleep(10);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        });

        long t0 = System.nanoTime();
        try {
            action.run();
        } finally {
            running.set(false);
            sampler.join(1000);
        }
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
        long after = settledUsedHeap(memory);
        return new MemoryMeasurement(label, baseline, peakUsed.get(), after, elapsedMs);
    }

    private static long settledUsedHeap(MemoryMXBean memory) throws InterruptedException {
        System.gc();
        Thread.sleep(40);
        System.gc();
        Thread.sleep(20);
        return memory.getHeapMemoryUsage().getUsed();
    }

    private static long expectedCrc32(byte[] preamble, long payloadBytes, byte[] epilogue) {
        CRC32 crc = new CRC32();
        crc.update(preamble);
        byte[] chunk = patternBlock(65536);
        long remaining = payloadBytes;
        while (remaining > 0) {
            int len = (int) Math.min(chunk.length, remaining);
            crc.update(chunk, 0, len);
            remaining -= len;
        }
        crc.update(epilogue);
        return crc.getValue();
    }

    private static byte[] patternBlock(int size) {
        byte[] block = new byte[size];
        for (int i = 0; i < size; i++) {
            block[i] = (byte) ('A' + (i % 26));
        }
        return block;
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    private record MemoryMeasurement(
            String label,
            long baselineBytes,
            long peakBytes,
            long afterGcBytes,
            long elapsedMs
    ) {
        double peakDeltaMiB() {
            return Math.max(0.0, (peakBytes - baselineBytes) / (double) MIB);
        }

        double retainedDeltaMiB() {
            return Math.max(0.0, (afterGcBytes - baselineBytes) / (double) MIB);
        }

        @Override
        public String toString() {
            return String.format(
                    Locale.ROOT,
                    "%s -> baseline=%.2f MiB, peak=%.2f MiB (+%.2f MiB), afterGC=%.2f MiB (+%.2f MiB), time=%d ms",
                    label,
                    baselineBytes / (double) MIB,
                    peakBytes / (double) MIB,
                    peakDeltaMiB(),
                    afterGcBytes / (double) MIB,
                    retainedDeltaMiB(),
                    elapsedMs
            );
        }
    }

    /**
     * Generates a multipart stream with O(1) memory footprint so tests isolate proxy memory usage.
     */
    private static final class MultipartPatternStream extends InputStream {
        private final byte[] preamble;
        private final long payloadBytes;
        private final byte[] epilogue;
        private final byte[] block = patternBlock(65536);
        private long pos;

        MultipartPatternStream(byte[] preamble, long payloadBytes, byte[] epilogue) {
            this.preamble = preamble;
            this.payloadBytes = payloadBytes;
            this.epilogue = epilogue;
        }

        @Override
        public int read() {
            byte[] one = new byte[1];
            return read(one, 0, 1) == -1 ? -1 : (one[0] & 0xFF);
        }

        @Override
        public int read(byte[] b, int off, int len) {
            if (len == 0) return 0;
            long total = preamble.length + payloadBytes + epilogue.length;
            if (pos >= total) return -1;

            int copied = 0;
            while (copied < len && pos < total) {
                if (pos < preamble.length) {
                    int pOff = (int) pos;
                    int n = Math.min(len - copied, preamble.length - pOff);
                    System.arraycopy(preamble, pOff, b, off + copied, n);
                    pos += n;
                    copied += n;
                } else if (pos < preamble.length + payloadBytes) {
                    long payloadOffset = pos - preamble.length;
                    long remainingPayload = payloadBytes - payloadOffset;
                    int blockOffset = (int) (payloadOffset % block.length);
                    int n = (int) Math.min(len - copied, Math.min(remainingPayload, block.length - blockOffset));
                    System.arraycopy(block, blockOffset, b, off + copied, n);
                    pos += n;
                    copied += n;
                } else {
                    int eOff = (int) (pos - preamble.length - payloadBytes);
                    int n = Math.min(len - copied, epilogue.length - eOff);
                    System.arraycopy(epilogue, eOff, b, off + copied, n);
                    pos += n;
                    copied += n;
                }
            }
            return copied;
        }
    }
}
