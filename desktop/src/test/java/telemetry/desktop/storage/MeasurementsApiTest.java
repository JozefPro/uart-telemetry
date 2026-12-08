package telemetry.desktop.storage;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import telemetry.desktop.protocol.PacketDecoder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

class MeasurementsApiTest {
    private static final Instant RECEIVED = Instant.parse("2026-01-02T03:04:05.321999Z");
    private static final String BATCH = "/measurements/batch";
    private static final String WAIT = "SENSOR; GPS=WAIT; AX=0.125 g; AY=-0.25 g; AZ=1.0 g";
    private final ObjectMapper json = new ObjectMapper();
    private final ConcurrentHashMap<String, Integer> stored = new ConcurrentHashMap<>();
    private final AtomicInteger nextId = new AtomicInteger(1);

    private HttpServer server;
    private ExecutorService handlers;
    private MeasurementsApi api;
    @TempDir Path journals;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        handlers = Executors.newCachedThreadPool();
        server.setExecutor(handlers);
        api = new MeasurementsApi(origin());
        server.start();
    }

    @AfterEach
    void stop() {
        api.close();
        server.stop(0);
        handlers.shutdownNow();
    }

    @Test
    void offPacketsAreIgnoredAndStopFlushesPartialBatchWithAnIdenticalRetry() throws Exception {
        var bodies = new LinkedBlockingQueue<byte[]>();
        var calls = new AtomicInteger();
        var contentType = new AtomicReference<String>();
        server.createContext(BATCH, exchange -> {
            try (exchange) {
                contentType.set(exchange.getRequestHeaders().getFirst("Content-Type"));
                byte[] body = exchange.getRequestBody().readAllBytes();
                var committed = committed(json.readTree(body));
                bodies.add(body);
                if (calls.incrementAndGet() == 1) {
                    exchange.sendResponseHeaders(503, -1);
                } else {
                    respond(exchange, committed);
                }
            }
        });
        try (var uploader = new MeasurementUploader(api, journals)) {
            var sample = new PacketDecoder().decode(WAIT);
            uploader.accept(RECEIVED.minusSeconds(1), sample);
            assertEquals(MeasurementUploader.Phase.OFF, uploader.status().phase());
            assertNull(uploader.historyBounds());
            assertNull(bodies.poll(150, TimeUnit.MILLISECONDS));
            uploader.startRecording();
            uploader.accept(RECEIVED, sample);
            uploader.stopRecording();
            uploader.accept(RECEIVED.plusSeconds(1), sample);
            byte[] first = bodies.poll(2, TimeUnit.SECONDS);
            assertNotNull(first, "Stop must bypass the three-second deadline");
            assertArrayEquals(first, bodies.poll(5, TimeUnit.SECONDS));
            var wrapper = json.readTree(first);
            assertEquals(1, wrapper.size());
            assertEquals(1, wrapper.get("measurements").size());
            var wire = wrapper.get("measurements").get(0);
            assertEquals("application/json", contentType.get());
            assertEquals(9, wire.size());
            assertDoesNotThrow(() -> UUID.fromString(wire.get("sample_id").asText()));
            assertEquals("2026-01-02T03:04:05.321Z", wire.get("received_at").asText());
            assertEquals(-0.25, wire.get("ay").doubleValue());
            for (String key : new String[]{"latitude", "longitude", "eet", "satellites"}) {
                assertTrue(wire.get(key).isNull(), key);
            }
            await(() -> uploader.status().phase() == MeasurementUploader.Phase.FINISHED);
            assertEquals(1, uploader.status().decoded());
            assertEquals(1, uploader.status().acknowledged());
            assertEquals(1, stored.size());
            Path audit = journals.resolve(uploader.status().recordingId() + ".json");
            var row = json.readTree(audit.toFile()).get("samples").get(0);
            assertEquals(2, row.get("attempts").asInt());
            assertEquals(stored.get(wire.get("sample_id").asText()).intValue(), row.get("databaseId").asInt());
            assertEquals(RECEIVED, uploader.historyBounds().from());
            assertEquals(RECEIVED, uploader.historyBounds().to());

            UUID firstRecording = uploader.status().recordingId();
            uploader.startRecording();
            uploader.stopRecording();
            await(() -> uploader.status().phase() == MeasurementUploader.Phase.FINISHED);
            assertNotEquals(firstRecording, uploader.status().recordingId());
            assertEquals(0, uploader.status().decoded());
            assertTrue(Files.isRegularFile(audit));
        }
    }

    @Test
    void laterBatchCanFinishWhileFirstIsStillInFlight() throws Exception {
        var firstStarted = new CountDownLatch(1);
        var releaseFirst = new CountDownLatch(1);
        server.createContext(BATCH, exchange -> {
            try (exchange) {
                var body = json.readTree(exchange.getRequestBody());
                var first = body.get("measurements").get(0).get("received_at").asText();
                if (first.equals("2026-01-02T03:04:05.321Z")) {
                    firstStarted.countDown();
                    releaseFirst.await(6, TimeUnit.SECONDS);
                }
                respond(exchange, committed(body));
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            }
        });
        try (var uploader = new MeasurementUploader(api, journals)) {
            uploader.startRecording();
            var sample = new PacketDecoder().decode(WAIT);
            for (int i = 0; i < 10; i++) {
                uploader.accept(RECEIVED.plusMillis(i), sample);
            }
            assertTrue(firstStarted.await(3, TimeUnit.SECONDS));
            for (int i = 10; i < 20; i++) {
                uploader.accept(RECEIVED.plusMillis(i), sample);
            }
            uploader.stopRecording();
            await(() -> uploader.status().acknowledged() == 10);
            assertEquals(10, uploader.status().pending());
            releaseFirst.countDown();
            await(() -> uploader.status().phase() == MeasurementUploader.Phase.FINISHED);
            assertEquals(20, uploader.status().acknowledged());
            assertEquals(20, stored.size());
            var results = json.readTree(journals.resolve(uploader.status().recordingId() + ".json").toFile()).get("samples");
            assertEquals(1, results.get(0).get("batch").asInt());
            assertEquals(2, results.get(19).get("batch").asInt());
        } finally {
            releaseFirst.countDown();
        }
    }

    @Test
    void openRecordingFlushesAtAgeLimitAndConflictIsPermanent() throws Exception {
        var received = new LinkedBlockingQueue<Long>();
        var calls = new AtomicInteger();
        server.createContext(BATCH, exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                calls.incrementAndGet();
                received.add(System.nanoTime());
                exchange.sendResponseHeaders(409, -1);
            }
        });
        try (var uploader = new MeasurementUploader(api, journals)) {
            uploader.startRecording();
            long before = System.nanoTime();
            uploader.accept(RECEIVED, new PacketDecoder().decode(WAIT));
            Long requestAt = received.poll(5, TimeUnit.SECONDS);
            assertNotNull(requestAt);
            assertTrue(requestAt - before >= TimeUnit.SECONDS.toNanos(3));
            uploader.stopRecording();
            await(() -> uploader.status().phase() == MeasurementUploader.Phase.FINISHED);
            assertEquals(1, calls.get());
            assertEquals(1, uploader.status().rejected());
            assertEquals(0, uploader.status().acknowledged());
            assertTrue(uploader.status().problem().contains("Paketas 1 (1 mat.) · HTTP 409"));
        }
    }

    @Test
    void timedOutBatchStaysUnconfirmedUntilItsReplayReceivesAValidResponse() throws Exception {
        var calls = new AtomicInteger();
        var bodies = new LinkedBlockingQueue<byte[]>();
        server.createContext(BATCH, exchange -> {
            try (exchange) {
                byte[] body = exchange.getRequestBody().readAllBytes();
                var result = committed(json.readTree(body));
                bodies.add(body);
                if (calls.incrementAndGet() == 1) {
                    Thread.sleep(800);
                }
                respond(exchange, result);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            }
        });
        try (var shortDeadline = new MeasurementsApi(origin(), Duration.ofMillis(350));
             var uploader = new MeasurementUploader(shortDeadline, journals)) {
            uploader.startRecording();
            uploader.accept(RECEIVED, new PacketDecoder().decode(WAIT));
            uploader.stopRecording();
            await(() -> uploader.status().ambiguousPending() == 1);
            assertEquals(0, uploader.status().acknowledged());
            byte[] first = bodies.poll(3, TimeUnit.SECONDS);
            assertNotNull(first);
            assertArrayEquals(first, bodies.poll(5, TimeUnit.SECONDS));
            await(() -> uploader.status().phase() == MeasurementUploader.Phase.FINISHED);
            assertEquals(1, uploader.status().timeouts());
            assertEquals(1, uploader.status().acknowledged());
            assertEquals(0, uploader.status().unconfirmed());
            assertEquals(1, stored.size());
        }
    }

    @Test
    void duplicateAcknowledgementsCannotConfirmABatch() throws Exception {
        var firstReply = new CountDownLatch(1);
        var repair = new AtomicInteger();
        server.createContext(BATCH, exchange -> {
            try (exchange) {
                var valid = committed(json.readTree(exchange.getRequestBody()));
                var wrong = json.createObjectNode();
                var row = valid.get("records").get(0);
                if (repair.getAndIncrement() == 0) {
                    wrong.putArray("records").add(row).add(row);
                    respond(exchange, wrong);
                    firstReply.countDown();
                } else {
                    respond(exchange, valid);
                }
            }
        });
        try (var uploader = new MeasurementUploader(api, journals)) {
            uploader.startRecording();
            var sample = new PacketDecoder().decode(WAIT);
            uploader.accept(RECEIVED, sample);
            uploader.accept(RECEIVED.plusMillis(1), sample);
            uploader.stopRecording();
            assertTrue(firstReply.await(3, TimeUnit.SECONDS));
            await(() -> uploader.status().ambiguousPending() == 2);
            assertEquals(0, uploader.status().acknowledged());
            await(() -> uploader.status().phase() == MeasurementUploader.Phase.FINISHED);
            assertEquals(2, uploader.status().acknowledged());
            assertEquals(2, stored.size());
        }
    }

    @Test
    void requestsInclusiveBoundsAndPreservesOrderedFixAndWait() throws Exception {
        var query = new AtomicReference<String>();
        server.createContext("/measurements", exchange -> {
            try (exchange) {
                query.set(exchange.getRequestURI().getQuery());
                var body = """
                        [{"id":9,"sample_id":"4e359e3b-0812-4770-a1b8-de75b8b5698d","received_at":"2026-01-02T03:04:05.321Z","ax":0.125,"ay":-0.25,"az":1,
                        "latitude":-12.5,"longitude":135.125,"eet":"08:09:60","satellites":5},
                        {"id":10,"sample_id":"4e359e3b-0812-4770-a1b8-de75b8b5698e","received_at":"2026-01-02T03:04:05.321Z","ax":0.5,"ay":0,"az":1,
                        "latitude":null,"longitude":null,"eet":null,"satellites":null}]
                        """.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        var rows = api.history(RECEIVED, RECEIVED);
        assertEquals("from=2026-01-02T03:04:05.321Z&to=2026-01-02T03:04:05.321Z&limit=1000", query.get());
        assertEquals(2, rows.size());
        var gps = rows.getFirst().measurement().gps().orElseThrow();
        assertEquals(-12.5, gps.latitude());
        assertEquals(135.125, gps.longitude());
        assertEquals("08:09:60", gps.eet());
        assertEquals(5, gps.satellites());
        assertTrue(rows.getLast().measurement().gps().isEmpty());
        assertEquals(0.5, rows.getLast().measurement().ax());
    }

    private JsonNode committed(JsonNode wrapper) {
        var result = json.createObjectNode();
        var records = result.putArray("records");
        for (JsonNode value : wrapper.get("measurements")) {
            ObjectNode row = value.deepCopy();
            row.put("id", stored.computeIfAbsent(value.get("sample_id").asText(), id -> nextId.getAndIncrement()));
            records.add(row);
        }
        return result;
    }

    private void respond(HttpExchange exchange, JsonNode body) throws IOException {
        byte[] bytes = json.writeValueAsBytes(body);
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    private String origin() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/";
    }

    private static void await(BooleanSupplier done) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        while (!done.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertTrue(done.getAsBoolean());
    }
}
