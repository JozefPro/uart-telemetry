package telemetry.desktop.protocol;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class PacketDecoderTest {
    static final String SAMPLE =
            "SENSOR; EET=12:34:56; LAT=1230.0000 N; LON=13507.5000 E; SAT=11; AX=0.020 g; AY=-0.008 g; AZ=0.982 g";

    @Test
    void acceptsOnlyTheConfiguredLiteralPrefix() {
        var decoder = new PacketDecoder("UNIT.7");
        assertEquals(0.020, decoder.decode(SAMPLE.replaceFirst("SENSOR", "UNIT.7")).ax());
        assertThrows(IllegalArgumentException.class, () -> decoder.decode(SAMPLE));
        assertThrows(IllegalArgumentException.class, () -> decoder.decode(SAMPLE.replaceFirst("SENSOR", "UNITx7")));
        assertThrows(IllegalArgumentException.class, () -> new PacketDecoder("UNIT;7"));
    }

    @Test
    void decodesTheDeviceSample() {
        Measurement measurement = new PacketDecoder().decode(SAMPLE);
        var gps = measurement.gps().orElseThrow();

        assertEquals("12:34:56", gps.eet());
        assertEquals(12.5, gps.latitude(), 0.00000001);
        assertEquals(135.125, gps.longitude(), 0.00000001);
        assertEquals(11, gps.satellites());
        assertEquals(0.020, measurement.ax());
        assertEquals(-0.008, measurement.ay());
        assertEquals(0.982, measurement.az());
    }

    @Test
    void convertsSouthAndWestAndAcceptsCoordinatesWithoutLeadingZeros() {
        var gps = new PacketDecoder().decode(SAMPLE
                .replace("1230.0000 N", "30.0000 S")
                .replace("13507.5000 E", "307.5000 W")
                .replace("SAT=11", "SAT=0")).gps().orElseThrow();

        assertEquals(-0.5, gps.latitude(), 0.00000001);
        assertEquals(-3.125, gps.longitude(), 0.00000001);
        assertEquals(0, gps.satellites());
    }

    @Test
    void decodesAccelerationWhileDeviceWaitsForGps() {
        Measurement waiting = new PacketDecoder().decode("SENSOR; GPS=WAIT; AX=0.020 g; AY=-0.008 g; AZ=0.982 g");

        assertTrue(waiting.gps().isEmpty());
        assertEquals(-0.008, waiting.ay());
    }

    @Test
    void rejectsImpossibleCoordinatesAndTruncatedPackets() {
        assertThrows(IllegalArgumentException.class,
                () -> new PacketDecoder().decode(SAMPLE.replace("1230.0000", "1260.0000")));
        assertThrows(IllegalArgumentException.class,
                () -> new PacketDecoder().decode(SAMPLE.replace("13507.5000", "18000.0001")));
        assertThrows(IllegalArgumentException.class,
                () -> new PacketDecoder().decode(SAMPLE.substring(0, SAMPLE.indexOf("; AZ"))));
    }

    @Test
    void reportsTheDeviceSensorError() {
        var exception = assertThrows(IllegalArgumentException.class, () -> new PacketDecoder().decode("SENSOR; ACC=READ_ERROR"));
        assertTrue(exception.getMessage().contains("jutiklio"));
    }
}
