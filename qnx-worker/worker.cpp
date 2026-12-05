#include <arpa/inet.h>
#include <errno.h>
#include <cmath>
#include <netinet/in.h>
#include <pthread.h>
#include <poll.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <sys/neutrino.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <time.h>
#include <unistd.h>

#include <algorithm>

namespace {

constexpr int kPort = 9090;
constexpr int kControlPriority = 50;
constexpr int kListenerPriority = 15;
constexpr int kWatchdogLimitTicks = 300;
constexpr uint16_t kMaxPositionMm = 1000;
constexpr uint16_t kMaxVelocityMmPerSecond = 100;
constexpr uint16_t kForbiddenStartMm = 450;
constexpr uint16_t kForbiddenEndMm = 550;
constexpr double kThermalLimitC = 80.0;
constexpr int kTimerPulseCode = _PULSE_CODE_MINAVAIL;
constexpr uint8_t kHeartbeat = 1;
constexpr uint8_t kSetpoint = 2;
constexpr uint8_t kTelemetry = 0x81;
constexpr uint8_t kStateIdle = 1;
constexpr uint8_t kStateMoving = 2;
constexpr uint8_t kStateEmergencyStop = 3;
constexpr uint8_t kFaultNone = 0;
constexpr uint8_t kFaultWatchdog = 1;
constexpr uint8_t kFaultChecksum = 2;
constexpr uint8_t kFaultBounds = 3;
constexpr uint8_t kFaultForbiddenZone = 4;
constexpr uint8_t kFaultThermal = 5;

struct RobotState {
    double positionMm = 700.0;
    double targetPositionMm = 700.0;
    double velocityMmPerSecond = 0.0;
    uint16_t maxVelocityMmPerSecond = 0;
    double temperatureC = 25.0;
    int watchdogTicks = kWatchdogLimitTicks;
    bool watchdogArmed = false;
    uint32_t sequence = 0;
    uint8_t state = kStateIdle;
    uint8_t faultCode = kFaultNone;
};

pthread_mutex_t g_stateMutex;
RobotState g_state;
int g_channelId = -1;
int g_connectionId = -1;
int g_listenSocket = -1;
timer_t g_controlTimer;

uint16_t readU16(const uint8_t* data) {
    return static_cast<uint16_t>((static_cast<uint16_t>(data[0]) << 8) | data[1]);
}

uint32_t readU32(const uint8_t* data) {
    return (static_cast<uint32_t>(data[0]) << 24) |
           (static_cast<uint32_t>(data[1]) << 16) |
           (static_cast<uint32_t>(data[2]) << 8) |
           static_cast<uint32_t>(data[3]);
}

void writeU16(uint8_t* data, uint16_t value) {
    data[0] = static_cast<uint8_t>(value >> 8);
    data[1] = static_cast<uint8_t>(value);
}

void writeU32(uint8_t* data, uint32_t value) {
    data[0] = static_cast<uint8_t>(value >> 24);
    data[1] = static_cast<uint8_t>(value >> 16);
    data[2] = static_cast<uint8_t>(value >> 8);
    data[3] = static_cast<uint8_t>(value);
}

uint16_t crc16(const uint8_t* data, size_t length) {
    uint16_t crc = 0xffff;
    for (size_t i = 0; i < length; ++i) {
        crc ^= static_cast<uint16_t>(data[i]) << 8;
        for (int bit = 0; bit < 8; ++bit) {
            crc = (crc & 0x8000) != 0
                ? static_cast<uint16_t>((crc << 1) ^ 0x1021)
                : static_cast<uint16_t>(crc << 1);
        }
    }
    return crc;
}

bool hasMagic(const uint8_t* data) {
    return data[0] == 'Q' && data[1] == 'N' && data[2] == 'X' && data[3] == '1';
}

bool intersectsForbiddenZone(double fromMm, double toMm) {
    const double low = std::min(fromMm, toMm);
    const double high = std::max(fromMm, toMm);
    return high >= kForbiddenStartMm && low <= kForbiddenEndMm;
}

void emergencyStopLocked(uint8_t faultCode) {
    g_state.state = kStateEmergencyStop;
    g_state.faultCode = faultCode;
    g_state.targetPositionMm = g_state.positionMm;
    g_state.velocityMmPerSecond = 0.0;
    g_state.maxVelocityMmPerSecond = 0;
}

void handleCommand(const uint8_t* frame) {
    if (!hasMagic(frame) || frame[4] != 1) {
        fprintf(stderr, "Rejected command: invalid magic or protocol version\n");
        return;
    }
    if (crc16(frame, 14) != readU16(frame + 14)) {
        pthread_mutex_lock(&g_stateMutex);
        if (g_state.state != kStateEmergencyStop) {
            g_state.faultCode = kFaultChecksum;
        }
        pthread_mutex_unlock(&g_stateMutex);
        fprintf(stderr, "Rejected command: checksum mismatch\n");
        return;
    }

    const uint8_t type = frame[5];
    const uint32_t sequence = readU32(frame + 6);
    pthread_mutex_lock(&g_stateMutex);

    if (type == kHeartbeat) {
        g_state.watchdogArmed = true;
        g_state.watchdogTicks = kWatchdogLimitTicks;
        if (g_state.state != kStateEmergencyStop) {
            g_state.faultCode = kFaultNone;
        }
        pthread_mutex_unlock(&g_stateMutex);
        return;
    }

    if (type != kSetpoint) {
        pthread_mutex_unlock(&g_stateMutex);
        fprintf(stderr, "Rejected command: unknown type %u\n", type);
        return;
    }

    const uint16_t targetMm = readU16(frame + 10);
    const uint16_t maxVelocity = readU16(frame + 12);
    if (!g_state.watchdogArmed) {
        pthread_mutex_unlock(&g_stateMutex);
        fprintf(stderr, "Rejected setpoint %u: heartbeat not established\n", sequence);
        return;
    }
    if (g_state.state == kStateEmergencyStop) {
        pthread_mutex_unlock(&g_stateMutex);
        fprintf(stderr, "Rejected setpoint %u: emergency stop is latched\n", sequence);
        return;
    }
    if (targetMm > kMaxPositionMm || maxVelocity == 0 ||
        maxVelocity > kMaxVelocityMmPerSecond) {
        g_state.faultCode = kFaultBounds;
        pthread_mutex_unlock(&g_stateMutex);
        fprintf(stderr, "Rejected setpoint %u: outside configured bounds\n", sequence);
        return;
    }
    if ((targetMm >= kForbiddenStartMm && targetMm <= kForbiddenEndMm) ||
        intersectsForbiddenZone(g_state.positionMm, targetMm)) {
        g_state.faultCode = kFaultForbiddenZone;
        pthread_mutex_unlock(&g_stateMutex);
        fprintf(stderr, "Rejected setpoint %u: path intersects forbidden zone\n", sequence);
        return;
    }

    g_state.sequence = sequence;
    g_state.targetPositionMm = targetMm;
    g_state.maxVelocityMmPerSecond = maxVelocity;
    g_state.faultCode = kFaultNone;
    g_state.state = kStateMoving;
    pthread_mutex_unlock(&g_stateMutex);
    printf("Accepted setpoint %u: target=%u mm max_velocity=%u mm/s\n",
           sequence, targetMm, maxVelocity);
}

void advanceControlLoop() {
    pthread_mutex_lock(&g_stateMutex);
    if (g_state.watchdogArmed && g_state.watchdogTicks > 0) {
        --g_state.watchdogTicks;
    }
    if (g_state.watchdogArmed && g_state.watchdogTicks == 0 &&
        g_state.state != kStateEmergencyStop) {
        emergencyStopLocked(kFaultWatchdog);
    }

    if (g_state.state != kStateEmergencyStop) {
        const double delta = g_state.targetPositionMm - g_state.positionMm;
        if (delta != 0.0) {
            const double step = static_cast<double>(g_state.maxVelocityMmPerSecond) / 1000.0;
            const double nextPosition = g_state.positionMm +
                (delta > 0.0 ? std::min(delta, step) : std::max(delta, -step));
            if (intersectsForbiddenZone(g_state.positionMm, nextPosition)) {
                emergencyStopLocked(kFaultForbiddenZone);
            } else {
                g_state.positionMm = nextPosition;
                g_state.velocityMmPerSecond = delta > 0.0
                    ? g_state.maxVelocityMmPerSecond
                    : -static_cast<double>(g_state.maxVelocityMmPerSecond);
                g_state.state = g_state.positionMm == g_state.targetPositionMm
                    ? kStateIdle
                    : kStateMoving;
            }
        } else {
            g_state.velocityMmPerSecond = 0.0;
            g_state.state = kStateIdle;
        }

        g_state.temperatureC +=
            std::abs(g_state.velocityMmPerSecond) * 0.00002 -
            (g_state.temperatureC - 25.0) * 0.0001;
        if (g_state.temperatureC >= kThermalLimitC) {
            emergencyStopLocked(kFaultThermal);
        }
    }
    pthread_mutex_unlock(&g_stateMutex);
}

void* controlLoop(void*) {
    for (;;) {
        _pulse pulse{};
        const int received = MsgReceivePulse(g_channelId, &pulse, sizeof(pulse), nullptr);
        if (received == 0 && pulse.code == kTimerPulseCode) {
            advanceControlLoop();
        } else if (received == -1 && errno != EINTR) {
            perror("MsgReceivePulse");
            return nullptr;
        }
    }
}

bool sendExact(int socketFd, const uint8_t* buffer, size_t length) {
    size_t offset = 0;
    while (offset < length) {
        const ssize_t count = send(socketFd, buffer + offset, length - offset, 0);
        if (count <= 0) {
            if (count < 0 && errno == EINTR) {
                continue;
            }
            return false;
        }
        offset += static_cast<size_t>(count);
    }
    return true;
}

void sendTelemetry(int socketFd) {
    RobotState snapshot;
    pthread_mutex_lock(&g_stateMutex);
    snapshot = g_state;
    pthread_mutex_unlock(&g_stateMutex);

    uint8_t frame[24]{};
    frame[0] = 'Q';
    frame[1] = 'N';
    frame[2] = 'X';
    frame[3] = '1';
    frame[4] = 1;
    frame[5] = kTelemetry;
    writeU32(frame + 6, snapshot.sequence);
    writeU16(frame + 10, static_cast<uint16_t>(snapshot.positionMm));
    const int velocity = static_cast<int>(snapshot.velocityMmPerSecond);
    writeU16(frame + 12, static_cast<uint16_t>(velocity));
    frame[14] = snapshot.state;
    frame[15] = snapshot.faultCode;
    const auto temperatureTenths = static_cast<uint16_t>(
        std::max(0.0, std::min(snapshot.temperatureC * 10.0, 65535.0)));
    writeU16(frame + 16, temperatureTenths);
    writeU32(frame + 18, static_cast<uint32_t>(snapshot.watchdogTicks));
    writeU16(frame + 22, crc16(frame, 22));
    if (!sendExact(socketFd, frame, sizeof(frame))) {
        fprintf(stderr, "Telemetry send failed: %s\n", strerror(errno));
    }
}

void serveClient(int clientFd) {
    timespec lastTelemetry{};
    clock_gettime(CLOCK_MONOTONIC, &lastTelemetry);
    uint8_t frame[16];
    size_t frameBytes = 0;

    for (;;) {
        pollfd descriptor{clientFd, POLLIN, 0};
        const int ready = poll(&descriptor, 1, 50);
        if (ready < 0 && errno != EINTR) {
            break;
        }
        if (ready > 0 && (descriptor.revents & (POLLERR | POLLHUP | POLLNVAL)) != 0) {
            break;
        }
        if (ready > 0 && (descriptor.revents & POLLIN) != 0) {
            const ssize_t count = recv(clientFd, frame + frameBytes,
                                       sizeof(frame) - frameBytes, 0);
            if (count == 0) {
                break;
            }
            if (count < 0) {
                if (errno != EINTR && errno != EAGAIN && errno != EWOULDBLOCK) {
                    break;
                }
            } else {
                frameBytes += static_cast<size_t>(count);
                if (frameBytes == sizeof(frame)) {
                    handleCommand(frame);
                    frameBytes = 0;
                }
            }
        }

        timespec now{};
        clock_gettime(CLOCK_MONOTONIC, &now);
        const long elapsedNs = (now.tv_sec - lastTelemetry.tv_sec) * 1000000000L +
                               (now.tv_nsec - lastTelemetry.tv_nsec);
        if (elapsedNs >= 100000000L) {
            sendTelemetry(clientFd);
            lastTelemetry = now;
        }
    }
}

void* networkListener(void*) {
    for (;;) {
        const int clientFd = accept(g_listenSocket, nullptr, nullptr);
        if (clientFd < 0) {
            if (errno == EINTR) {
                continue;
            }
            perror("accept");
            sleep(1);
            continue;
        }

        printf("Supervisor connected\n");
        serveClient(clientFd);
        close(clientFd);
        fprintf(stderr, "Supervisor disconnected; watchdog remains active\n");
    }
}

int createRealtimeThread(pthread_t* thread, int priority, void* (*entry)(void*)) {
    pthread_attr_t attributes;
    int result = pthread_attr_init(&attributes);
    if (result != 0) {
        fprintf(stderr, "pthread_attr_init failed: %s\n", strerror(result));
        return result;
    }
    result = pthread_attr_setinheritsched(&attributes, PTHREAD_EXPLICIT_SCHED);
    if (result == 0) {
        result = pthread_attr_setschedpolicy(&attributes, SCHED_FIFO);
    }
    sched_param parameters{};
    parameters.sched_priority = priority;
    if (result == 0) {
        result = pthread_attr_setschedparam(&attributes, &parameters);
    }
    if (result == 0) {
        result = pthread_create(thread, &attributes, entry, nullptr);
    }
    const int destroyResult = pthread_attr_destroy(&attributes);
    if (result == 0 && destroyResult != 0) {
        result = destroyResult;
    }
    if (result != 0) {
        fprintf(stderr, "Could not create SCHED_FIFO thread at priority %d: %s\n",
                priority, strerror(result));
    }
    return result;
}

int initializeTimer() {
    g_channelId = ChannelCreate(0);
    if (g_channelId == -1) {
        perror("ChannelCreate");
        return -1;
    }
    g_connectionId = ConnectAttach(0, getpid(), g_channelId, _NTO_SIDE_CHANNEL, 0);
    if (g_connectionId == -1) {
        perror("ConnectAttach");
        return -1;
    }

    sigevent event{};
    SIGEV_PULSE_INIT(&event, g_connectionId, kControlPriority,
                     kTimerPulseCode, 0);
    if (timer_create(CLOCK_MONOTONIC, &event, &g_controlTimer) == -1) {
        perror("timer_create");
        return -1;
    }

    itimerspec timerSpec{};
    timerSpec.it_value.tv_nsec = 1000000L;
    timerSpec.it_interval.tv_nsec = 1000000L;
    if (timer_settime(g_controlTimer, 0, &timerSpec, nullptr) == -1) {
        perror("timer_settime");
        return -1;
    }
    return 0;
}

int initializeServer() {
    g_listenSocket = socket(AF_INET, SOCK_STREAM, 0);
    if (g_listenSocket == -1) {
        perror("socket");
        return -1;
    }
    int reuseAddress = 1;
    if (setsockopt(g_listenSocket, SOL_SOCKET, SO_REUSEADDR,
                   &reuseAddress, sizeof(reuseAddress)) == -1) {
        perror("setsockopt");
        return -1;
    }

    sockaddr_in address{};
    address.sin_family = AF_INET;
    address.sin_addr.s_addr = htonl(INADDR_ANY);
    address.sin_port = htons(kPort);
    if (bind(g_listenSocket, reinterpret_cast<sockaddr*>(&address), sizeof(address)) == -1) {
        perror("bind");
        return -1;
    }
    if (listen(g_listenSocket, 1) == -1) {
        perror("listen");
        return -1;
    }
    return 0;
}

}  // namespace

