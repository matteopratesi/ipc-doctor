# Wait-for model

How `ipcdoctor check` decides that threads on a QNX OS 8.0 target are in a deadlock, and where it can be wrong. A missing or incomplete value makes a wait open: the tool can miss a deadlock, but it does not report one from data it could not read.

## 1. What is read

A sample is the output of three commands on the target:

| Command | Used for |
|---|---|
| `pidin -v -F "%a %b %N %h %J %60B"` | The waits: each thread with its state and Blocked value |
| `pidin channels` | The queues of each channel |
| `pidin fds` | The connections of each process to a server channel |

`check --from <dir>` reads the same outputs from a capture directory: `threads-v.txt`, or `threads.txt` without `-v`, then `channels.txt` and `fds.txt`.

A sample is not atomic. The three commands run one after the other, and each one reads the processes one at a time, so a thread can change state while the sample is taken. Cycles are confirmed over several samples for this reason (section 5).

Only the thread list makes edges. Channels and connections only tell which channel a SEND goes to (section 3), and fill the explanation.

## 2. Waits that are followed

| State | The thread waits for |
|---|---|
| SEND | A thread of the server process to receive its message |
| REPLY | A thread of the server process to reply |
| MUTEX | The thread that owns the mutex |
| JOIN | A thread of its own process to end |

These are the blocking waits. A thread in RUNNING or READY is runnable. Every other state, such as RECEIVE, NANOSLEEP, CONDVAR, SEM, INTR, STOPPED, or a state the tool does not know, is not followed: the thread counts as able to go on.

The `pidin` that takes the sample is left out: a process named `pidin` whose threads are all out of the blocking waits or in REPLY on the process manager, pid 1. Its waits are not reported. As the target of another wait it is a process like any other.

## 3. Who can end a wait

For a thread `t` in a blocking wait the first rule that applies gives either a reason why the wait is open, or `R(t)`, the threads that can end it.

| # | Case | Result |
|---|---|---|
| 1 | The Blocked value could not be read, or it does not match the state | open: `target-unknown` |
| 2 | MUTEX, and the owner could not be read | open: `owner-unknown` |
| 3 | A line of the thread list was left out with the pid of the process waited on, or before its pid was read: the process of the owner for MUTEX, that of `t` for JOIN, the server `P` for SEND and REPLY | open: `process-partial` |
| 4 | MUTEX, and the owner is not in the thread list | open: `owner-missing` |
| 5 | MUTEX | `R` is the owner. If the owner is `t`, `t` is a cycle of its own |
| 6 | JOIN, and the joined thread is not in the thread list | open: `thread-missing` |
| 7 | JOIN | `R` is the joined thread |
| 8 | SEND or REPLY to process `P`, and `P` is not in the thread list, or has no thread there | open: `process-missing` |
| 9 | A thread of `P` is RUNNING or READY | open: `server-runnable` |
| 10 | SEND, and a thread of `P` is in RECEIVE on the channel | open: `receiver-ready` |
| 11 | Threads of `P` other than `t` are in a blocking wait | `R` is those threads |
| 12 | SEND to its own process, which has no other thread | `t` is a cycle of its own |
| 13 | Otherwise | open: `no-blocked-server-thread` |

- Rule 3: the line left out, a repeated thread included, could be a thread that is not blocked. No cycle goes through such a process. A line left out before its pid was read could be of any process in the thread list: that sample has no cycle.
- Rule 11: `pidin` does not say which thread of the server has the request. If one of them is not blocked, the wait can end.
- Rule 13 with REPLY: a deferred reply, or a server at work, as config-srv in `slow-chain`.
- Rule 13 with SEND: no thread receives, but no thread of the server is blocked. Not a deadlock for the model. The report adds a warning: `<client> <pid> thread <tid>: SEND on <server> <pid>, channel <chid>: no thread receives on it`, the channel only if known.
- A thread in RECEIVE waits for a new message. For the model it can end a SEND, not a REPLY: a deferred reply is a limit (section 7).
- A wait with `R` is open, as `resolver-live`, if a thread of `R` is not blocked (section 4).

The channel of a SEND, for rule 10:

