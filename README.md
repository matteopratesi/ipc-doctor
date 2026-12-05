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
| Host tool: `pidin` parser and `snapshot` command | Done |
| Host tool: wait-for graph, `check` command, collection over SSH | Done |
| Host tool: web view | Not started |

## How it works

The `check` command of the host tool:

1. Runs `pidin` on the target over SSH: threads, channels, file descriptors. Nothing is installed on the target.
2. Adds an edge for each blocking wait. SEND and REPLY point to the server process, MUTEX to the owner thread, JOIN to the joined thread.
3. Removes the waits that a live thread can still end, such as a SEND to a server with a thread in RECEIVE, and repeats until nothing changes. What is left are threads that, for the model, wait only for blocked threads.
4. Does this for each sample, two by default, and reports each cycle seen in all of them, with the threads that wait behind it.

The model and its limits: [`docs/MODEL.md`](docs/MODEL.md).

## Requirements

- Linux x86_64 host with bash, Python 3, an OpenSSH client and `timeout`.
- JDK 21 or later to build the host tool. A JRE 21 or later is enough to run it. The tool alone needs neither the QNX SDP nor a target.
- QNX SDP 8.0 for `qcc` (gcc 12.2.0), in `~/qnx800` or at the path in `QNX_ENV`.
- A QNX OS 8.0 x86_64 target with root SSH access. Tested on a QEMU image built with `mkqnximage --type=qemu --arch=x86_64 --ssh-ident=<public key>`.
- For `check` on a target: `pidin`, `timeout` and a POSIX shell as the login shell on the target. The image built by `mkqnximage` has them.

## Quick start

Build the host tool and read a capture from `testdata/pidin/`:

```bash
./gw installDist
build/install/ipcdoctor/bin/ipcdoctor snapshot --from testdata/pidin/msg-deadlock
build/install/ipcdoctor/bin/ipcdoctor snapshot --from testdata/pidin/msg-deadlock |
  jq '.processes[] | select(.name == "config-srv") | .threads'
```

`./gw` runs the Gradle wrapper with its cache in `.gradle-home/`. `./gradlew` works the same and uses `~/.gradle`.

Look for a deadlock in a capture: `msg-deadlock` has one, `slow-chain` does not.

```bash
build/install/ipcdoctor/bin/ipcdoctor check --from testdata/pidin/msg-deadlock; echo "exit=$?"
build/install/ipcdoctor/bin/ipcdoctor check --from testdata/pidin/slow-chain
```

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

Check the target while a scenario runs, through `IPCD_SSH` or through `ssh`:

```bash
./scripts/scenario.sh msg-deadlock
build/install/ipcdoctor/bin/ipcdoctor check --ssh-command "$IPCD_SSH"
build/install/ipcdoctor/bin/ipcdoctor check root@qnx-target
./scripts/scenario.sh stop
```

The scenarios are described in [`demo/README.md`](demo/README.md).

## Snapshot

`ipcdoctor snapshot --from <dir>` reads a capture directory, as written by `scripts/capture.sh`, and prints one JSON document on standard output.

| File | Command on the target |
|---|---|
| `threads-v.txt`, read if present | `pidin -v -F "%a %b %N %h %J %B"` |
| `threads.txt`, read otherwise | `pidin -F "%a %b %N %h %J %B"` |
| `channels.txt` | `pidin channels` |
| `fds.txt` | `timeout 5 pidin fds` |

With `-v` the Blocked column also names the server and the connection, and MUTEX values are not cut.