int main() {
    signal(SIGPIPE, SIG_IGN);

    pthread_mutexattr_t mutexAttributes;
    int result = pthread_mutexattr_init(&mutexAttributes);
    if (result != 0) {
        fprintf(stderr, "pthread_mutexattr_init failed: %s\n", strerror(result));
        return 1;
    }
    result = pthread_mutexattr_setprotocol(&mutexAttributes, PTHREAD_PRIO_INHERIT);
    if (result == 0) {
        result = pthread_mutex_init(&g_stateMutex, &mutexAttributes);
    }
    const int destroyResult = pthread_mutexattr_destroy(&mutexAttributes);
    if (result == 0 && destroyResult != 0) {
        result = destroyResult;
    }
    if (result != 0) {
        fprintf(stderr, "Could not initialize priority-inheritance mutex: %s\n",
                strerror(result));
        return 1;
    }

    if (initializeServer() != 0 || initializeTimer() != 0) {
        return 1;
    }

    sched_param listenerParameters{};
    listenerParameters.sched_priority = kListenerPriority;
    result = pthread_setschedparam(pthread_self(), SCHED_FIFO, &listenerParameters);
    if (result != 0) {
        fprintf(stderr, "Could not set listener SCHED_FIFO priority %d: %s\n",
                kListenerPriority, strerror(result));
        return 1;
    }

    pthread_t controlThread;
    if (createRealtimeThread(&controlThread, kControlPriority, controlLoop) != 0) {
        return 1;
    }

    printf("qnx_worker listening on TCP %d; control=1ms/SCHED_FIFO/%d, listener=SCHED_FIFO/%d\n",
           kPort, kControlPriority, kListenerPriority);
    networkListener(nullptr);
    return 1;
}
