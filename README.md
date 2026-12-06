# OpenTron QNX Robotics Supervisor

OpenTron provides non-real-time, high-level supervision for a simulated single-axis robot. A small native QNX 8.0 worker owns the 1 kHz control loop, watchdog, and local safety checks. The Java supervisor can request bounded setpoints and report telemetry; it is never part of the QNX control loop.

> **Safety and verification status:** This is a QEMU/demo simulation, not a certified safety controller and not for connection to physical actuators. The worker has been cross-compiled for QNX 8.0 x86_64 with `qcc`. On 2026-12-06, the QNX worker reported its 1 ms control loop and configured thread priorities; the Java bridge connected and completed bounded moves from 700 to 800, 900, 750, and back to 700 mm at 40 mm/s. Current telemetry is 700 mm, `IDLE`, fault 0. WHPX produced no guest serial output; the worker and bridge were subsequently restored under TCG. A 39.68-second screencast records the live waypoint sequence but does not demonstrate watchdog success. SSH login and `pidin` scheduler verification remain unverified.

## What is in this repository

- `qnx-worker/`: native QNX C++ worker; `qcc` build targets, QNX pulses/timer, FIFO priorities, PI mutex, TCP bridge, watchdog and safety checks.
- `java/opentron-java/backend/`: OpenTron Java 21 backend, with a typed QNX supervisor bridge, constrained setpoint API and opt-in fault injection.
- `java/opentron-java/cjae-spring-boot-starter/` and `gateway-client/`: internal modules required by the backend Maven build.
- `scripts/`: minimal PowerShell CLI trigger for status, setpoint and watchdog-stall demonstration.

The backend is a **supervisory planner only**. `dispatch_robot_setpoint` is exposed in the backend tool catalog and via a typed API, but the existing OpenTron agent runtime does not currently execute this tool automatically from free-form prompts. Never use an LLM, JVM, TCP connection, or this demo worker as the sole safety mechanism for a real robot.

## Build the QNX worker

Install QNX SDP 8.0 and use its QNX command shell. From the repository root:

```sh
make -C qnx-worker qnx-x86_64
```

For a supported ARM64 QNX toolchain:

```sh
make -C qnx-worker qnx-aarch64
```

The x86_64 command uses `qcc -Vgcc_ntox86_64`; the ARM64 command uses `qcc -Vgcc_ntoaarch64le`. Both compile with `-Wall -Wextra -O2`, enable the QNX and POSIX interfaces used by the pulse/timer APIs, and link the QNX socket library. Run these commands in a QNX SDP 8.0 environment with `QNX_HOST`, `QNX_TARGET`, and `qcc` configured by the QNX environment setup.

On Windows, call the installed QNX environment batch file and build in the same command session:

```powershell
& $env:ComSpec /c 'call "C:\path\to\qnx800\qnxsdp-env.bat" && make -C qnx-worker qnx-x86_64'
```

### QEMU network setup (Windows example)

Install the QNX 8.0 Quick Start Target Image for QEMU through QNX Software Center and run its `unpack_qemu_image.sh` script. The extracted image includes `output\disk-qemu.vmdk` (keep the paired `disk-qemu` flat disk beside it) and `output\ifs.bin`. QNX's [QSTI for QEMU guide](https://www.qnx.com/developers/docs/qnxeverywhere/com.qnx.doc.target_images/topic/qsti_qemu/getting_started.html) launches the image with `-kernel output/ifs.bin`; attaching the VMDK alone enters its bootloader but does not complete this target's startup. The documented `mkqnximage --run` workflow is for Ubuntu hosts. For a manual Windows QEMU attempt, set `$qnxSdp` to your SDP installation:

```powershell
$qnxSdp = "C:\path\to\qnx800_2"
$qemu = "$env:ProgramFiles\qemu\qemu-system-x86_64.exe"
$output = Join-Path $qnxSdp "images\qemu\qemu\output"
$disk = Join-Path $output "disk-qemu.vmdk"
$ifs = Join-Path $output "ifs.bin"
$serialLog = Join-Path $env:TEMP ("qnx-serial-" + (Get-Date -Format "yyyyMMdd-HHmmss") + ".log")
& $qemu -m 4G -smp 8 `
  -cpu max `
  -drive "file=$disk,if=ide,id=drv0" `
  -netdev "user,id=net0,hostfwd=tcp:127.0.0.1:2222-:22,hostfwd=tcp:127.0.0.1:9090-:9090" `
  -device virtio-net-pci,netdev=net0 `
  -nographic `
  -kernel $ifs `
  -vga none -device virtio-vga-gl -display sdl,gl=on `
  -serial "file:$serialLog" -monitor none
```

