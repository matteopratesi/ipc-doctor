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
| Host tool: web view, `watch` command | Done |

## How it works

The `check` command of the host tool:

1. Runs `pidin` on the target over SSH: threads, channels, file descriptors. Nothing is installed on the target.
2. Adds an edge for each blocking wait. SEND and REPLY point to the server process, MUTEX to the owner thread, JOIN to the joined thread.
3. Removes the waits that a live thread can still end, such as a SEND to a server with a thread in RECEIVE, and repeats until nothing changes. What is left are threads that, for the model, wait only for blocked threads.
4. Does this for each sample, two by default, and reports each cycle seen in all of them, with the threads that wait behind it.

The `watch` command takes samples in the same way until it is stopped, and serves a local page that draws the wait-for graph of the latest one.

The model and its limits: [`docs/MODEL.md`](docs/MODEL.md).

## Requirements

- Linux x86_64 host with bash, Python 3, an OpenSSH client and `timeout`.
- JDK 21 or later to build the host tool. A JRE 21 or later is enough to run it. The tool alone needs neither the QNX SDP nor a target.
- QNX SDP 8.0 for `qcc` (gcc 12.2.0), in `~/qnx800` or at the path in `QNX_ENV`.
- A QNX OS 8.0 x86_64 target with root SSH access. Tested on a QEMU image built with `mkqnximage --type=qemu --arch=x86_64 --ssh-ident=<public key>`.
- For `check` on a target: `pidin`, `timeout` and a POSIX shell as the login shell on the target. The image built by `mkqnximage` has them.
- For `watch`: a Java runtime with the `jdk.httpserver` module, listed by `java --list-modules | grep jdk.httpserver`, and a recent browser for the page.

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

Watch the captures in a browser. The tool prints the address of the page, takes a sample from each directory, then from the last one again, until Ctrl-C:

```bash
build/install/ipcdoctor/bin/ipcdoctor watch --replay testdata/pidin/ok-idle --replay testdata/pidin/msg-deadlock
```

Open `http://127.0.0.1:8787/`. After the first samples, green for `ok-idle` and amber for the first sample of `msg-deadlock`, the page stays red: the cycle is in two samples in a row.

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

Or watch the target: open the printed address, then start and stop a scenario from another terminal. Ctrl-C stops `watch`.

