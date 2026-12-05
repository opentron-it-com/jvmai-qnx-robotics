package org.opentron.backend.robotics;

import org.junit.jupiter.api.Test;

import java.util.HexFormat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class QnxProtocolTest {
    @Test
    void heartbeatFrameMatchesWireFormatAndKnownCrc() {
        byte[] frame = QnxProtocol.heartbeatFrame(0x01020304);

        assertEquals("514e583101010102030400000000d3a4", HexFormat.of().formatHex(frame));
    }

    @Test
    void telemetryDecoderValidatesChecksumAndReadsState() {
        byte[] frame = HexFormat.of().parseHex(
                "514e5831018101020304006400280200012c0000002af70b");

        QnxProtocol.Telemetry telemetry = QnxProtocol.decodeTelemetry(frame);
        assertEquals(0x01020304L, telemetry.sequence());
        assertEquals(100, telemetry.positionMm());
        assertEquals(40, telemetry.velocityMmPerSecond());
        assertEquals("MOVING", telemetry.state());
        assertEquals(30.0, telemetry.temperatureC());
        assertEquals(42, telemetry.watchdogTicks());

        frame[22] ^= 1;
        assertThrows(IllegalArgumentException.class, () -> QnxProtocol.decodeTelemetry(frame));
    }
}
