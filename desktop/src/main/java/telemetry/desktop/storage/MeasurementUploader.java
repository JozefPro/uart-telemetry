package telemetry.desktop.storage;

import com.fasterxml.jackson.databind.ObjectMapper;
import telemetry.desktop.protocol.Measurement;
import telemetry.desktop.storage.MeasurementsApi.Sample;

import java.io.IOException;
import java.math.BigInteger;
import java.net.http.HttpTimeoutException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

public final class MeasurementUploader implements AutoCloseable {
    private static final int CAPACITY = 256;
    private static final int BATCH_SIZE = 10;
    private static final int WORKERS = 4;
    private static final long FLUSH_NANOS = TimeUnit.SECONDS.toNanos(3);
    private static final List<Long> RETRY_DELAY_MILLIS = List.of(2000L, 5000L);

    public enum Phase { OFF, RECORDING, DRAINING, FINISHED }
    public enum Outcome { ACKNOWLEDGED, UNCONFIRMED, REJECTED }

    public record Status(UUID recordingId, Phase phase, long decoded, int pending, int peak,
                         long acknowledged, long unconfirmed, long rejected, long dropped,
                         long timeouts, String problem, int ambiguousPending) {}

    public record Bounds(Instant from, Instant to, Set<UUID> sampleIds) {}

    private record Waiting(Sample sample, long queuedAt) {}
    private record Work(Recording recording, int number, List<Sample> samples) {}
    private record Reply(Outcome outcome, int attempts, int timeouts, long elapsedMillis,
                         Integer httpStatus, String problem, boolean ambiguous, Map<UUID, BigInteger> ids) {}
    private record Result(UUID sampleId, String receivedAt, Outcome outcome, int attempts,
                          int timeouts, long elapsedMillis, Integer httpStatus, String problem,
                          int batch, BigInteger databaseId) {}
    private record Summary(Status status, String startedAt, String stoppedAt, String from, String to,
                           long drainMillis, long acknowledgedAtStop, int backlogAtStop, int batches,
                           List<Result> samples) {}

    private static final class Recording {
        final UUID id = UUID.randomUUID();
        final Instant startedAt = Instant.now();
        final ArrayDeque<Waiting> waiting = new ArrayDeque<>();
        final LinkedHashMap<UUID, Result> admitted = new LinkedHashMap<>();
        Phase phase = Phase.RECORDING;
        Instant stoppedAt;
        long stoppedAtNanos;
        Instant from;
        Instant to;
        long decoded;
        int pending;
        int peak;
        long acknowledged;
        long unconfirmed;
        long rejected;
        long dropped;
        long timeouts;
        String problem;
        int ambiguousPending;
        int batches;
        int backlogAtStop;
        long acknowledgedAtStop;
        boolean finalizing;

        Status status() {
            return new Status(id, phase, decoded, pending, peak, acknowledged, unconfirmed,
                    rejected, dropped, timeouts, problem, ambiguousPending);
        }

        void include(Instant receivedAt) {
            if (from == null || receivedAt.isBefore(from)) {
                from = receivedAt;
            }
            if (to == null || receivedAt.isAfter(to)) {
                to = receivedAt;
            }
        }
    }

    private final MeasurementsApi api;
    private final Path directory;
    private final ExecutorService workers = Executors.newFixedThreadPool(WORKERS,
            Thread.ofPlatform().daemon().name("telemetry-upload-", 1).factory());
    private Recording recording;
    private Recording lastWithSamples;
    private boolean closed;

    public MeasurementUploader(MeasurementsApi api, Path directory) {
        this.api = api;
        this.directory = directory;
        for (int i = 0; i < WORKERS; i++) {
            workers.execute(this::runWorker);
        }
    }

    public synchronized void startRecording() {
        if (!closed && (recording == null || recording.phase == Phase.FINISHED)) {
            recording = new Recording();
        }
    }

    public synchronized void stopRecording() {
        Recording current = recording;
        if (closed || current == null || current.phase != Phase.RECORDING) {
            return;
        }
        current.stoppedAt = Instant.now();
        current.stoppedAtNanos = System.nanoTime();
        current.backlogAtStop = current.pending;
        current.acknowledgedAtStop = current.acknowledged;
        current.phase = Phase.DRAINING;
        notifyAll();
    }

    public synchronized void accept(Instant receivedAt, Measurement value) {
        Recording current = recording;
        if (closed || current == null || current.phase != Phase.RECORDING) {
            return;
        }
        current.decoded++;
        current.include(receivedAt);
        lastWithSamples = current;
        if (current.pending >= CAPACITY) {
            current.dropped++;
            current.problem = "Siuntimo eilė perpildyta.";
            return;
        }
        Sample sample = new Sample(UUID.randomUUID(), receivedAt, value);
        current.waiting.addLast(new Waiting(sample, System.nanoTime()));
        current.admitted.put(sample.id(), null);
        current.pending++;
        current.peak = Math.max(current.peak, current.pending);
        notifyAll();
    }

    public synchronized Status status() {
        return recording == null ? new Status(null, Phase.OFF, 0, 0, 0, 0, 0, 0, 0, 0, null, 0)
                : recording.status();
    }

    public synchronized Bounds historyBounds() {
        if (lastWithSamples == null) {
            return null;
        }
        return new Bounds(lastWithSamples.from, lastWithSamples.to, Set.copyOf(lastWithSamples.admitted.keySet()));
    }

