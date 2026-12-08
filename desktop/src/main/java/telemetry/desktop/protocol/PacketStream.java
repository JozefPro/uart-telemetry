package telemetry.desktop.protocol;

import java.time.Instant;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

public final class PacketStream {
    public record ReceivedLine(String raw, double elapsedSeconds, Instant receivedAt,
                               Measurement measurement, String error) {}

    private final LineFramer framer = new LineFramer();
    private final Consumer<ReceivedLine> listener;
    private final LongSupplier nanoTime;
    private final PacketDecoder decoder;
    private final long startedAt;

    public PacketStream(Consumer<ReceivedLine> listener) {
        this(listener, System::nanoTime, new PacketDecoder());
    }

    public PacketStream(Consumer<ReceivedLine> listener, PacketDecoder decoder) {
        this(listener, System::nanoTime, decoder);
    }

    PacketStream(Consumer<ReceivedLine> listener, LongSupplier nanoTime) {
        this(listener, nanoTime, new PacketDecoder());
    }

    private PacketStream(Consumer<ReceivedLine> listener, LongSupplier nanoTime, PacketDecoder decoder) {
        this.listener = listener;
        this.decoder = decoder;
        this.nanoTime = nanoTime;
        startedAt = nanoTime.getAsLong();
    }

    public void accept(byte[] bytes, int length) {
        framer.accept(bytes, length, this::decode, raw -> listener.accept(
                new ReceivedLine(raw + "…", elapsedSeconds(), null, null, "Per ilga eilutė.")));
    }

    private void decode(String raw) {
        if (raw.isBlank()) {
            return;
        }
        double elapsed = elapsedSeconds();
        Instant receivedAt = Instant.now();
        Measurement measurement = null;
        String error = null;
        try {
            measurement = decoder.decode(raw);
        } catch (IllegalArgumentException exception) {
            error = exception.getMessage();
        }
        listener.accept(new ReceivedLine(raw, elapsed, receivedAt, measurement, error));
    }

    private double elapsedSeconds() {
        return (nanoTime.getAsLong() - startedAt) / 1_000_000_000.0;
    }
}