```bash
build/install/ipcdoctor/bin/ipcdoctor watch --ssh-command "$IPCD_SSH"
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

## Watch

```text
ipcdoctor watch --replay <dir> [--replay <dir>]... [--loop] [<page options>]
ipcdoctor watch [-p <port>] [-i <file>] [-o <option>]... <destination> [--timeout <n>] [--no-fds] [<page options>]
ipcdoctor watch --ssh-command <executable> [--timeout <n>] [--no-fds] [<page options>]
```

`watch` takes a sample as `check` does, then another one after `--interval-ms`, until it is stopped, and serves a page on 127.0.0.1 with the wait-for graph of the latest sample. It prints only the address of the page, and does not open a browser. One source for each run: capture directories, a destination for `ssh`, or an executable.

| Option | Meaning |
|---|---|
| `--replay <dir>` | A capture directory, one for each sample, in the order given. At most 100. After the last one, it is read again at every sample |
| `--loop` | With `--replay`: after the last directory, start again from the first |
| `<destination>`, `-p <port>`, `-i <file>`, `-o <option>`, `--ssh-command <executable>` | As for `check` |
| `--timeout <n>` | Seconds allowed for one sample, 5 to 600. Default 30 |
| `--no-fds` | Do not run `pidin fds` |
| `--http-port <n>` | Port of the page on 127.0.0.1: 1024 to 65535, or 0 for a free one. Default 8787 |
| `--interval-ms <n>` | Milliseconds between two samples, 100 to 60000. Default 1000 |
| `--confirm-after <n>` | Samples in a row that must show a cycle, 1 to 100. Default 2 |

The page options are `--http-port`, `--interval-ms` and `--confirm-after`. `--timeout` and `--no-fds` do not go with `--replay`, `--loop` goes only with it, and `-p`, `-i` and `-o` go only with a destination.

The page:

- The strip at the top gives the verdict of the latest sample: green `OK: no deadlock`; amber `Possible deadlock`, for a cycle seen in fewer than `--confirm-after` samples in a row; red `DEADLOCK`. It is grey before the first sample, `Waiting for the first sample`; after a failed sample, `NO DATA`; and while the page cannot reach the tool, `Disconnected`. Below it: the sample number, the source, and the counts of processes, threads and blocking waits.
- The graph has a box for each process, with its threads, and an arrow for each blocking wait, labelled with its type and, for SEND and REPLY, its channel when known. SEND and REPLY point to the server process, even when it is their own, MUTEX to the owner thread, JOIN to the joined thread. A thread that sends to its own process points to itself only if it is the only thread of the process and the thread list of the process is complete; otherwise it points to the box. By default it draws only the threads in a blocking wait or that a MUTEX or JOIN waits for, their processes, and the processes that a SEND or REPLY waits for; what was drawn in an earlier sample stays while it exists. `All processes` draws every process and thread. The nodes move only when the set of nodes drawn changes; `Fit` brings the whole graph into view.
- The panel lists each cycle as `check` does: its threads, the threads blocked behind it and why, with a link to the QNX documentation on the send hierarchy when messages are involved. A click on the title of a cycle selects its threads and brings them into view. A click on a box, a thread or an arrow shows its details; the details follow it while it is drawn. The warnings of the sample are in a closed section.

| In the legend | Look |
|---|---|
| In a confirmed cycle | Thick red arrow; thread and box with a red border |
| In a cycle not confirmed yet | Amber arrow; thread and box with an amber border |
| Blocked behind a cycle | Thin dashed red arrow; thread with a dashed red border |
| Open wait | Thin dashed grey arrow, with a tint for each type |
| CONDVAR or SEM: not followed | Thread with a dotted border |
| Thread list incomplete | Box with a dashed border, `(incomplete)` after its name |

Red is not the only mark: thickness, dashes and labels tell these apart too.

A failed sample does not stop `watch`. Its reason goes to standard error as `ipcdoctor: <reason>`, once for each run of failures with the same reason. The page says `NO DATA: <reason>` and keeps the last graph, faded, with its counts after `Graph of sample <n>`, the sample it comes from; a cycle must again be seen in `--confirm-after` samples in a row.

Exit status:

| Status | When |
|---|---|
| 0 | The help asked for with `--help` |
| 2 | Usage error; a `--replay` directory that cannot be read, a port in use or a failed write to standard output, before the first sample |
| 128 plus the signal number | Stopped by a signal: 130 with Ctrl-C, 143 with SIGTERM, 129 with SIGHUP |

`watch` never exits with 1: a deadlock is on the page. On a signal it takes no new sample, stops the child in progress as `check` does, then closes the page.

The page is served on 127.0.0.1 only, and the tool listens on no other address. There is no authentication: anyone with a session on the machine can read it, with the names, pids and states of the processes of the target. To look at it from another machine, forward the port over SSH with the same number on both ends, as the port is part of the `Host` check: on that machine run `ssh -L 8787:127.0.0.1:8787 <host>`, where `<host>` runs `watch`, then open `http://127.0.0.1:8787/` in its browser. A request is answered only if its `Host` is `127.0.0.1` or `localhost` with the port in use, and its `Origin`, if it has one, is `http://` followed by that `Host` in lowercase: the two names are two origins. Only GET is served, and the body of a request is never read. The page asks only its own address: its script and style, the vendored Cytoscape.js, the state at `/api/state` and its updates at `/events`. It makes no request to the network; the link to the QNX documentation opens only on a click.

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
- The page of `watch` draws at most 200 processes and 400 threads, chosen in this order: threads in confirmed cycles, in other cycles, blocked behind a cycle, in other blocking waits, in open waits, those a MUTEX or JOIN waits for, those drawn before, then the others. The line under the strip then says `Graph cut: <a> of <b> threads drawn`. The panel lists at most 20 cycles, 20 threads and 20 threads blocked behind each cycle, 20 warnings and 40 detail rows for each element. Labels are cut to 40 characters a line, values to 200 and the lines of the panel to 400.
- At most 8 pages, or tabs, get the updates as a stream; the others ask for the state at a fixed interval. The server uses at most 16 threads and, where the JDK reads `jdk.httpserver.maxConnections`, 64 connections. A local process that keeps them busy, with requests left half sent or connections left open, keeps the page from answering until it closes them; the sampling goes on and Ctrl-C still works.
- Some malformed requests, such as one without a `Host` header, with two, or with an invalid URI, are refused by the HTTP server of the JDK before the tool sees them: the answer is a short fixed error page, without the headers that the tool sets on its own answers, such as `Content-Security-Policy`.
- Channel flags are shown in hex, as `pidin` prints them. CONDVAR and SEM waits are marked on the page and not followed.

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
| `src/main/kotlin/` | Host tool: `pidin` parser, snapshot model, wait-for graph, collection over SSH, command line, page server and view state |
| `src/main/resources/web/` | The page of `watch`: `index.html`, `style.css`, `app.js`; in `vendor/`, Cytoscape.js 3.35.0 and its license |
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

Apache-2.0: see [`LICENSE`](LICENSE) and [`NOTICE`](NOTICE). Cytoscape.js, in `src/main/resources/web/vendor/`, is under the MIT license: see [`NOTICE`](NOTICE). QNX is a trademark of BlackBerry Limited. This project is not affiliated with or endorsed by BlackBerry Limited.
