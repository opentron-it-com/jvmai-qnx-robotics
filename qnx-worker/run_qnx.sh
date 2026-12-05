#!/bin/sh
set -eu

if [ ! -x ./qnx_worker ]; then
    echo "Missing ./qnx_worker; build with the QNX SDP 8.0 qcc toolchain first." >&2
    exit 1
fi

./qnx_worker &
worker_pid=$!
echo "Started qnx_worker (pid ${worker_pid}) on TCP port 9090."
echo "Inspect priorities from another QNX shell with:"
echo "  pidin -p qnx_worker sched"
wait "${worker_pid}"