The `-kernel` option loads the QNX IFS directly, as in QNX's QEMU launch configuration. `-cpu max` matches the QNX launcher setting when KVM is unavailable. The serial log is written under `$env:TEMP`; the `9090` forwarding is intended for the Java bridge, while `2222` is for SSH/SCP if enabled. Both host ports are bound to loopback. The current TCG run has the worker listening on TCP 9090; the Java bridge reconnected and telemetry confirmed the bounded waypoint sequence. SSH login and `pidin` scheduler verification remain unverified. QNX documents `mkqnximage --run` on Ubuntu.

Copy `qnx-worker/qnx_worker` to the QNX 8.0 QEMU target (for example, with SCP if SSH is enabled), start the QNX worker, and inspect its thread scheduler state:

```sh
./qnx_worker
```

In another QNX shell:

```sh
pidin -p qnx_worker sched
```

`qnx-worker/run_qnx.sh` contains the target-side launch and inspection commands. The worker listens on TCP port `9090`; verify the guest boot, forwarding, and SSH availability before following the deployment steps.

## Build and run the Java supervisor

Requirements: Java 21 and Maven 3.9+. From the repository root:

```powershell
$env:JAVA_HOME = "C:\path\to\jdk-21"
$env:PATH = "$env:JAVA_HOME\bin;C:\path\to\apache-maven\bin;$env:PATH"
mvn -f java/opentron-java/pom.xml -pl backend -am package
```

The backend starts on port `8000`. Enable the QNX bridge only when a worker is reachable:

```powershell
$env:QNX_ENABLED = "true"
$env:QNX_HOST = "127.0.0.1"
$env:QNX_PORT = "9090"
$env:QNX_FAULT_INJECTION_ENABLED = "true"
$env:SPRING_PROFILES_ACTIVE = "embedded"
java --enable-preview --enable-native-access=ALL-UNNAMED -jar java/opentron-java/backend/target/opentron-java-backend-0.1.0-exec.jar
```

The Java supervisor transmits only a typed numeric setpoint and protocol sequence number; natural-language prompts and unrelated metadata are not sent to QNX. Dispatch requires a connected worker. QNX independently validates packet checksums, bounds, the forbidden zone, and heartbeat freshness.

## Wire protocol and safety behavior

The bridge uses fixed-size, network-byte-order frames with CRC-16/CCITT-FALSE (poly `0x1021`, init `0xffff`):

- 16-byte command: `QNX1`, version, type (`1` heartbeat / `2` setpoint), 32-bit sequence, 16-bit target position (mm), 16-bit max velocity (mm/s), 16-bit CRC over bytes 0–13.
- 24-byte telemetry: `QNX1`, version, type `0x81`, sequence, position, velocity, state, fault code, temperature in tenths °C, watchdog ticks remaining, CRC over bytes 0–21.

**Cryptography status:** The broader JVMAI backend includes PQC-related work; its [backend security documentation](java/opentron-java/backend/README.md) describes ML-DSA-65 signing for runtime configuration. That is separate from the robotics bridge: this QNX link is raw TCP with CRC-16/CCITT-FALSE, not a post-quantum-secured channel. CRC detects accidental frame corruption; it does not provide cryptographic authentication, confidentiality, or key exchange. The backend's PQC features do not protect this QNX wire protocol, so claims that the robot link itself is post-quantum secured are not supported.

The demo limits position to 0–1000 mm, velocity to 1–100 mm/s, and excludes 450–550 mm. The worker is configured to latch an emergency stop if the 300 ms heartbeat watchdog expires after the first valid heartbeat or simulated temperature reaches 80 °C; runtime watchdog latching remains unverified as noted above. Setpoints are rejected until heartbeat supervision is established. These software checks are demonstration logic, not a substitute for independent hardware safety circuits.

## Demo triggers

With the backend running, use `scripts/demo.ps1`:

```powershell
.\scripts\demo.ps1 status
.\scripts\demo.ps1 setpoint -PositionMm 800 -VelocityMmPerSecond 40
.\scripts\demo.ps1 simulate-stall
```

The stall endpoint is disabled by default and must be enabled explicitly. It suppresses supervisor heartbeats for 500 ms; the QNX worker should latch its stop after its own watchdog expires. Verify the observed timing and state on the QNX target before using it as demo evidence.

## License and attribution

This repository is released under the MIT License. OpenTron source is included here with authorization from its rights holder. Dependency licenses remain those of their respective authors; review them before redistribution. The upstream OpenTron project is https://github.com/opentron-it-com/jvmai.