1. With `-v` the Blocked value gives it.
2. Otherwise the channels of `P` with a message in `SendQ`, if `pidin channels` was read and none of its lines was left out. With none, the channel is not known.
3. If `pidin fds` was read, none of its lines was left out, and the process of `t` is connected to channels of `P`, each with a known chid, only those channels are kept, unless none is left.
4. A thread of `P` in RECEIVE is on the channel if the channel is not known, if the channel of the thread is not known, or if it is among those kept.

The channel of a REPLY comes the same way from `ReplyQ`. It is only shown in the output, and only when one channel is left.

## 4. Blocked threads, cycles, victims

- The blocked threads are the largest set `D` of threads whose `R` is all in `D`. The tool starts from the threads with `R` and removes each one with a thread of `R` outside `D`, until nothing changes.
- With an edge from `t` to each thread of `R(t)`, a cycle is a strongly connected component of `D` with more than one thread, or a single thread with `t` in `R(t)`. If `D` is not empty, it has a cycle.
- The victims are the threads of `D` outside the cycles, shown under "Blocked behind it". Each one is shown under one cycle: the nearest one along the edges, or on a tie the first one in order.
- Order: threads by pid and tid, cycles by their first thread. The same input gives the same output.
- `waits` in the report has each blocking wait of the last sample, by pid and tid, without the `pidin` of the sample. A wait without `open` is in a cycle or behind one.

The work grows linearly with the number of threads. A SEND or a REPLY points to the server process, which knows its blocked threads, and no step recurses on the input.

## 5. Confirmation over samples

- A blocked thread has a key: pid, tid, state and target. The target is the server pid for SEND and REPLY, the mutex address and owner for MUTEX, the tid for JOIN.
- For each key blocked in the last sample, the tool counts the consecutive samples in which it was blocked. For a cycle, `confirmedInSamples` is the lowest count among its threads. Victims do not count.
- `confirmAfter` is the number of samples: `--samples`, default 2, or the number of `--from` directories. A cycle is confirmed if `confirmedInSamples` reaches `confirmAfter`, that is if each of its threads was blocked on the same wait in every sample.
- The verdict is DEADLOCK with at least one confirmed cycle, OK otherwise. The other cycles of the last sample are in `unconfirmed`, and the text asks to run the check again.
- A cycle none of whose threads is in a cycle of the next sample gives the warning `sample <n>: a cycle was not seen again: ...`. Here a thread is its pid and tid, whatever it waits for.
- A process that exits, or starts again with another pid, has new keys: a cycle through it is not confirmed.

## 6. The five scenarios

The scenarios of [`demo/README.md`](../demo/README.md), from the captures in `testdata/pidin/`. Build the tool first with `./gw installDist`.

### ok-idle

audio-srv and config-srv wait in RECEIVE: no blocking wait.

```console
$ build/install/ipcdoctor/bin/ipcdoctor check --from testdata/pidin/ok-idle
OK: no deadlock in 1 sample
Blocking waits: none
```

### slow-chain

demo-client waits for a reply from audio-srv. audio-srv thread 2 waits for a reply from config-srv, which is in NANOSLEEP before it answers: rule 13. audio-srv thread 1 is in RECEIVE. demo-client can be answered by audio-srv thread 2, which is not blocked. Exit status 0.

```console
$ build/install/ipcdoctor/bin/ipcdoctor check --from testdata/pidin/slow-chain
OK: no deadlock in 1 sample
Blocking waits: 2, all open:
  audio-srv 6000662 thread 2 "rx-1": REPLY on config-srv 6017047, channel 1 (SendQ 0, ReceiveQ 0, ReplyQ 1): open, no thread of config-srv is in SEND, REPLY, MUTEX or JOIN
  demo-client 6033432 thread 1 "main": REPLY on audio-srv 6000662, channel 1 (SendQ 0, ReceiveQ 1, ReplyQ 1): open, a thread it waits for is not blocked
```

### msg-deadlock

The only thread of audio-srv waits for a reply from config-srv. The only thread of config-srv sends to audio-srv, where no thread can receive. demo-client waits for audio-srv. Exit status 1.

```console
$ build/install/ipcdoctor/bin/ipcdoctor check --from testdata/pidin/msg-deadlock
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

### mutex-deadlock

Each of two threads of mutex-demo owns the mutex that the other one waits for. Thread 1 waits in JOIN for thread 2. Exit status 1.

```console
$ build/install/ipcdoctor/bin/ipcdoctor check --from testdata/pidin/mutex-deadlock
DEADLOCK: 1 cycle

