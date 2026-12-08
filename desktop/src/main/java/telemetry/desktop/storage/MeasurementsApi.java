package telemetry.desktop.storage;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import telemetry.desktop.protocol.Measurement;

import java.io.IOException;
import java.math.BigInteger;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

public final class MeasurementsApi implements AutoCloseable {
    public static final String DEFAULT_URL = "http://127.0.0.1:18080";
    public static final int SESSION_LIMIT = 1000;
    private static final DateTimeFormatter UTC_MILLIS = new DateTimeFormatterBuilder()
            .appendInstant(3).toFormatter();

    public record Stored(UUID sampleId, Instant receivedAt, Measurement measurement) {}
    record Sample(UUID id, Instant receivedAt, Measurement value) {}
    record BatchResponse(int status, Map<UUID, BigInteger> ids) {}

    private final HttpClient client;
    private final ObjectMapper json = new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private final URI endpoint;
    private final Duration uploadDeadline;

    public MeasurementsApi(String baseUrl) {
        this(baseUrl, Duration.ofSeconds(60));
    }

    MeasurementsApi(String baseUrl, Duration uploadDeadline) {
        URI base = URI.create(baseUrl);
        if (!("http".equalsIgnoreCase(base.getScheme()) || "https".equalsIgnoreCase(base.getScheme()))
                || base.getHost() == null || base.getUserInfo() != null
                || base.getQuery() != null || base.getFragment() != null) {
            throw new IllegalArgumentException("API adresas turi būti HTTP(S) URL.");
        }
        endpoint = URI.create(base.toString().replaceFirst("/+$", "") + "/measurements");
        this.uploadDeadline = uploadDeadline;
        client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    }

    HttpRequest batchRequest(List<Sample> samples) throws IOException {
        var root = json.createObjectNode();
        var items = root.putArray("measurements");
        for (Sample sample : samples) {
            items.add(writeSample(sample));
        }
        return HttpRequest.newBuilder(URI.create(endpoint + "/batch"))
                .timeout(uploadDeadline)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(root)))
                .build();
    }

    private JsonNode writeSample(Sample sample) {
        Measurement value = sample.value();
        var fields = json.createObjectNode();
        fields.put("sample_id", sample.id().toString());
        fields.put("received_at", UTC_MILLIS.format(sample.receivedAt()));
        fields.put("ax", value.ax());
        fields.put("ay", value.ay());
        fields.put("az", value.az());
        if (value.gps().isPresent()) {
            var gps = value.gps().orElseThrow();
            fields.put("latitude", gps.latitude());
            fields.put("longitude", gps.longitude());
            fields.put("eet", gps.eet());
            fields.put("satellites", gps.satellites());
        } else {
            for (String key : List.of("latitude", "longitude", "eet", "satellites")) {
                fields.putNull(key);
            }
        }
        return fields;
    }

    BatchResponse postBatch(HttpRequest request, Set<UUID> expected) throws IOException, InterruptedException {
        var response = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
        if (response.statusCode() != 200) {
            return new BatchResponse(response.statusCode(), Map.of());
        }
        JsonNode body = json.readTree(response.body());
        JsonNode rows = body == null ? null : body.path("records");
        if (rows == null || !rows.isArray() || rows.size() != expected.size()) {
            throw invalidBatchResponse();
        }
        Map<UUID, BigInteger> confirmed = new HashMap<>();
        Set<BigInteger> databaseIds = new HashSet<>();
        for (JsonNode row : rows) {
            UUID sampleId;
            try {
                String text = row.path("sample_id").asText();
                sampleId = UUID.fromString(text);
                if (!sampleId.toString().equals(text)) {
                    throw invalidBatchResponse();
                }
            } catch (IllegalArgumentException exception) {
                throw invalidBatchResponse();
            }
            JsonNode id = row.path("id");
            if (!id.isIntegralNumber() || id.bigIntegerValue().signum() <= 0
                    || !databaseIds.add(id.bigIntegerValue()) || !expected.contains(sampleId)
                    || confirmed.put(sampleId, id.bigIntegerValue()) != null) {
                throw invalidBatchResponse();
            }
        }
        return new BatchResponse(200, Map.copyOf(confirmed));
    }

    private static IOException invalidBatchResponse() {
        return new IOException("Netinkamas paketo patvirtinimas.");
    }

    public List<Stored> history(Instant from, Instant to) throws IOException, InterruptedException {
        URI target = from == null ? endpoint : URI.create(endpoint + "?from=" + UTC_MILLIS.format(from)
                + "&to=" + UTC_MILLIS.format(to) + "&limit=" + SESSION_LIMIT);
        HttpRequest request = HttpRequest.newBuilder(target).timeout(Duration.ofSeconds(5)).GET().build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
        if (response.statusCode() != 200) {
            throw new IOException("HTTP " + response.statusCode());
        }
        JsonNode rows = json.readTree(response.body());
        if (rows == null || !rows.isArray()) {
            throw invalidResponse();
        }
        List<Stored> history = new ArrayList<>(rows.size());
        for (JsonNode row : rows) {
            Instant receivedAt;
            UUID sampleId;
            try {
                receivedAt = Instant.parse(row.path("received_at").asText());
                sampleId = UUID.fromString(row.path("sample_id").asText());
            } catch (DateTimeParseException | IllegalArgumentException exception) {
                throw invalidResponse();
            }
            if (!history.isEmpty() && receivedAt.isBefore(history.getLast().receivedAt())) {
                throw invalidResponse();
            }
            history.add(new Stored(sampleId, receivedAt, new Measurement(readGps(row),
                    number(row.path("ax")), number(row.path("ay")), number(row.path("az")))));
        }
        return List.copyOf(history);
    }

    private static Optional<Measurement.GpsData> readGps(JsonNode row) throws IOException {
        var latitude = row.path("latitude");
        var longitude = row.path("longitude");
        var eet = row.path("eet");
        var satellites = row.path("satellites");
        if (latitude.isNull() && longitude.isNull() && eet.isNull() && satellites.isNull()) {
            return Optional.empty();
        }
        double lat = number(latitude);
        double lon = number(longitude);
        if (Math.abs(lat) > 90 || Math.abs(lon) > 180 || !eet.isTextual()
                || !eet.textValue().matches("(?:[01][0-9]|2[0-3]):[0-5][0-9]:(?:[0-5][0-9]|60)")
                || !satellites.isIntegralNumber() || !satellites.canConvertToLong()
                || satellites.longValue() < 0 || satellites.longValue() > 0xffff_ffffL) {
            throw invalidResponse();
        }
        return Optional.of(new Measurement.GpsData(eet.textValue(), lat, lon, satellites.longValue()));
    }

    private static double number(JsonNode node) throws IOException {
        if (!node.isNumber() || !Double.isFinite(node.doubleValue())) {
            throw invalidResponse();
        }
        return node.doubleValue();
    }

    private static IOException invalidResponse() {
        return new IOException("Netinkami istorijos duomenys.");
    }

    @Override
    public void close() {
        client.shutdownNow();
    }
}