    private synchronized Work nextWork() throws InterruptedException {
        while (!closed) {
            Recording current = recording;
            if (current != null) {
                boolean draining = current.phase == Phase.DRAINING;
                if (draining && current.pending == 0 && !current.finalizing) {
                    current.finalizing = true;
                    return new Work(current, 0, List.of());
                }
                if (!current.waiting.isEmpty()) {
                    long remaining = FLUSH_NANOS - (System.nanoTime() - current.waiting.getFirst().queuedAt());
                    if (draining || current.waiting.size() >= BATCH_SIZE || remaining <= 0) {
                        int size = Math.min(BATCH_SIZE, current.waiting.size());
                        List<Sample> samples = new ArrayList<>(size);
                        for (int i = 0; i < size; i++) {
                            samples.add(current.waiting.removeFirst().sample());
                        }
                        return new Work(current, ++current.batches, samples);
                    }
                    TimeUnit.NANOSECONDS.timedWait(this, remaining);
                    continue;
                }
            }
            wait();
        }
        return null;
    }

    private void runWorker() {
        try {
            Work work;
            while ((work = nextWork()) != null) {
                if (work.samples().isEmpty()) {
                    finish(work.recording());
                } else {
                    complete(work, send(work));
                }
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        }
    }

    private Reply send(Work work) {
        long started = System.nanoTime();
        int attempts = 0;
        int timeouts = 0;
        Integer status = null;
        Outcome outcome = Outcome.UNCONFIRMED;
        String problem = null;
        boolean ambiguous = false;
        Map<UUID, BigInteger> ids = Map.of();
        try {
            var request = api.batchRequest(work.samples());
            Set<UUID> expected = work.samples().stream().map(Sample::id).collect(Collectors.toSet());
            while (true) {
                attempts++;
                status = null;
                boolean uncertain = false;
                try {
                    var reply = api.postBatch(request, expected);
                    status = reply.status();
                    if (status == 200) {
                        outcome = Outcome.ACKNOWLEDGED;
                        ids = reply.ids();
                        problem = null;
                        break;
                    }
                    problem = "HTTP " + status;
                    if (status != 408 && status != 429 && status < 500) {
                        outcome = status >= 400 ? Outcome.REJECTED : Outcome.UNCONFIRMED;
                        break;
                    }
                    uncertain = status != 429;
                } catch (HttpTimeoutException exception) {
                    timeouts++;
                    uncertain = true;
                    problem = "Viršytas užklausos laikas.";
                } catch (IOException exception) {
                    uncertain = true;
                    problem = "Ryšio arba paketo patvirtinimo klaida.";
                }
                if (uncertain && !ambiguous) {
                    ambiguous = true;
                    synchronized (this) {
                        work.recording().ambiguousPending += work.samples().size();
                    }
                }
                if (attempts > RETRY_DELAY_MILLIS.size()) {
                    break;
                }
                Thread.sleep(RETRY_DELAY_MILLIS.get(attempts - 1));
            }
        } catch (IOException | RuntimeException exception) {
            problem = "Nepavyko paruošti ar patvirtinti paketo.";
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            problem = "Siuntimas nutrauktas.";
        }
        if (problem != null) {
            problem = "Paketas %d (%d mat.) · %s".formatted(work.number(), work.samples().size(), problem);
        }
        return new Reply(outcome, attempts, timeouts, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started),
                status, problem, ambiguous, ids);
    }

    private synchronized void complete(Work work, Reply reply) {
        Recording current = work.recording();
        int size = work.samples().size();
        for (Sample sample : work.samples()) {
            current.admitted.put(sample.id(), new Result(sample.id(), sample.receivedAt().toString(), reply.outcome(),
                    reply.attempts(), reply.timeouts(), reply.elapsedMillis(), reply.httpStatus(), reply.problem(),
                    work.number(), reply.ids().get(sample.id())));
        }
        current.pending -= size;
        if (reply.ambiguous()) {
            current.ambiguousPending -= size;
        }
        current.timeouts += (long) reply.timeouts() * size;
        if (reply.problem() != null) {
            current.problem = reply.problem();
        }
        switch (reply.outcome()) {
            case ACKNOWLEDGED -> current.acknowledged += size;
            case UNCONFIRMED -> current.unconfirmed += size;
            case REJECTED -> current.rejected += size;
        }
        notifyAll();
    }

    private void finish(Recording current) {
        Summary summary;
        synchronized (this) {
            Status s = current.status();
            var finalStatus = new Status(s.recordingId(), Phase.FINISHED, s.decoded(), s.pending(), s.peak(),
                    s.acknowledged(), s.unconfirmed(), s.rejected(), s.dropped(), s.timeouts(), s.problem(), s.ambiguousPending());
            summary = new Summary(finalStatus, current.startedAt.toString(), current.stoppedAt.toString(),
                    text(current.from), text(current.to),
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - current.stoppedAtNanos),
                    current.acknowledgedAtStop, current.backlogAtStop, current.batches,
                    List.copyOf(current.admitted.values()));
        }
        try {
            Files.createDirectories(directory);
            Path result = directory.resolve(current.id + ".json");
            Path temporary = Files.createTempFile(directory, "recording-", ".tmp");
            try {
                new ObjectMapper().writerWithDefaultPrettyPrinter().writeValue(temporary.toFile(), summary);
                Files.move(temporary, result, StandardCopyOption.ATOMIC_MOVE);
            } finally {
                Files.deleteIfExists(temporary);
            }
        } catch (IOException | RuntimeException exception) {
            synchronized (this) {
                current.problem = "Nepavyko išsaugoti įrašymo suvestinės.";
            }
        } finally {
            synchronized (this) {
                current.phase = Phase.FINISHED;
                notifyAll();
            }
        }
    }

    private static String text(Instant instant) {
        return instant == null ? null : instant.toString();
    }

    @Override
    public synchronized void close() {
        closed = true;
        notifyAll();
        workers.shutdownNow();
    }
}
