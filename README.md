# IPC Doctor

Finds message-passing deadlocks on QNX OS 8.0 from a Linux host.

QNX services talk through synchronous messages: `MsgSend()` blocks the client until the server replies. If two servers send to each other, or a thread holds a mutex while it sends, the threads in the cycle stay blocked until one of them is killed. Nothing crashes and nothing is logged. `pidin` shows the state of each thread, but not the cycle. IPC Doctor is a host tool that reads `pidin` over SSH, builds a wait-for graph and reports the cycle and the threads stuck behind it.

Built for the QNX Global Hackathon 2026. Tested on QNX OS 8.0 in a QEMU x86_64 image built with `mkqnximage`; demo programs built with `qcc` (gcc 12.2.0) from QNX SDP 8.0.

![The watch page: a confirmed cycle between audio-srv and config-srv, in red, with the explanation in the panel](docs/img/watch-msg-deadlock.png)

## Why on QNX

On QNX OS 8.0 drivers, file systems and services are separate processes that talk through synchronous messages. A client stays blocked in `MsgSend()` until the server replies. So one design rule matters: sends go down a hierarchy, and two processes never send to each other ([the send hierarchy](https://www.qnx.com/developers/docs/8.0/com.qnx.doc.neutrino.getting_started/topic/s1_msg_sendhierarchy.html)). The kernel does not enforce the rule. When code breaks it, the threads in the cycle stay blocked, their processes stay alive and the rest of the system keeps running. On a real-time system that is a function that stops answering, with no fault to look at.

The kernel already knows who waits for whom. The blocked states are part of the QNX thread model, and `pidin` prints them for every thread, with what the thread waits for. IPC Doctor reads that over SSH and follows the waits. It installs nothing on the target and changes nothing on it, so it also fits a target that must stay as it is, such as a unit under test.

## Try it without a QNX target

The tool also reads `pidin` output saved from a target. This needs a JDK 21 or later, and neither the QNX SDP nor a target. The first build downloads Gradle and the dependencies.

```bash
git clone https://github.com/matteopratesi/ipc-doctor.git
cd ipc-doctor
./gw installDist
build/install/ipcdoctor/bin/ipcdoctor check --from testdata/pidin/msg-deadlock; echo "exit=$?"
build/install/ipcdoctor/bin/ipcdoctor check --from testdata/pidin/slow-chain; echo "exit=$?"
build/install/ipcdoctor/bin/ipcdoctor watch --replay testdata/pidin/ok-idle --replay testdata/pidin/slow-chain --replay testdata/pidin/msg-deadlock
```

`check` prints the cycle of `msg-deadlock` between audio-srv and config-srv, the client blocked behind it and why, then `exit=1`. For `slow-chain` it prints `OK: no deadlock in 1 sample`, the two waits that can still end, and `exit=0`: a slow server is not a deadlock.

`watch` prints the address of its page, `http://127.0.0.1:8787/`: open it in a browser. The tool takes a sample from each directory, then from the last one again, until Ctrl-C. After the first samples, green for `ok-idle` and `slow-chain`, amber for the first sample of `msg-deadlock`, the page stays red: the cycle is in two samples in a row.

The captures in `testdata/pidin/` are real `pidin` output from QNX OS 8.0, reduced to the processes the tests need. The expected verdict of each one is in its `EXPECTED.md`.

`./gw` runs the Gradle wrapper with its cache in `.gradle-home/`. `./gradlew` works the same and uses `~/.gradle`.

## Full demo on QNX OS 8.0

It needs:

- QNX SDP 8.0 on the host, for `qcc`: see [installing the SDP](https://www.qnx.com/developers/docs/8.0/com.qnx.doc.qnxsdp.quickstart/topic/install_host.html) and, for a license, [QNX Everywhere](https://qnx.software/en/developers/get-started/qnx-everywhere).
- A QNX OS 8.0 x86_64 target with SSH access as root. Tested on a QEMU image built with [`mkqnximage`](https://www.qnx.com/developers/docs/8.0/com.qnx.doc.neutrino.utilities/topic/m/mkqnximage.html), as in [Requirements](#requirements).

The scripts reach the target through `IPCD_SSH`, an executable that runs its only argument as a shell command on the target. Replace `root@qnx-target` with your target, and add `-p` or `-i` if needed:

```bash
cat > ~/qnx-ssh <<'EOF'
#!/bin/sh
exec ssh -o BatchMode=yes -o LogLevel=ERROR root@qnx-target "$1"
EOF
chmod +x ~/qnx-ssh
export IPCD_SSH=$HOME/qnx-ssh
```

Build the demo programs, copy them to the target, build the host tool and run the demo:

```bash
./scripts/build-demo.sh     # qcc: output in demo/build/x86_64/
./scripts/deploy-demo.sh    # copies the programs to /tmp/ipcd on the target
./gw installDist            # the host tool: output in build/install/ipcdoctor/
./scripts/demo.sh           # the whole sequence, one step at each Enter
```

`demo.sh` prints the title and the command of each step, runs it, then waits for Enter. Open the page when step 2 prints its address. The steps, as `./scripts/demo.sh --dry-run` prints them, and what the page shows:

1. Start the two servers: `ok-idle`. There is no page yet.
2. Watch the target: `watch` in the background. Green, with no graph or only waits of the system.
3. A request that works: `demo-client play` on the target prints `play ok:` and the rate. Still green.
4. A slow server is not a deadlock: `slow-chain`. Green, with thin dashed grey arrows.
5. Two servers that send to each other: `msg-deadlock`. Amber, then red. A click on the title of the cycle, in the panel, selects its threads and brings them into view.
6. The same answer for a script: `check` prints the cycle and `exit=1`. The page stays red.
7. A mutex held across a send: `mixed-deadlock`. Red, with a MUTEX arrow inside audio-srv.
8. Stop: the scenario stops, then `watch`. The page says `Disconnected`.

`--short` leaves out steps 4 and 7, `--http-port <n>` sets the port of the page, and `--dry-run` prints the steps without running anything. On an error or on Ctrl-C the script stops the scenario and the `watch` it started.

### By hand

Start a deadlock and save the `pidin` output:

```bash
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

The programs and the scenarios are described in [`demo/README.md`](demo/README.md).

A codelab finds the same deadlock by hand, with `pidin` only, then with the tool: [Find a message-passing deadlock on QNX OS 8.0](docs/codelab/index.md).

## Where QNX OS 8.0 is used

| Where | QNX OS 8.0 API or utility | Role |
|---|---|---|
| [`demo/audio-srv.c`](demo/audio-srv.c): `main()`, `rx_loop()`, `ask_config()` | [`name_attach()`](https://www.qnx.com/developers/docs/8.0/com.qnx.doc.neutrino.lib_ref/topic/n/name_attach.html), [`MsgReceive()`](https://www.qnx.com/developers/docs/8.0/com.qnx.doc.neutrino.lib_ref/topic/m/msgreceive.html), [`name_open()`](https://www.qnx.com/developers/docs/8.0/com.qnx.doc.neutrino.lib_ref/topic/n/name_open.html), [`MsgSend()`](https://www.qnx.com/developers/docs/8.0/com.qnx.doc.neutrino.lib_ref/topic/m/msgsend.html) | A server that sends to another server while its client waits |
| [`demo/config-srv.c`](demo/config-srv.c): `main()`, `hires_rate()` | `name_attach()`, `MsgSend()` towards the server that is waiting for it | The send that breaks the hierarchy |
| [`demo/demo-client.c`](demo/demo-client.c): `main()`, `play()` | `name_open()`, `MsgSend()` | The client left REPLY-blocked |
| [`demo/ipcd_common.h`](demo/ipcd_common.h): `ipcd_reply()`, `ipcd_lock()`, `ipcd_set_thread_name()` | [`MsgReply()`](https://www.qnx.com/developers/docs/8.0/com.qnx.doc.neutrino.lib_ref/topic/m/msgreply.html), `MsgError()`, [`pthread_mutex_lock()`](https://www.qnx.com/developers/docs/8.0/com.qnx.doc.neutrino.lib_ref/topic/p/pthread_mutex_lock.html), `pthread_setname_np()` | Replies, mutex locks, the thread names that `pidin` shows |
| [`demo/mutex-demo.c`](demo/mutex-demo.c): `run_worker()`, `main()` | `pthread_mutex_lock()` through `ipcd_lock()`, [`pthread_join()`](https://www.qnx.com/developers/docs/8.0/com.qnx.doc.neutrino.lib_ref/topic/p/pthread_join.html) | Threads in MUTEX and in JOIN |
| [`demo/Makefile`](demo/Makefile), [`scripts/build-demo.sh`](scripts/build-demo.sh) | [`qcc`](https://www.qnx.com/developers/docs/8.0/com.qnx.doc.neutrino.utilities/topic/q/qcc.html) `-Vgcc_ntox86_64` from QNX SDP 8.0 | Builds the demo programs |
| [`scripts/scenario.sh`](scripts/scenario.sh) | [`pidin`](https://www.qnx.com/developers/docs/8.0/com.qnx.doc.neutrino.utilities/topic/p/pidin.html), [`slay`](https://www.qnx.com/developers/docs/8.0/com.qnx.doc.neutrino.utilities/topic/s/slay.html) | Starts a scenario, waits for its thread states, stops it |
| [`src/main/kotlin/io/github/matteopratesi/ipcdoctor/collect/RemoteScript.kt`](src/main/kotlin/io/github/matteopratesi/ipcdoctor/collect/RemoteScript.kt): `RemoteScript.build()` | `pidin -v -F "%a %b %N %h %J %60B"`, `pidin channels`, `pidin fds`, each under `timeout` | The only commands the tool runs on the target |
| [`src/main/kotlin/io/github/matteopratesi/ipcdoctor/pidin/`](src/main/kotlin/io/github/matteopratesi/ipcdoctor/pidin/): `ThreadsParser`, `BlockedParser`, `ChannelsParser`, `FdsParser` | The output of `pidin` on QNX OS 8.0 | Thread states, what each thread is blocked on, channels, connections |
| [`src/main/kotlin/io/github/matteopratesi/ipcdoctor/graph/WaitGraph.kt`](src/main/kotlin/io/github/matteopratesi/ipcdoctor/graph/WaitGraph.kt): `Rules.outcome()` | The thread states SEND, REPLY and RECEIVE of [synchronous message passing](https://www.qnx.com/developers/docs/8.0/com.qnx.doc.neutrino.sys_arch/topic/ipc_Sync_messaging.html), MUTEX, JOIN | Which waits a live thread can still end |
| [`testdata/pidin/`](testdata/pidin/) | `pidin` output captured on QNX OS 8.0 in QEMU | Input of the tests, with the expected verdict in `EXPECTED.md` |

The three threads of `msg-deadlock`, as `pidin -F "%a %b %N %h %J %B"` prints them on the target, in [`testdata/pidin/msg-deadlock/threads.txt`](testdata/pidin/msg-deadlock/threads.txt). Blocked is the pid of the server:

```text
     pid tid name               thread name          STATE          Blocked
 6508566   1 audio-srv          rx-0                 REPLY          6524951
 6524951   1 config-srv         rx-0                 SEND           6508566
 6541336   1 demo-client        main                 REPLY          6508566
```

The formats of the `pidin` output are in [`testdata/pidin/README.md`](testdata/pidin/README.md), the model in [`docs/MODEL.md`](docs/MODEL.md).

## How it works

The `check` command of the host tool:

1. Runs `pidin` on the target over SSH: threads, channels, file descriptors. Nothing is installed on the target.
2. Adds an edge for each blocking wait. SEND and REPLY point to the server process, MUTEX to the owner thread, JOIN to the joined thread.
3. Removes the waits that a live thread can still end, such as a SEND to a server with a thread in RECEIVE, and repeats until nothing changes. What is left are threads that, for the model, wait only for blocked threads.
4. Does this for each sample, two by default, and reports each cycle seen in all of them, with the threads that wait behind it.

The `watch` command takes samples in the same way until it is stopped, and serves a local page that draws the wait-for graph of the latest one.

The `mcp` command serves the same check to a Model Context Protocol client, on standard input and output.

The model and its limits: [`docs/MODEL.md`](docs/MODEL.md).

## Requirements

- Linux x86_64 host with bash, Python 3, an OpenSSH client and `timeout`. `jq` for an example in [Snapshot](#snapshot).
- JDK 21 or later to build the host tool. A JRE 21 or later is enough to run it. The tool alone needs neither the QNX SDP nor a target.
- QNX SDP 8.0 for `qcc` (gcc 12.2.0), in `~/qnx800` or at the path in `QNX_ENV`.
- A QNX OS 8.0 x86_64 target with root SSH access. Tested on a QEMU image built with `mkqnximage --type=qemu --arch=x86_64 --ssh-ident=<public key>`.
- For `check` on a target: `pidin`, `timeout` and a POSIX shell as the login shell on the target. The image built by `mkqnximage` has them.
- For `watch`: a Java runtime with the `jdk.httpserver` module, listed by `java --list-modules | grep jdk.httpserver`, and a recent browser for the page.

## Snapshot

`ipcdoctor snapshot --from <dir>` reads a capture directory, as written by `scripts/capture.sh`, and prints one JSON document on standard output.

```bash
build/install/ipcdoctor/bin/ipcdoctor snapshot --from testdata/pidin/msg-deadlock |
  jq '.processes[] | select(.name == "config-srv") | .threads'
```

| File | Command on the target |
|---|---|
| `threads-v.txt`, read if present | `pidin -v -F "%a %b %N %h %J %60B"` |
| `threads.txt`, read otherwise | `pidin -F "%a %b %N %h %J %B"` |
| `channels.txt` | `pidin channels` |
| `fds.txt` | `timeout 5 pidin fds` |

With `-v` the Blocked column also names the server and the connection. `pidin -v` cuts SEND and REPLY values to the width of the column, 28 characters by default, so the tool asks for 60; it writes MUTEX values whole. A value that fills the column may be cut: its wait stays open, with a warning. Captures saved with the default width are still read.

| Field | Content |
|---|---|
| `threadsVerbose` | The threads come from `threads-v.txt` |
| `sources` | `ok`, `partial`, `missing` or `error` for `threads`, `channels` and `fds`. `timeout` is reserved for the collection over SSH |
| `warnings` | What could not be read |
| `processes[]` | `pid`, `name`, `path`; `seenIn`: the files that list the process; `partial`: a line of the thread list with its pid was left out, a repeated thread included. A line left out before its pid was read makes every process of the thread list `partial`. A pid seen only in lines left out is a process with `partial` and no threads |
| `processes[].threads[]` | `tid`, `name`, `state`; `blockedRaw`: the Blocked column as printed; `wait`: what the thread waits for |
| `processes[].channels[]` | `chid`, `flags`, `pulseQ`, `sendQ`, `receiveQ`, `replyQ`, `type`. `pidin` prints `chid` and `flags` in hex |
| `processes[].connections[]` | One per line of `pidin fds`: `fd` (`id`, `side`), `serverPid`, `kind`, `raw`. `CHANNEL` adds `serverName` and `chid`; `MOUNT` adds `offset` and `target`; `FILE` adds `mode`, `offset` and `target`; `OTHER` adds the same when the text has that form |

Text read from the target, such as names, paths and Blocked values, is decoded as UTF-8. Bytes that are not UTF-8, DEL and the C1 controls (U+0080 to U+009F) become U+FFFD, and the JSON escapes the characters under U+0020: no C0, DEL or C1 control character of the target reaches the terminal. Every other character stays in the JSON as it is, format characters included: bidirectional controls such as U+202E, zero-width characters, tags (U+E0020 to U+E007F), and the line separators U+2028 and U+2029. A terminal or an editor may show such a name in another order, or not show part of it.

`wait.type` is `process` for SEND and REPLY: `kind`, the server `pid`, and with `-v` also `name`, `coid`, `chid` and `scoid`; `channel` for RECEIVE: `chid`; `mutex`: `addr`, `ownerPid`, `ownerTid` and `count`; `sync` for CONDVAR and SEM: `kind` and `addr`; `thread` for JOIN: `tid`. A field that is not known is left out. A value that `pidin` may have cut never gives a number that may be incomplete, and neither does the last line of a file without a final line end, which may have been cut.

A line that cannot be read is left out and makes its file `partial`, as does a line that repeats a thread, a chid or an fd already read: the first one is kept. Each warning also goes to standard error as `ipcdoctor: warning: <text>`. A warning about a line reads `<file>:<line>: <message>: '<quote>'`. The quote is the line, or the Blocked value for a warning about it unless the value is empty, cut to 80 bytes, with `?` for each byte outside printable ASCII.

Without a readable thread list nothing is printed on standard output. A missing or unreadable `channels.txt` or `fds.txt` only shows in `sources` and `warnings`. A file of the directory that is a symbolic link is not read, as it could point to any file of the user: it is an `error`, with the warning `<file>: is a symbolic link`. The directory itself may be a link.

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

Each sample runs one shell command on the target: `pidin -v -F "%a %b %N %h %J %60B"`, `pidin channels` and `pidin fds`, each under `timeout`, between marker lines. Nothing is written on the target. A sample fails if the thread list cannot be read; a failed `pidin channels` or `pidin fds` only leaves a warning. The command and its limits: [`docs/MODEL.md`](docs/MODEL.md#8-collection).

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

Without a confirmed cycle the text starts with `OK: no deadlock in <n> sample(s)` and lists the blocking waits, each with the reason it is open. Each list shows at most 20 threads, then a count; the JSON report has them all. In the text, names from the target are printed with `?` for each character outside printable ASCII; the JSON report has them as the snapshot does.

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

`--report <file>` writes the JSON report to the file as well, `ERROR` included, but not after a usage error. The directory must exist: it is not created. The report goes to a temporary file in the same directory, which then replaces the file whole. The new file has the permissions that the umask gives, not those of the file it replaces. A symbolic link, a directory, a FIFO or a device at the path when the write starts is refused and left as it is. A symbolic link that appears there during the write is replaced, not the file it points to: the rename replaces the entry.

Exit status:

| Status | When |
|---|---|
| 0 | No confirmed cycle, with or without warnings and unconfirmed cycles; or the help asked for with `--help` |
| 1 | At least one confirmed cycle, and no error |
| 2 | Any error: usage error, failed sample, failed write to standard output or to the report file, no memory left |

An error wins over a deadlock. A signal, such as Ctrl-C, ends the check with 128 plus the signal number: no new write begins, a write already in progress may finish within a short wait, and the child and the descendants it still has get SIGTERM, then SIGKILL. A process left in the background by the child, or by a descendant, that already exited is not stopped: a `--ssh-command` script must end with `exec ssh ...`, as `~/qnx-ssh` in [Full demo on QNX OS 8.0](#full-demo-on-qnx-os-80).

For every command, the start script and the Java launcher exit with 1 when the tool cannot start, as with no `java` or a runtime older than 21: standard output is then empty. A script that must tell this from a deadlock checks that the text starts with `DEADLOCK`, or reads `verdict` in the JSON report.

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

![The watch page on a slow chain: green, with two open waits as thin dashed grey arrows](docs/img/watch-slow-chain.png)

The page:

- The strip at the top gives the verdict of the latest sample: green `OK: no deadlock`; amber `Possible deadlock`, for a cycle seen in fewer than `--confirm-after` samples in a row; red `DEADLOCK`. It is grey before the first sample, `Waiting for the first sample`; after a failed sample, `NO DATA`; and once its connection to the tool ends or fails, `Disconnected`. Below it: the sample number, the source, and the counts of processes, threads and blocking waits.
- The graph has a box for each process, with its threads, and an arrow for each blocking wait, labelled with its type and, for SEND and REPLY, its channel when known. SEND and REPLY point to the server process, even when it is their own, MUTEX to the owner thread, JOIN to the joined thread. A thread that sends to its own process points to itself only if it is the only thread of the process and the thread list of the process is complete; otherwise it points to the box. By default it draws only the threads in a blocking wait or that a MUTEX or JOIN waits for, their processes, and the processes that a SEND or REPLY waits for; what was drawn in an earlier sample stays while it exists; a box left with no thread and no arrow goes after ten samples in a row. `All processes` draws every process and thread. In `All processes` the boxes of the default view, when they are at most 8, keep its arrangement at the top left; the other boxes go under them. The nodes move only when the set of nodes drawn changes; in `All processes`, also when the set of the default view changes. The page opens on the whole graph, at a zoom where the labels stay readable. If the graph does not fit at that zoom, the page centres the cycles and the threads blocked behind them, or else what the default view draws; a part that does not fit either is shown from its top left corner. `Fit` shows all of it.
- The panel lists each cycle as `check` does: its threads, the threads blocked behind it and why, with a link to the QNX documentation on the send hierarchy when messages are involved. A click on the title of a cycle selects its threads and brings them into view. A click on a box, a thread or an arrow shows its details; the details follow it while it is drawn. `Blocked (pidin)` and `Connection (pidin fds)` are the text of `pidin`, where a letter at the end of an id marks a side channel: the format is in [`testdata/pidin/README.md`](testdata/pidin/README.md). The warnings of the sample are in a closed section.

| In the legend | Look |
|---|---|
| In a confirmed cycle | Thick red arrow; thread and box with a red border |
| In a cycle not confirmed yet | Amber arrow; thread and box with an amber border |
| Blocked behind a cycle | Thin dashed red arrow; thread with a dashed red border |
| Blocked behind a cycle not confirmed yet | Thin dashed amber arrow; thread with a dashed amber border |
| Open wait | Thin dashed grey arrow, with a tint for each type |
| CONDVAR or SEM: not followed | Thread with a dotted border |
| Thread list incomplete | Box with a dashed border, `(incomplete)` after its name |

Red is not the only mark: thickness, dashes and labels tell these apart too.

A failed sample does not stop `watch`. Its reason goes to standard error as `ipcdoctor: <reason>`, once for each run of failures with the same reason. The page says `NO DATA: <reason>` and keeps the last graph, faded, with its counts after `Graph of sample <n>`, the sample it comes from. The panel keeps the cycles of that sample, faded too, under `From the last good sample`. A cycle must again be seen in `--confirm-after` samples in a row.

Exit status:

| Status | When |
|---|---|
| 0 | The help asked for with `--help` |
| 2 | Usage error; a `--replay` directory that cannot be read, a port in use or a failed write to standard output, before the first sample |
| 128 plus the signal number | Stopped by a signal: 130 with Ctrl-C, 143 with SIGTERM, 129 with SIGHUP |

`watch` never exits with 1: a deadlock is on the page. On a signal it takes no new sample, stops the child in progress as `check` does, then closes the page.

The page is served on 127.0.0.1 only, and the tool listens on no other address. There is no authentication: anyone with a session on the machine can read it, with the names, pids and states of the processes of the target. To look at it from another machine, forward the port over SSH with the same number on both ends, as the port is part of the `Host` check: on that machine run `ssh -L 8787:127.0.0.1:8787 <host>`, where `<host>` runs `watch`, then open `http://127.0.0.1:8787/` in its browser. Open the address that `watch` prints, not `localhost`: under that name a browser may try `::1` first, where the tool does not listen and another user of the machine can. The page cannot tell who answers at its address: once `watch` has exited the port is free, a tab left open keeps asking, and another user of the machine who then listens on that port decides what the tab shows. Close the tab when `watch` ends. The tool answers a request only if its `Host` is `127.0.0.1` or `localhost` with the port in use, and its `Origin`, if it has one, is `http://` followed by that `Host` in lowercase: the two names are two origins. Some malformed requests, such as one without a `Host` header, are refused before, by the HTTP server of the JDK: see Limits. Only GET is served, and the body of a request is never read. The page asks only its own address: its script and style, the vendored Cytoscape.js, the state at `/api/state` and its updates at `/events`. It makes no request to the network; the link to the QNX documentation opens only on a click.

## MCP

```text
ipcdoctor mcp --from <dir> [--from <dir>]...
ipcdoctor mcp [-p <port>] [-i <file>] [-o <option>]... <destination> [<sample options>]
ipcdoctor mcp --ssh-command <executable> [<sample options>]
```

`mcp` serves the check to a [Model Context Protocol](https://modelcontextprotocol.io/) client that starts it as a child process: JSON-RPC 2.0 on standard input and standard output, a message on each line. The source and the options are those of [`check`](#check), without `--format` and `--report`, and they are fixed when the server starts. The server has a single tool, `ipc_check`, which takes no arguments: each call runs the check on that source and returns the text that `check` prints.

| Request | Answer |
|---|---|
| `server/discover` | The revision served without a session, `2026-07-28`, and the `tools` capability |
| `initialize` | For the clients of revisions `2025-11-25` and `2025-06-18`. To any other revision asked, the server answers `2025-11-25` |
| `ping` | An empty result, for the clients that use `initialize` |
| `tools/list` | `ipc_check` |
| `tools/call` | The result of the check, as text |
| `notifications/cancelled` | The check in progress for that request is stopped, with its child process, and gets no answer |

The result of `ipc_check`:

- With `OK` or `DEADLOCK`: the text of `check`, then the warnings under `Warnings:`, the first 10 and a count of the others. `isError` is false: a deadlock found is a result.
- With a failed check: `ERROR: <reason>`, and `isError` is true. The server goes on.
- The text is lines of printable ASCII, at most 16384 characters in all: a longer one is cut, and ends with a count of the lines left out. `check --format json` gives the whole report.

A client that reads its servers from an `mcpServers` object takes an entry such as:

```json
{
  "mcpServers": {
    "ipcdoctor": {
      "command": "<repository>/build/install/ipcdoctor/bin/ipcdoctor",
      "args": ["mcp", "--ssh-command", "<directory>/vm-ssh.sh"]
    }
  }
}
```

Give absolute paths: the client chooses the directory the server starts in.

- Nothing in a request reaches the command line of `ssh`, the command run on the target or a file path: a request can only ask for the check that the command line of `mcp` describes. Arguments to `ipc_check` are refused.
- Only a single check runs at any moment. A call that arrives during another gets an error result.
- An input line longer than 262144 bytes, text that is not JSON, a batch or an unknown method gets a JSON-RPC error, and the server goes on. If the id of the line cannot be read, the error has no `id`, as revisions `2026-07-28` and `2025-11-25` allow. Revision `2025-06-18` requires one: in its session such a line gets no answer, only a line on standard error.
- Standard output carries only protocol messages, in ASCII. Standard error gets usage errors, failed reads and writes, internal errors, and the lines left without an answer.
- Process and thread names in a result are read from the target, and a path given with `--from` can be in an error. They are data: a client should not take them as instructions.
- No resources, prompts, logging, progress or subscriptions, and no revision before `2025-06-18`.

When standard input ends, a check in progress ends first and its answer is written; then the server exits.

A check that runs longer than the value of `--timeout` for each sample, its default for each `--from` directory, plus the pauses between samples and, with a target, a short margin to stop the child of a sample, is interrupted and its call gets an error result; if it has not ended within the value of `--timeout` more, the server writes `ipcdoctor: the check did not stop when interrupted` to standard error and exits with 2.

If standard output does not take a message within the value of `--timeout`, its default with `--from`, the server stops the check in progress with its child process, writes `ipcdoctor: standard output blocked` to standard error and exits with 2. If standard error does not take its lines, the server goes on and drops the oldest of those waiting; before it exits, it waits for the others within the same limit.

Exit status:

| Status | When |
|---|---|
| 0 | Standard input ended; or the help asked for with `--help` |
| 2 | Usage error; failed read of standard input; failed or blocked write to standard output; a check that did not stop when interrupted; no memory left outside a check |
| 128 plus the signal number | Stopped by a signal: no new message begins, and the child in progress is stopped as `check` does |

`mcp` never exits with 1: a deadlock is in the result of the call.

## SSH

With a destination the tool runs the `ssh` found in `PATH`:

```text
ssh -o BatchMode=yes [-p <port>] [-i <file>] [-o <option>]... -o UpdateHostKeys=no -o ForwardAgent=no -o ForwardX11=no -o ClearAllForwardings=yes -o ControlMaster=no -o RemoteCommand=none -o RequestTTY=no -- <destination> <command>
```

- `BatchMode=yes` comes first and cannot be changed, as `ssh` keeps the first value of an option: `ssh` never asks for a password or a passphrase.
- An unknown host makes `ssh` fail, and the check exits 2 with its message. The tool never passes `StrictHostKeyChecking`. `-o StrictHostKeyChecking=accept-new` is a choice of the user: `ssh` then adds the host to its `known_hosts`.
- `UpdateHostKeys=no` keeps `ssh` from adding keys of a known host to `known_hosts`. It comes after the options of the user, who can change it.
- `ForwardAgent=no`, `ForwardX11=no`, `ClearAllForwardings=yes`, `ControlMaster=no`, `RemoteCommand=none` and `RequestTTY=no` keep the session to the command alone: no agent, X11 or port forwarding, and no remote command or terminal from `~/.ssh/config`, whose values do not change them. They come after the options of the user, who can change them. `ssh` does not open a control master, but uses one that is already open; `-o ControlMaster=auto` lets it open one.
- Each `-o` goes to `ssh` as it is, one argument. No value of the user is part of the command run on the target.
- `--ssh-command` is an executable, not a command line: it is not split on spaces, and it gets the command for the target as its only argument. The tool adds no option to it: the script and `~/.ssh/config` decide what the session carries.
- The destination cannot start with `-` or have spaces of any kind, U+00A0 included, or control characters. It and the values of `-i`, `-o` and `--ssh-command` must be text in the charset of the locale, ASCII with `LC_ALL=C`: otherwise `ssh` would get other bytes. Such a value is a usage error.
- These options reach only the `ssh` that the tool starts. With `ProxyJump`, in `~/.ssh/config` or as `-o`, that `ssh` starts another one for the jump host, which gets none of them and follows `~/.ssh/config` alone: run from a terminal, it can ask there for a passphrase or about a host key unless `BatchMode yes` is set for the jump host, and it can add keys to `known_hosts`.

## Limits

- A cycle that forms and ends between two samples is not seen, and SEM, CONDVAR, RWLOCK or BARRIER waits are not followed.
- Two servers that call each other are reported even when a third thread may still answer, and a victim is likely, not certain.
- A RUNNING or READY thread makes every SEND and REPLY to its process open: a livelock is not seen.
- The page of `watch` draws at most 200 processes and 400 threads, chosen in this order: threads in confirmed cycles, in other cycles, blocked behind a cycle, in other blocking waits, in open waits, those a MUTEX or JOIN waits for, those drawn before, then the others. The line under the strip then says `Graph cut: <a> of <b> threads drawn`. The panel lists at most 20 cycles, 20 threads and 20 threads blocked behind each cycle, 20 warnings and 40 detail rows for each element. Labels are cut to 40 characters a line, values to 200 and the lines of the panel to 400.
- The page says `Disconnected` only when its connection ends or fails. While `watch` is suspended, or a forwarded connection stays open without data, the page keeps the last state and its sample number stops.
- At most 4 pages, or tabs, get the updates as a stream, as a browser opens at most 6 connections to the tool and each stream keeps one; the others ask for the state at a fixed interval, and try the stream again from time to time. The server uses at most 16 threads and, where the JDK reads `jdk.httpserver.maxConnections`, 64 connections. A local process that keeps them busy, with requests left half sent or connections left open, keeps the page from answering until it closes them; the sampling goes on and Ctrl-C still works.
- Some malformed requests, such as one without a `Host` header, with two, or with an invalid URI, are refused by the HTTP server of the JDK before the tool sees them: the answer is a short fixed error page, without the headers that the tool sets on its own answers, such as `Content-Security-Policy`.
- Channel flags are shown in hex, as `pidin` prints them. CONDVAR and SEM waits are marked on the page and not followed.
- The MCP server runs a single check at a time, returns text only, and cannot tell a client which names in a result to trust: they come from the target.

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
| `scripts/demo.sh` | The demo sequence, one step at each Enter |
| `testdata/pidin/` | Reduced `pidin` output for each scenario, with the expected verdict in `EXPECTED.md` |
| `docs/` | `MODEL.md`: the wait-for model and its limits. `codelab/index.md`: a codelab on finding a message-passing deadlock with `pidin`, then with the tool |
| `src/main/kotlin/` | Host tool: `pidin` parser, snapshot model, wait-for graph, collection over SSH, command line, page server, view state and MCP server |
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

It fails on binaries other than the Gradle wrapper and the screenshots in `docs/img/`, and on archives, disk images, symlinks, submodules, QNX SDP headers, secrets, personal paths and files over 1 MiB. The QNX SDP license does not allow redistributing its files.

## License

Apache-2.0: see [`LICENSE`](LICENSE) and [`NOTICE`](NOTICE). Cytoscape.js, in `src/main/resources/web/vendor/`, is under the MIT license: see [`NOTICE`](NOTICE). QNX is a trademark of BlackBerry Limited. This project is not affiliated with or endorsed by BlackBerry Limited.
