package org.opentron.backend.robotics;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/qnx")
public class QnxController {
    private final QnxSupervisorClient supervisorClient;
    private final RoboticsPlannerTool plannerTool;

    public QnxController(QnxSupervisorClient supervisorClient, RoboticsPlannerTool plannerTool) {
        this.supervisorClient = supervisorClient;
        this.plannerTool = plannerTool;
    }

    @GetMapping(path = "/status", produces = MediaType.APPLICATION_JSON_VALUE)
    public QnxSupervisorClient.QnxBridgeStatus status() {
        return supervisorClient.status();
    }

    @PostMapping(path = "/setpoint", consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<QnxSupervisorClient.QnxDispatch> dispatch(
            @Valid @RequestBody SetpointRequest request) {
        return ResponseEntity.accepted().body(plannerTool.dispatchRobotSetpoint(
                request.targetPositionMm(), request.maxVelocityMmPerSecond()));
    }

    @PostMapping(path = "/simulate-stall", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<StallResponse> simulateStall() {
        supervisorClient.simulateStall();
        return ResponseEntity.accepted().body(
                new StallResponse(500, 300, "Heartbeat suppression started; observe QNX telemetry"));
    }

    public record SetpointRequest(
            @Min(0) @Max(1000) int targetPositionMm,
            @Min(1) @Max(100) int maxVelocityMmPerSecond) {
    }

    public record StallResponse(int heartbeatSuppressionMs, int watchdogTimeoutMs, String status) {
    }
}
