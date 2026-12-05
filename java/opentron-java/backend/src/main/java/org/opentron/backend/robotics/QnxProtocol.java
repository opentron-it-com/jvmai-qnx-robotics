package org.opentron.backend.robotics;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.time.Instant;

public final class QnxProtocol {
    static final int COMMAND_SIZE = 16;
    static final int TELEMETRY_SIZE = 24;
    static final byte HEARTBEAT = 1;
    static final byte SETPOINT = 2;
    private static final byte TELEMETRY = (byte) 0x81;
    private static final byte[] MAGIC = {'Q', 'N', 'X', '1'};

    record Telemetry(
            long sequence,
            int positionMm,
            int velocityMmPerSecond,
            String state,
            int faultCode,
            double temperatureC,
            long watchdogTicks,
            Instant receivedAt) {
    }

    private QnxProtocol() {
    }

    static byte[] heartbeatFrame(int sequence) {
        return commandFrame(HEARTBEAT, sequence, 0, 0);
    }

    static byte[] setpointFrame(int sequence, int positionMm, int velocityMmPerSecond) {
        return commandFrame(SETPOINT, sequence, positionMm, velocityMmPerSecond);
    }

    static Telemetry decodeTelemetry(byte[] frame) {
        if (frame.length != TELEMETRY_SIZE) {
            throw new IllegalArgumentException("Invalid QNX telemetry frame length");
        }
        ByteBuffer buffer = ByteBuffer.wrap(frame).order(ByteOrder.BIG_ENDIAN);
        for (byte expected : MAGIC) {
            if (buffer.get() != expected) {
                throw new IllegalArgumentException("Invalid QNX telemetry magic");
            }
        }
        if (Byte.toUnsignedInt(buffer.get()) != 1 || buffer.get() != TELEMETRY) {
            throw new IllegalArgumentException("Unsupported QNX telemetry version or type");
        }
        int expectedCrc = Short.toUnsignedInt(
                ByteBuffer.wrap(frame, TELEMETRY_SIZE - 2, 2).order(ByteOrder.BIG_ENDIAN).getShort());
        if (crc16(frame, TELEMETRY_SIZE - 2) != expectedCrc) {
            throw new IllegalArgumentException("Invalid QNX telemetry checksum");
        }

        long sequence = Integer.toUnsignedLong(buffer.getInt());
        int positionMm = Short.toUnsignedInt(buffer.getShort());
        int velocityMmPerSecond = buffer.getShort();
        int stateCode = Byte.toUnsignedInt(buffer.get());
        int faultCode = Byte.toUnsignedInt(buffer.get());
        double temperatureC = Short.toUnsignedInt(buffer.getShort()) / 10.0;
        long watchdogTicks = Integer.toUnsignedLong(buffer.getInt());
        return new Telemetry(sequence, positionMm, velocityMmPerSecond, stateName(stateCode),
                faultCode, temperatureC, watchdogTicks, Instant.now());
    }

    private static byte[] commandFrame(byte type, int sequence, int positionMm, int velocityMmPerSecond) {
        ByteBuffer buffer = ByteBuffer.allocate(COMMAND_SIZE).order(ByteOrder.BIG_ENDIAN);
        buffer.put(MAGIC);
        buffer.put((byte) 1);
        buffer.put(type);
        buffer.putInt(sequence);
        buffer.putShort((short) positionMm);
        buffer.putShort((short) velocityMmPerSecond);
        buffer.putShort((short) crc16(buffer.array(), COMMAND_SIZE - 2));
        return buffer.array();
    }

    private static int crc16(byte[] data, int length) {
        int crc = 0xffff;
        for (int i = 0; i < length; i++) {
            crc ^= Byte.toUnsignedInt(data[i]) << 8;
            for (int bit = 0; bit < 8; bit++) {
                crc = (crc & 0x8000) != 0 ? ((crc << 1) ^ 0x1021) : (crc << 1);
                crc &= 0xffff;
            }
        }
        return crc;
    }

    private static String stateName(int stateCode) {
        return switch (stateCode) {
            case 1 -> "IDLE";
            case 2 -> "MOVING";
            case 3 -> "EMERGENCY_STOP";
            default -> "UNKNOWN";
        };
    }
}
