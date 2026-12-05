package org.opentron.backend.robotics;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

@Service
public class QnxSupervisorClient {
    private static final Logger logger = LoggerFactory.getLogger(QnxSupervisorClient.class);
    private static final long HEARTBEAT_INTERVAL_NANOS = Duration.ofMillis(100).toNanos();
    private static final Duration INJECTED_STALL = Duration.ofMillis(500);

    private final boolean enabled;
    private final boolean faultInjectionEnabled;
    private final String host;
    private final int port;
    private final AtomicBoolean running = new AtomicBoolean();
    private final AtomicBoolean faultInjectionActive = new AtomicBoolean();
    private final AtomicInteger sequence = new AtomicInteger();
    private final AtomicReference<QnxProtocol.Telemetry> telemetry = new AtomicReference<>();
    private final AtomicReference<IOException> failure = new AtomicReference<>();
    private volatile long heartbeatSuspendedUntilNanos;
    private Socket socket;
    private DataInputStream input;
    private DataOutputStream output;

    public QnxSupervisorClient(
            @Value("${qnx.enabled:false}") boolean enabled,
            @Value("${qnx.host:127.0.0.1}") String host,
            @Value("${qnx.port:9090}") int port,
            @Value("${qnx.fault-injection.enabled:false}") boolean faultInjectionEnabled) {
        this.enabled = enabled;
        this.host = host;
        this.port = port;
        this.faultInjectionEnabled = faultInjectionEnabled;
    }

    @PostConstruct
    public void connect() throws IOException {
        if (!enabled) {
            logger.info("QNX bridge disabled; set QNX_ENABLED=true to connect to a worker");
            return;
        }
        Socket connectedSocket = new Socket();
        connectedSocket.connect(new InetSocketAddress(host, port), 2000);
        connectedSocket.setTcpNoDelay(true);
        socket = connectedSocket;
        input = new DataInputStream(connectedSocket.getInputStream());
        output = new DataOutputStream(connectedSocket.getOutputStream());
        running.set(true);
        Thread.ofVirtual().name("qnx-heartbeat").start(this::heartbeatLoop);
        Thread.ofVirtual().name("qnx-telemetry").start(this::telemetryLoop);
        logger.info("Connected QNX supervisor bridge to {}:{}", host, port);
    }

    public QnxDispatch dispatch(int positionMm, int maxVelocityMmPerSecond) {
        ensureConnected();
        if (positionMm < 0 || positionMm > 1000 ||
                maxVelocityMmPerSecond < 1 || maxVelocityMmPerSecond > 100) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Setpoint must be within 0-1000 mm and 1-100 mm/s");
        }
        if (positionMm >= 450 && positionMm <= 550) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                    "Target is inside the configured forbidden zone");
        }

        QnxProtocol.Telemetry current = telemetry.get();
        if (current == null) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "Waiting for initial QNX telemetry");
        }
        if (Duration.between(current.receivedAt(), Instant.now()).toMillis() > 500) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "QNX telemetry is stale; refusing to dispatch");
        }
        if (!"IDLE".equals(current.state()) && !"MOVING".equals(current.state())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "QNX worker state is not safe for a setpoint");
        }
        if ("EMERGENCY_STOP".equals(current.state())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "QNX emergency stop is latched; restart the demo worker to reset it");
        }
        double low = Math.min(current.positionMm(), positionMm);
        double high = Math.max(current.positionMm(), positionMm);
        if (high >= 450 && low <= 550) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                    "Setpoint path intersects the configured forbidden zone");
        }

        int taskId = sequence.incrementAndGet();
        try {
            sendFrame(QnxProtocol.setpointFrame(taskId, positionMm, maxVelocityMmPerSecond));
        } catch (IOException e) {
            failConnection(e);
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "Failed to send setpoint to QNX worker", e);
        }
        return new QnxDispatch(taskId, positionMm, maxVelocityMmPerSecond,
                "SENT; awaiting QNX telemetry confirmation");
    }

    public void simulateStall() {
        ensureConnected();
        if (!faultInjectionEnabled) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "Enable QNX_FAULT_INJECTION_ENABLED to use the demo stall endpoint");
        }
        if (!faultInjectionActive.compareAndSet(false, true)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "A heartbeat stall is already active");
        }
        heartbeatSuspendedUntilNanos = System.nanoTime() + INJECTED_STALL.toNanos();
        logger.warn("QNX demo fault injection: suppressing supervisor heartbeat for {} ms",
                INJECTED_STALL.toMillis());
    }

    public QnxBridgeStatus status() {
        IOException connectionFailure = failure.get();
        return new QnxBridgeStatus(enabled, isConnected(), telemetry.get(),
                connectionFailure == null ? null : connectionFailure.getMessage(),
                faultInjectionActive.get());
    }

    private boolean isConnected() {
        return enabled && running.get() && failure.get() == null;
    }

    private void ensureConnected() {
        if (!enabled) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "QNX bridge is disabled");
        }
        IOException connectionFailure = failure.get();
        if (connectionFailure != null) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "QNX bridge failed: " + connectionFailure.getMessage(), connectionFailure);
        }
        if (!running.get()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "QNX bridge is not connected");
        }
    }

    private void heartbeatLoop() {
        while (running.get()) {
            long now = System.nanoTime();
            long suspendedUntil = heartbeatSuspendedUntilNanos;
            if (now < suspendedUntil) {
                LockSupport.parkNanos(Math.min(HEARTBEAT_INTERVAL_NANOS, suspendedUntil - now));
                continue;
            }
            if (faultInjectionActive.get()) {
                faultInjectionActive.set(false);
            }
            try {
                sendFrame(QnxProtocol.heartbeatFrame(sequence.incrementAndGet()));
            } catch (IOException e) {
                failConnection(e);
                return;
            }
            LockSupport.parkNanos(HEARTBEAT_INTERVAL_NANOS);
        }
    }

    private void telemetryLoop() {
        byte[] frame = new byte[QnxProtocol.TELEMETRY_SIZE];
        try {
            while (running.get()) {
                input.readFully(frame);
                telemetry.set(QnxProtocol.decodeTelemetry(frame));
            }
        } catch (IOException e) {
            if (running.get()) {
                failConnection(e);
            }
        } catch (IllegalArgumentException e) {
            failConnection(new IOException("Invalid telemetry received from QNX worker", e));
        }
    }

    private void sendFrame(byte[] frame) throws IOException {
        IOException connectionFailure = failure.get();
        if (connectionFailure != null) {
            throw connectionFailure;
        }
        synchronized (this) {
            output.write(frame);
            output.flush();
        }
    }

    private void failConnection(IOException cause) {
        if (failure.compareAndSet(null, cause)) {
            logger.error("QNX supervisor bridge failed", cause);
        }
        running.set(false);
        closeSocket();
    }

    @PreDestroy
    public void close() throws IOException {
        running.set(false);
        if (socket != null) {
            socket.close();
        }
    }

    private void closeSocket() {
        if (socket != null) {
            try {
                socket.close();
            } catch (IOException e) {
                logger.warn("Failed to close QNX supervisor socket", e);
            }
        }
    }

    public record QnxDispatch(
            int taskId,
            int targetPositionMm,
            int maxVelocityMmPerSecond,
            String status) {
    }

    public record QnxBridgeStatus(
            boolean enabled,
            boolean connected,
            QnxProtocol.Telemetry telemetry,
            String error,
            boolean faultInjectionActive) {
    }
}