Cycle 1, in 1 sample:
  mutex-demo 7000086 thread 2 "worker-ab": MUTEX on mutex 0x560d0cb010 held by thread 3 "0123456789abcdefghij"
  mutex-demo 7000086 thread 3 "0123456789abcdefghij": MUTEX on mutex 0x560d0cb008 held by thread 2 "worker-ab"
Blocked behind it:
  mutex-demo 7000086 thread 1 "main": JOIN on thread 2 "worker-ab"
Why:
  mutex-demo thread 2 waits for mutex 0x560d0cb010, held by thread 3 (MUTEX).
  mutex-demo thread 3 waits for mutex 0x560d0cb008, held by thread 2 (MUTEX).
  These threads stay blocked until the process is stopped.
```

### mixed-deadlock

audio-srv thread 3 holds the mutex and waits for a reply from config-srv. config-srv waits for a reply from audio-srv, whose thread 1 got its message and waits for the mutex. audio-srv thread 2 is in RECEIVE: it could take a new message, and for the model it cannot send the reply that config-srv waits for. The model does not follow it, so the last line points to the limits. demo-client waits for audio-srv. Exit status 1.

```console
$ build/install/ipcdoctor/bin/ipcdoctor check --from testdata/pidin/mixed-deadlock
DEADLOCK: 1 cycle

Cycle 1, in 1 sample:
  audio-srv 7450646 thread 1 "rx-0": MUTEX on mutex 0x330b4be008 held by thread 3 "rx-2"
  audio-srv 7450646 thread 3 "rx-2": REPLY on config-srv 7467031, channel 1 (SendQ 0, ReceiveQ 0, ReplyQ 1)
  config-srv 7467031 thread 1 "rx-0": REPLY on audio-srv 7450646, channel 1 (SendQ 0, ReceiveQ 1, ReplyQ 2)
Blocked behind it:
  demo-client 7483416 thread 1 "main": REPLY on audio-srv 7450646, channel 1 (SendQ 0, ReceiveQ 1, ReplyQ 2)
Why:
  audio-srv thread 1 waits for mutex 0x330b4be008, held by thread 3 (REPLY).
  audio-srv thread 3 waits for a reply from config-srv. Threads of config-srv in SEND, REPLY, MUTEX or JOIN: thread 1 (REPLY).
  config-srv thread 1 waits for a reply from audio-srv. Threads of audio-srv in SEND, REPLY, MUTEX or JOIN: thread 1 (MUTEX), thread 3 (REPLY). Threads of audio-srv in other states: thread 2 (RECEIVE).
  Threads in other states are not followed and may still end a wait: see the limits in docs/MODEL.md.
