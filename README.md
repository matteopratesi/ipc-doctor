# IPC Doctor

Finds message-passing deadlocks on QNX OS 8.0 from a Linux host.

QNX services talk through synchronous messages: `MsgSend()` blocks the client until the server replies. If two servers send to each other, or a thread holds a mutex while it sends, the threads in the cycle stay blocked until one of them is killed. Nothing crashes and nothing is logged. `pidin` shows the state of each thread, but not the cycle. IPC Doctor is a host tool that reads `pidin` over SSH, builds a wait-for graph and reports the cycle and the threads stuck behind it.

## Status

Work in progress for the QNX Global Hackathon 2026.

| Part | State |
|---|---|
| `demo/`: programs that put a QNX target in a known deadlock | Done |
| `scripts/`: build, deploy, run and capture the scenarios | Done |
| `testdata/pidin/`: real `pidin` captures with expected results | Done |
| Host tool: parser, wait-for graph, `check` command, web view | Not started |

## How it works

Planned design for the host tool:

1. Run `pidin` on the target over SSH: threads, channels, file descriptors. Nothing is installed on the target.
2. Add an edge for each blocking wait. SEND and REPLY point to the server process, MUTEX to the owner thread, JOIN to the joined thread.
3. Remove the waits that a live thread can still end, such as a server thread in RECEIVE, and repeat until nothing changes. What is left can only end if a process is killed.
4. Report each cycle seen in two consecutive samples, with the threads that wait on it.

## Requirements

- Linux x86_64 host with bash, Python 3, an OpenSSH client and `timeout`.
- QNX SDP 8.0 for `qcc` (gcc 12.2.0), in `~/qnx800` or at the path in `QNX_ENV`.
- A QNX OS 8.0 x86_64 target with root SSH access. Tested on a QEMU image built with `mkqnximage --type=qemu --arch=x86_64 --ssh-ident=<public key>`.

## Quick start

The scripts reach the target through `IPCD_SSH`, an executable that runs its only argument as a shell command on the target. Replace `root@qnx-target` with your target, and add `-p` or `-i` if needed:

```bash
cat > ~/qnx-ssh <<'EOF'
#!/bin/sh
exec ssh -o BatchMode=yes -o LogLevel=ERROR root@qnx-target "$1"
EOF
chmod +x ~/qnx-ssh
export IPCD_SSH=$HOME/qnx-ssh
```

Build the demo programs, copy them to the target and start a deadlock:

```bash
./scripts/build-demo.sh               # output in demo/build/x86_64/
./scripts/deploy-demo.sh              # copies the programs to /tmp/ipcd on the target
./scripts/scenario.sh msg-deadlock    # starts the scenario, waits for the deadlock
./scripts/capture.sh msg-deadlock     # pidin output in captures/raw/msg-deadlock/
./scripts/scenario.sh stop
```

The scenarios are described in [`demo/README.md`](demo/README.md).

## Configuration

Environment variables read by the scripts:

| Variable | Default | Meaning |
|---|---|---|
| `IPCD_SSH` | `$HOME/qnx-vm/vm-ssh.sh` | Executable that runs its argument as a shell command on the target |
| `IPCD_SSH_TIMEOUT` | `120` | Seconds after which a remote command is stopped |
| `IPCD_REMOTE_DIR` | `/tmp/ipcd` | Directory on the target for the programs and their logs |
| `QNX_ENV` | `$HOME/qnx800/qnxsdp-env.sh` | QNX SDP environment script |

The scripts write to `IPCD_REMOTE_DIR` as root, so they refuse a path that another user could change. They walk the path from `/` and follow each symlink on it, walking its target from `/` too. Every directory and symlink met must belong to root or to the SSH user. Directories must not be writable by group or others unless sticky, like `/tmp`; `IPCD_REMOTE_DIR` itself must not be writable by them at all. Symlinks must point to absolute paths without `..`, and must not be in a directory that group or others can write, even a sticky one: on QNX 8.0 other users can remove or rename a root symlink in `/tmp`. `scripts/deploy-demo.sh` creates missing directories with mode 755.

Exit status of the scripts: 0 success, 1 failure, 2 usage error or invalid variable.

## Repository layout

| Path | Content |
|---|---|
| `demo/` | C programs for the target: `audio-srv`, `config-srv`, `demo-client`, `mutex-demo` |
| `scripts/` | Host scripts: build, deploy, scenarios, capture, reduction, repository check |
| `testdata/pidin/` | Reduced `pidin` output for each scenario, with the expected verdict in `EXPECTED.md` |

## Development

To refresh the test data of a scenario, capture it and keep only the processes the tests need:

```bash
./scripts/scenario.sh msg-deadlock
./scripts/capture.sh msg-deadlock
python3 scripts/reduce_capture.py captures/raw/msg-deadlock testdata/pidin/msg-deadlock
```

`reduce_capture.py` checks the raw files before it writes, then replaces the output directory and keeps its `EXPECTED.md`. File formats and `pidin` behaviour: [`testdata/pidin/README.md`](testdata/pidin/README.md).

Before each commit:

```bash
./scripts/check-repo-clean.sh
```

It fails on binaries, archives, disk images, symlinks, submodules, QNX SDP headers, secrets, personal paths and files over 1 MiB. The QNX SDP license does not allow redistributing its files.

## License

Apache-2.0: see [`LICENSE`](LICENSE) and [`NOTICE`](NOTICE). QNX is a trademark of BlackBerry Limited. This project is not affiliated with or endorsed by BlackBerry Limited.
