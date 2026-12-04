# IPC Doctor

Host tool that finds message-passing deadlocks on QNX OS 8.0. It reads `pidin` over SSH, builds a wait-for graph of the target's threads and reports cycles.

Status: early development. `demo/` reproduces the deadlocks on a QNX target and `testdata/pidin/` holds real captures. The host tool is not written yet.

- Target: QNX OS 8.0 on QEMU x86_64.
- Toolchain for target programs: QNX SDP 8.0, `qcc` (gcc 12.2.0).

License: Apache-2.0. See `NOTICE`.