| Field | Content |
|---|---|
| `threadsVerbose` | The threads come from `threads-v.txt` |
| `sources` | `ok`, `partial`, `missing` or `error` for `threads`, `channels` and `fds`. `timeout` is reserved for the collection over SSH |
| `warnings` | What could not be read |
| `processes[]` | `pid`, `name`, `path`; `seenIn`: the files that list the process; `partial`: a line of the thread list with its pid was left out, a repeated thread included. A line left out before its pid was read makes every process of the thread list `partial`. A pid seen only in lines left out is a process with `partial` and no threads |
| `processes[].threads[]` | `tid`, `name`, `state`; `blockedRaw`: the Blocked column as printed; `wait`: what the thread waits for |
| `processes[].channels[]` | `chid`, `flags`, `pulseQ`, `sendQ`, `receiveQ`, `replyQ`, `type`. `pidin` prints `chid` and `flags` in hex |
| `processes[].connections[]` | One per line of `pidin fds`: `fd` (`id`, `side`), `serverPid`, `kind`, `raw`. `CHANNEL` adds `serverName` and `chid`; `MOUNT` adds `offset` and `target`; `FILE` adds `mode`, `offset` and `target`; `OTHER` adds the same when the text has that form |

`wait.type` is `process` for SEND and REPLY: `kind`, the server `pid`, and with `-v` also `name`, `coid`, `chid` and `scoid`; `channel` for RECEIVE: `chid`; `mutex`: `addr`, `ownerPid`, `ownerTid` and `count`; `sync` for CONDVAR and SEM: `kind` and `addr`; `thread` for JOIN: `tid`. A field that is not known is left out. A value that `pidin` may have cut never gives a number that may be incomplete, and neither does the last line of a file without a final line end, which may have been cut.

A line that cannot be read is left out and makes its file `partial`, as does a line that repeats a thread, a chid or an fd already read: the first one is kept. Each warning also goes to standard error as `ipcdoctor: warning: <text>`. A warning about a line reads `<file>:<line>: <message>: '<quote>'`. The quote is the line, or the Blocked value for a warning about it, cut to 80 bytes, with `?` for each byte outside printable ASCII.

Without a readable thread list nothing is printed on standard output. A missing or unreadable `channels.txt` or `fds.txt` only shows in `sources` and `warnings`.

Exit status: 0 the JSON was printed, with or without warnings, or the help asked for with `--help`; 2 any error, such as a usage error, no readable thread list, a failed write to standard output, or no memory left. 1 is reserved for the `check` command: deadlock found.

## Check

```text
ipcdoctor check --from <dir> [--from <dir>]... [--format text|json] [--report <file>]
ipcdoctor check [-p <port>] [-i <file>] [-o <option>]... <destination> [<sample options>] [--format text|json] [--report <file>]
ipcdoctor check --ssh-command <executable> [<sample options>] [--format text|json] [--report <file>]
```

One source for each run: capture directories, a destination for `ssh`, or an executable.

| Option | Meaning |
|---|---|
| `--from <dir>` | A capture directory, as written by `scripts/capture.sh`. Each one is a sample, in the order given. At most 100 |
| `<destination>` | The target for `ssh`, as `[user@]host`. It cannot start with `-` |
| `-p <port>`, `-i <file>`, `-o <option>` | Port, identity file and options for `ssh`. Only `-o` can be repeated |
| `--ssh-command <executable>` | Instead of `ssh`: an executable that runs its only argument as a shell command on the target, as `IPCD_SSH` does |
| `--samples <n>` | Samples to take, 1 to 100. Default 2 |
| `--interval-ms <n>` | Milliseconds between two samples, 0 to 60000. Default 1000 |
| `--timeout <n>` | Seconds allowed for one sample, 5 to 600. Default 30 |
| `--no-fds` | Do not run `pidin fds` |
| `--format text\|json` | Output format. Default `text` |
| `--report <file>` | Also write the JSON report to this file |

The sample options are `--samples`, `--interval-ms`, `--timeout` and `--no-fds`: they do not go with `--from`. `-p`, `-i` and `-o` go only with a destination.

What `ssh`, or the `--ssh-command` executable, writes to standard error becomes warnings of the sample, as `target: <line>`, at most 5 lines for each sample. OpenSSH 10.2, for example, warns at each connection when the key exchange is not post-quantum. `-o LogLevel=ERROR` hides such lines, as in the `IPCD_SSH` script above.

