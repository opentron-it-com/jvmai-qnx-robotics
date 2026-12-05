package org.opentron.backend.robotics;

import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;

@Service
public class RoboticsPlannerTool {
    private final QnxSupervisorClient supervisorClient;

    public RoboticsPlannerTool(QnxSupervisorClient supervisorClient) {
        this.supervisorClient = supervisorClient;
    }

    public QnxSupervisorClient.QnxDispatch dispatchRobotSetpoint(
            int targetPositionMm,
            int maxVelocityMmPerSecond) {
        return supervisorClient.dispatch(targetPositionMm, maxVelocityMmPerSecond);
    }

    public Map<String, Object> getToolDefinition() {
        return Map.of(
                "name", "dispatch_robot_setpoint",
                "description", "Dispatch a typed, bounded numeric setpoint to the QNX demo worker. Never use for safety-critical physical control.",
                "category", "robotics",
                "source", "builtin",
                "configured", supervisorClient.status().connected(),
                "parameters", Map.of(
                        "target_position_mm", Map.of(
                                "type", "integer", "minimum", 0, "maximum", 1000),
                        "max_velocity_mm_per_second", Map.of(
                                "type", "integer", "minimum", 1, "maximum", 100)),
                "blocked_position_zone_mm", List.of(450, 550),
                "capabilities", List.of("dispatch_bounded_setpoint", "read_qnx_telemetry"));
    }
}