```

## 7. Limits

- `pidin` is not atomic: the three commands, and the processes within each command, are read at different moments. Cycles are confirmed over samples for this reason. A cycle that forms and ends between two samples is not seen.
- SEM, CONDVAR, RWLOCK, BARRIER and the like are not followed: a deadlock that goes through them is not found.
- Rule 11: if two servers call each other and each one has a thread blocked on the other, the model reports a cycle even when a third thread is still working on one of the requests, in NANOSLEEP or CONDVAR. Such a call breaks the send hierarchy and may still end by itself. The same holds for two deferred replies that wait for each other. Two tests of the analysis assert both results. The text names the threads of the server out of the blocking waits, and its last line then points here.
- A victim is likely, not certain: its request could be in the hands of a thread that is not blocked.
- A RUNNING or READY thread makes every SEND and REPLY to its process open, not a MUTEX or a JOIN: a cycle whose threads keep running, a livelock, is not seen.
- Without `-v`, that is only with saved captures, the channel of a SEND comes from the queues of the server.
- `pidin -v` cuts SEND and REPLY values to the Blocked column. A value that fills the column may be cut, and its wait stays open with a warning. With the width of section 8 this takes a process name of 42 characters or more next to an 8-digit pid, with the connections of the demos. In a capture saved with the default width, a REPLY on `config-srv` with an 8-digit pid already fills it.
- If `pidin` stays blocked on a server in a deadlock, `timeout` on the target may not stop it: the process stays until the server exits. `pidin` did not block in the captures of the demos.
- A process that reads the command line of the remote shell can forge the marker lines. It can also forge its own state: the tool diagnoses the target, it does not defend against it.
- Started with standard input closed, as with `<&-`, `ipcdoctor mcp` reads a file of the JVM, which the JVM opened on descriptor 0: standard output gets one JSON-RPC error after another until the end of that file, then the server exits with 0. A client starts the server on a pipe.

## 8. Collection

For each sample of a live check, one command runs on the target, through `ssh` or the executable of `--ssh-command`:

```text
m=IPCD-<nonce>; echo "$m B threads" || exit 1; timeout <r> pidin -v -F "%a %b %N %h %J %60B"; r=$?; echo; echo "$m E threads $r" || exit 1; echo "$m B channels" || exit 1; timeout <r> pidin channels; r=$?; echo; echo "$m E channels $r" || exit 1; echo "$m B fds" || exit 1; timeout <r> pidin fds; r=$?; echo; echo "$m E fds $r" || exit 1; echo "$m DONE"
```

- `<nonce>`: 32 hex digits from a secure random source, new for each sample. A marker is a whole line with the nonce of the sample, in this order. Any other line that starts with that nonce fails the sample.
- `<r>`: a quarter of the value of `--timeout`, rounded down, and at least 1. The three limits together stay under the limit of the sample on the host, so a `pidin` that hangs is stopped on the target first.
- With `--no-fds` the `pidin fds` part is left out.
- `%60B`: Blocked is 28 characters wide by default, and `pidin -v` cuts SEND and REPLY values to it: with an 8-digit pid a REPLY on `config-srv` in the demos fills it, and a value that fills the column may be cut. At 60 the same value fits with a process name of up to 41 characters. Up to 80 `pidin` pads every line to the header, one character more after a 9-digit pid, but a MUTEX line of `-v`, which it writes whole: a shorter line lost its end. A MUTEX value of `-v` ends with its count: without it, it may have lost its end. From 88 the header stops at 155 characters, shorter than a line with a long value.
- Only constants, the nonce and `<r>` make the command: no value given by the user is part of it. A destination, `-p`, `-i` and `-o` are arguments of `ssh` of their own.
- The empty `echo` keeps a last line without a line end apart from the marker. `|| exit 1`: once the session is gone the `echo` fails, and the remote shell starts no other `pidin`.
- The sample also sees the session that runs it. On the target of the demos, the `sshd-session` thread that carries the output of `pidin` is often in REPLY on `io-sock` or on `pipe`, an open wait. `pidin -v` may also show it in REPLY without a value: that wait stays open, its target unknown, with a warning that quotes the row instead of the empty value. That quote is cut to 80 bytes, with `?` for each byte outside printable ASCII.

| Status of a `pidin` | Section |
|---|---|
| 0 | Its output |
| 124 | Timed out on the target |
| 127 | `timeout` or `pidin` not found |
| Any other | Failed |
| No end marker | Incomplete |

If the thread list timed out, failed or is incomplete, the sample fails. A failed `pidin channels` or `pidin fds` only leaves a warning: the rules of section 3 then work without it.

Limits on the host, for each sample:

- `--timeout <n>`: seconds allowed for one sample, from the start of the command to its end. Default 30. Then the child and the descendants it still has get SIGTERM, then SIGKILL. A process left in the background by the child, or by a descendant, that already exited is not stopped: a `--ssh-command` script must end with `exec ssh ...`, as the one in the README.
- Standard output: at most 8388608 bytes, the limit of a capture file. Past it the sample fails.
- Standard error: the first 8192 bytes are kept. With an exit status other than 0 its last two non-empty lines are part of the error: ssh writes the cause at the end, after its warnings, and an invalid option in its configuration takes two lines, the option and then `terminating`. Otherwise its first five non-empty lines are warnings, as `target: <line>`.
- Standard input of the child is closed, and the tool starts it without a shell.

What stays on the target: nothing is installed or written there. Each `pidin` runs under `timeout`. If the host stops the session, on Ctrl-C or at the end of `--timeout`, a `pidin` that is running ends at its own `timeout` on the target, unless it is blocked as in section 7.