Each sample runs one shell command on the target: `pidin -v -F "%a %b %N %h %J %B"`, `pidin channels` and `pidin fds`, each under `timeout`, between marker lines. Nothing is written on the target. A sample fails if the thread list cannot be read; a failed `pidin channels` or `pidin fds` only leaves a warning. The command and its limits: [`docs/MODEL.md`](docs/MODEL.md#8-collection).

A cycle is a deadlock only if its threads are blocked on the same waits in every sample: in each of the `--samples` samples of a target, in each `--from` directory. A cycle of the last sample that an earlier one lacks is reported as unconfirmed; a cycle that the last sample lacks only leaves a warning. Neither is a deadlock.

Text output, for `--from testdata/pidin/msg-deadlock`:

```text
DEADLOCK: 1 cycle

Cycle 1, in 1 sample:
  audio-srv 6508566 thread 1 "rx-0": REPLY on config-srv 6524951, channel 1 (SendQ 0, ReceiveQ 0, ReplyQ 1)
  config-srv 6524951 thread 1 "rx-0": SEND on audio-srv 6508566, channel 1 (SendQ 1, ReceiveQ 0, ReplyQ 1)
Blocked behind it:
  demo-client 6541336 thread 1 "main": REPLY on audio-srv 6508566, channel 1 (SendQ 1, ReceiveQ 0, ReplyQ 1)
Why:
  audio-srv thread 1 waits for a reply from config-srv. Threads of config-srv in SEND, REPLY, MUTEX or JOIN: thread 1 (SEND).
  config-srv thread 1 sends to audio-srv on channel 1, and no thread of audio-srv is in RECEIVE on it. Threads of audio-srv in SEND, REPLY, MUTEX or JOIN: thread 1 (REPLY).
  These threads stay blocked until one of the processes is stopped.
```

If a server of a cycle has threads out of the blocking waits, "Why" names them, and its last line points to the limits of the model instead.

Without a confirmed cycle the text starts with `OK: no deadlock in <n> sample(s)` and lists the blocking waits, each with the reason it is open. Each list shows at most 20 threads, then a count; the JSON report has them all. Names from the target are printed with `?` for each character outside printable ASCII.

The JSON report, `--format json`:

| Field | Content |
|---|---|
| `schema` | `ipcdoctor.report/1` |
| `verdict` | `OK`, `DEADLOCK` or `ERROR` |
| `samples` | Samples read |
| `confirmAfter` | Samples a cycle must be in |
| `threadsVerbose`, `sources` | As in the snapshot, for the last sample |
| `deadlocks[]` | Confirmed cycles: `confirmedInSamples`, `cycle` (its threads), `victims` (the threads blocked behind it), `explanation` (the lines under "Why") |
| `unconfirmed[]` | The other cycles of the last sample, with the same fields |
| `waits[]` | Each blocking wait of the last sample but those of the `pidin` that took it |
| `warnings` | At most 100, then a count |
| `error` | With `ERROR`, the reason. The lists are then empty |

A thread has `pid`, `process`, `tid`, `thread`, `state` and, when known, `on`, what it waits for: `pid` and `process`; `tid` and `thread` for MUTEX and JOIN; `mutex`, the address; `chid` when known; `sendQ`, `receiveQ` and `replyQ` when `pidin channels` lists the channel. A wait in `waits` that can still end has `open`, the reason:

| `open` | In the text |
|---|---|
| `target-unknown` | the Blocked value could not be read |
| `owner-unknown` | the mutex owner could not be read |
| `owner-missing` | the mutex owner is not in the thread list |
| `thread-missing` | the joined thread is not in the thread list |
| `process-missing` | the server is not in the thread list |
| `process-partial` | the thread list of `<process>` is incomplete: the server, the process of the mutex owner or that of the joined thread |
| `server-runnable` | a thread of `<server>` is RUNNING or READY |
| `receiver-ready` | a thread of `<server>` is in RECEIVE on the channel |
| `no-blocked-server-thread` | no thread of `<server>` is in SEND, REPLY, MUTEX or JOIN |
| `resolver-live` | a thread it waits for is not blocked |

Warnings go to standard error as `ipcdoctor: warning: <text>`, and to the report. The warnings of a sample name the outputs as the files of a capture, `threads-v.txt`, `channels.txt` and `fds.txt`, also on a target. A failed sample goes to standard error as `ipcdoctor: <reason>`: in text nothing goes to standard output, in JSON the report has `verdict` `ERROR`.

`--report <file>` writes the JSON report to the file as well, `ERROR` included, but not after a usage error. The directory must exist: it is not created. The report goes to a temporary file in the same directory, which then replaces the file whole. A symbolic link, a directory, a FIFO or a device at the path when the write starts is refused and left as it is. A symbolic link that appears there during the write is replaced, not the file it points to: the rename replaces the entry.

Exit status:

| Status | When |
|---|---|
| 0 | No confirmed cycle, with or without warnings and unconfirmed cycles; or the help asked for with `--help` |
| 1 | At least one confirmed cycle, and no error |
| 2 | Any error: usage error, failed sample, failed write to standard output or to the report file, no memory left |

An error wins over a deadlock. A signal, such as Ctrl-C, ends the check with 128 plus the signal number: no new write begins, a write already in progress may finish within a short wait, and the child and the descendants it still has get SIGTERM, then SIGKILL. A process left in the background by the child, or by a descendant, that already exited is not stopped: a `--ssh-command` script must end with `exec ssh ...`, as `~/qnx-ssh` in the quick start.

## SSH

With a destination the tool runs the `ssh` found in `PATH`:

```text
ssh -o BatchMode=yes [-p <port>] [-i <file>] [-o <option>]... -o UpdateHostKeys=no -- <destination> <command>
```

- `BatchMode=yes` comes first and cannot be changed, as `ssh` keeps the first value of an option: `ssh` never asks for a password or a passphrase.
- An unknown host makes `ssh` fail, and the check exits 2 with its message. The tool never passes `StrictHostKeyChecking`. `-o StrictHostKeyChecking=accept-new` is a choice of the user: `ssh` then adds the host to its `known_hosts`.
- `UpdateHostKeys=no` keeps `ssh` from adding keys of a known host to `known_hosts`. It comes after the options of the user, who can change it.
- Each `-o` goes to `ssh` as it is, one argument. No value of the user is part of the command run on the target.
- `--ssh-command` is an executable, not a command line: it is not split on spaces, and it gets the command for the target as its only argument.
- The destination cannot start with `-` or have spaces of any kind, U+00A0 included, or control characters. It and the values of `-i`, `-o` and `--ssh-command` must be text in the charset of the locale, ASCII with `LC_ALL=C`: otherwise `ssh` would get other bytes. Such a value is a usage error.

## Limits

- A cycle that forms and ends between two samples is not seen, and SEM, CONDVAR, RWLOCK or BARRIER waits are not followed.
- Two servers that call each other are reported even when a third thread may still answer, and a victim is likely, not certain.
- A RUNNING or READY thread makes every SEND and REPLY to its process open: a livelock is not seen.

The full list: [`docs/MODEL.md`](docs/MODEL.md#7-limits).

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
| `docs/` | `MODEL.md`: the wait-for model and its limits |
| `src/main/kotlin/` | Host tool: `pidin` parser, snapshot model, wait-for graph, collection over SSH, command line |
| `src/test/kotlin/` | Tests of the host tool |
| `gw`, `gradlew`, `gradle/`, `*.gradle.kts`, `gradle.properties` | Gradle build |
| `.github/workflows/` | CI: builds and tests the host tool |

## Development

Build and run the tests:

```bash
./gw build
IPCD_RAW_SAMPLES=<dir> ./gw test
```

The second command adds a test on whole `pidin` outputs of an idle target, kept outside the repository: `pidin.txt`, `pidin-F.txt`, `pidin-channels.txt` and `pidin-fds.txt` in `<dir>`, from `pidin`, `pidin -F "%a %b %N %h %J %B"`, `pidin channels` and `pidin fds`. The test checks counts taken from those files. Without the variable it is skipped. The CI builds with Temurin 21.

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
