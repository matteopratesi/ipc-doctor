# Find a message-passing deadlock on QNX OS 8.0

```text
Level: intermediate. You know C and a Unix shell. No QNX experience needed.
Target: QNX OS 8.0, x86_64, a QEMU image built with mkqnximage.
Host: Linux x86_64 with QNX SDP 8.0 and a JDK 21 or later.
```

A client calls a server and gets no answer. Nothing crashes and nothing is written to the logs. The first place to look is the thread states that `pidin` prints. In this codelab you build two small servers that block each other, find the cycle by hand, then get the same answer from IPC Doctor.

## 1. Overview

On QNX OS 8.0, drivers, file systems and services are separate processes that talk through synchronous messages: a client stays blocked until the server replies. When a server sends to a process that waits for its reply, and no other thread there can receive, each waits for the other, and the rest of the system keeps running.

You will learn to:

- read the STATE and Blocked columns of `pidin` for SEND, REPLY and RECEIVE;
- follow the waits from a blocked client to the cause, thread by thread;
- tell a deadlock from a slow server with `pidin` alone;
- start a message-passing deadlock on a QEMU target and stop it;
- get the same verdict from `ipcdoctor check`, with an exit status, and watch it live with `ipcdoctor watch`;
- name the design rule that prevents it.

Steps 4 to 8 use only the scripts of the repository and `pidin`. IPC Doctor, the host tool, comes in step 9.

You need:

- A QNX OS 8.0 x86_64 target that you can reach over SSH as root. This codelab was run on a QEMU image built with `mkqnximage --type=qemu --arch=x86_64 --ssh-ident=<public key>`: see [`mkqnximage`](https://www.qnx.com/developers/docs/8.0/com.qnx.doc.neutrino.utilities/topic/m/mkqnximage.html) and [Using the command line to develop your program](https://www.qnx.com/developers/docs/8.0/com.qnx.doc.qnxsdp.quickstart/topic/your_program.html).
- QNX SDP 8.0 on a Linux x86_64 host, for `qcc`: see [installing the SDP](https://www.qnx.com/developers/docs/8.0/com.qnx.doc.qnxsdp.quickstart/topic/install_host.html). A free non-commercial license comes through [QNX Everywhere](https://qnx.software/en/developers/get-started/qnx-everywhere), and [this codelab](https://qnx.github.io/codelabs/get-non-commercial-qnx-license/index.html) shows how to get it.
- A JDK 21 or later on the host, to build IPC Doctor.

> No target? The output of the commands is on the page, from one run on a QEMU target. The captures in [`testdata/pidin/`](../../testdata/pidin/) come from the same scenarios, and `ipcdoctor check --from testdata/pidin/msg-deadlock` needs only the JDK: see [Try it without a QNX target](../../README.md#try-it-without-a-qnx-target).

## 2. Set up the host and the target

Clone the repository:

```bash
git clone https://github.com/matteopratesi/ipc-doctor.git
cd ipc-doctor
```

The scripts reach the target through `IPCD_SSH`, an executable that runs its only argument as a shell command on the target. Create it with your target in place of `root@qnx-target`, and add `-p` or `-i` if needed:

```bash
cat > ~/qnx-ssh <<'EOF'
#!/bin/sh
exec ssh -o BatchMode=yes -o LogLevel=ERROR root@qnx-target "$1"
EOF
chmod +x ~/qnx-ssh
export IPCD_SSH=$HOME/qnx-ssh
```

`BatchMode=yes` makes `ssh` fail instead of asking for a password, so the target must accept your key. Check the connection:

```bash
"$IPCD_SSH" 'uname -sr'
```

```text
QNX 8.0.0
```

In the rest of the page:

- Commands run on the host, in the repository directory, in a shell where `IPCD_SSH` is exported.
- A block of commands that starts with `# on the target` runs in a shell on the target: in an SSH session, or one line at a time from the host as `"$IPCD_SSH" '<command>'`.
- The block after a block of commands is their output. A `...` line stands for lines left out.

## 3. Build and deploy

Build the demo programs, copy them to the target and build the host tool:

```bash
./scripts/build-demo.sh
./scripts/deploy-demo.sh
./gw installDist
```

`build-demo.sh` builds the programs with `qcc` into `demo/build/x86_64/`, with the SDP environment from `~/qnx800/qnxsdp-env.sh`. If the SDP is installed elsewhere, set the environment variable `QNX_ENV` to the path of its `qnxsdp-env.sh`. `deploy-demo.sh` copies them to `/tmp/ipcd` on the target, checks each copy and prints a line for each:

```text
deployed /tmp/ipcd/audio-srv
deployed /tmp/ipcd/config-srv
deployed /tmp/ipcd/demo-client
deployed /tmp/ipcd/mutex-demo
```

`./gw installDist` builds IPC Doctor into `build/install/ipcdoctor/`. The first build downloads Gradle and the dependencies. Check that the tool runs, on a capture of an idle target saved in the repository:

```bash
build/install/ipcdoctor/bin/ipcdoctor check --from testdata/pidin/ok-idle; echo "exit=$?"
```

```text
OK: no deadlock in 1 sample
Blocking waits: none
exit=0
```

## 4. Message passing in one page

Three kernel calls do the work:

- [`MsgSend()`](https://www.qnx.com/developers/docs/8.0/com.qnx.doc.neutrino.lib_ref/topic/m/msgsend.html): a client thread sends a message to a server channel and blocks until the reply.
- [`MsgReceive()`](https://www.qnx.com/developers/docs/8.0/com.qnx.doc.neutrino.lib_ref/topic/m/msgreceive.html): a server thread blocks on its channel until a message comes.
- [`MsgReply()`](https://www.qnx.com/developers/docs/8.0/com.qnx.doc.neutrino.lib_ref/topic/m/msgreply.html): the server answers a message it received, and the client goes on.

`MsgReply()` does not block. A thread blocked in the other two calls is in one of three states:

| State | Thread | Waits for |
|---|---|---|
| SEND | Client | A server thread to receive its message |
| REPLY | Client | The server to reply |
| RECEIVE | Server | A message on its channel |

A client in `MsgSend()` can wait twice: in SEND until a server thread receives the message, then in REPLY until the server replies. If a server thread is already in RECEIVE, the message goes to it at once and the client goes straight to REPLY.

```text
client thread                          server thread
                                       MsgReceive(): RECEIVE
MsgSend() --------- message ---------> MsgReceive() returns
  REPLY                                works on the message
MsgSend() returns <------ reply ------ MsgReply()
```

The other states are in [Synchronous message passing](https://www.qnx.com/developers/docs/8.0/com.qnx.doc.neutrino.sys_arch/topic/ipc_Sync_messaging.html) and [Thread lifecycle](https://www.qnx.com/developers/docs/8.0/com.qnx.doc.neutrino.sys_arch/topic/kernel_Life_Cycle.html).

The demo programs use these calls. `demo-client` sends in `play()`, in [`demo/demo-client.c`](../../demo/demo-client.c):

```c
static int play(int coid, bool hires)
...
    if (MsgSend(coid, &msg, sizeof msg, &rep, sizeof rep) == -1) {
```

`audio-srv` receives in `rx_loop()`, in [`demo/audio-srv.c`](../../demo/audio-srv.c):

```c
static void *rx_loop(void *arg)
...
        rcvid_t rcvid = MsgReceive(chid, &msg, sizeof msg, &info);
```

Both servers reply in `ipcd_reply()`, in [`demo/ipcd_common.h`](../../demo/ipcd_common.h):

```c
static inline void ipcd_reply(rcvid_t rcvid, int err, const struct ipcd_reply *rep)
{
    int rc = err != 0 ? MsgError(rcvid, err) : MsgReply(rcvid, EOK, rep, sizeof *rep);
```

A server creates its channel and registers a name with [`name_attach()`](https://www.qnx.com/developers/docs/8.0/com.qnx.doc.neutrino.lib_ref/topic/n/name_attach.html), and a client connects to the name with [`name_open()`](https://www.qnx.com/developers/docs/8.0/com.qnx.doc.neutrino.lib_ref/topic/n/name_open.html). audio-srv registers `ipcd-audio` and answers a play request with the rate it asks config-srv for. config-srv registers `ipcd-config`.

Start the two servers. `scenario.sh` stops the demo programs of an earlier scenario, starts those of this one in the background on the target, waits for the thread states it expects and prints the demo threads:

```bash
./scripts/scenario.sh ok-idle
```

```text
     pid tid name               thread name          STATE          Blocked
 1781782   1 audio-srv          rx-0                 RECEIVE        1
 1806359   1 config-srv         rx-0                 RECEIVE        1
```

Each server has one thread, `rx-0`, in RECEIVE on channel 1: it is free. On the target, list the registered names:

```sh
# on the target
ls /dev/name/local
```

```text
ipcd-audio
ipcd-config
```

Then send a request:

```sh
# on the target
/tmp/ipcd/demo-client play
```

It prints `play ok:` and the rate. The request went to audio-srv, audio-srv asked config-srv, and both replied.

## 5. A request that never returns

Now start the case of this codelab. config-srv starts with `--mode buggy`: before it answers a hi-res request, it asks audio-srv for its capabilities. demo-client sends `play-hires`.

```bash
./scripts/scenario.sh msg-deadlock
```

```text
     pid tid name               thread name          STATE          Blocked
 2318358   1 audio-srv          rx-0                 REPLY          2342935
 2342935   1 config-srv         rx-0                 SEND           2318358
 2367512   1 demo-client        main                 REPLY          2318358
```

Your pids will differ. The script printed the demo threads, and with them the answer: from step 6 on, look at the target as if nobody told you which processes are involved.

From the outside nothing shows. No process exits, and the logs that the script keeps on the target only say that the servers started:

```sh
# on the target
cat /tmp/ipcd/audio-srv.log /tmp/ipcd/config-srv.log /tmp/ipcd/demo-client.log
```

```text
audio-srv: ready: pid 2318358, chid 1, threads 1
config-srv: ready: pid 2342935, chid 1, mode buggy
```

`demo-client.log` is empty: demo-client is still in `MsgSend()`.

## 6. Look at the threads with `pidin`

Run [`pidin`](https://www.qnx.com/developers/docs/8.0/com.qnx.doc.neutrino.utilities/topic/p/pidin.html) with no options on the target:

```sh
# on the target
pidin
```

```text
     pid tid name                         prio STATE          Blocked
       1   1 /proc/boot/procnto-smp-instr   0f READY
       1   2 /proc/boot/procnto-smp-instr   0f RUNNING
...
   49157   1 proc/boot/devc-ser8250        10r RECEIVE        1
   49157   2 proc/boot/devc-ser8250       254i INTR
   49157   3 proc/boot/devc-ser8250       254i INTR
   57351   1 proc/boot/ksh                 10r REPLY          49157
...
 2318358   1 tmp/ipcd/audio-srv            10r REPLY          2342935
 2342935   1 tmp/ipcd/config-srv           10r SEND           2318358
 2367512   1 tmp/ipcd/demo-client          10r REPLY          2318358
...
 2547733   1 proc/boot/pidin               10r REPLY          1
```

There is one line for each thread, with the path of its program and its priority. Two columns matter here: STATE, the state of the thread, and Blocked, what it waits for. Blocked is the pid of the server for SEND and REPLY, the channel id for RECEIVE.

The full list is long. Ask only for the columns you need with `-F`, and keep the header and the threads that wait for another process:

```sh
# on the target
pidin -F "%a %b %N %h %J %B" | grep -E "STATE|SEND|REPLY"
```

```text
     pid tid name               thread name          STATE          Blocked
   57351   1 ksh                1                    REPLY          49157
 2318358   1 audio-srv          rx-0                 REPLY          2342935
 2342935   1 config-srv         rx-0                 SEND           2318358
 2367512   1 demo-client        main                 REPLY          2318358
 2584597   1 pidin              1                    REPLY          1
...
```

`%a` is the pid, `%b` the tid, `%N` the process name without its path, `%h` the thread name, `%J` the state and `%B` the Blocked value; the page of `pidin` lists the others. The line left out is `grep` itself, in REPLY on the `pipe` server while it waits for its input.

## 7. Follow the waits

Start from the thread that does not return, and follow Blocked:

1. demo-client, thread `main`, is in REPLY. Blocked is the pid of audio-srv. audio-srv received the request and has not replied.
2. audio-srv, thread `rx-0`, is in REPLY. Blocked is the pid of config-srv. audio-srv cannot reply to demo-client before config-srv replies to it.
3. config-srv, thread `rx-0`, is in SEND. Blocked is the pid of audio-srv. config-srv sent a message that audio-srv has not received.
4. audio-srv is the process of point 2: the cycle is closed.

```text
demo-client --REPLY--> audio-srv --REPLY--> config-srv
                           ^                    |
                           +--------SEND--------+
```

Only a thread of audio-srv in RECEIVE could take the message of config-srv. List all the threads of the two servers:

```sh
# on the target
pidin -F "%a %b %N %h %J %B" | grep -E "STATE|audio-srv|config-srv"
```

```text
     pid tid name               thread name          STATE          Blocked
 2318358   1 audio-srv          rx-0                 REPLY          2342935
 2342935   1 config-srv         rx-0                 SEND           2318358
```

Each server has a single thread, and it waits for the other server: neither can take the step that frees the other. To look at one process, give its name or pid to `-p`:

```sh
# on the target
pidin -p config-srv -F "%a %b %N %h %J %B"
```

```text
     pid tid name               thread name          STATE          Blocked
 2342935   1 config-srv         rx-0                 SEND           2318358
```

demo-client is not in the cycle: it waits behind it. Stopping it frees nothing.

The other REPLY rows of step 6 are normal waits. `ksh`, the shell on the serial console, waits for `devc-ser8250`, the serial driver, until there is input. `pidin` waits for pid 1, the process manager. Neither `devc-ser8250` nor the process manager has a row in the filtered list: none of their threads waits for another process, so they can reply. REPLY alone is not a fault, and neither is SEND, a normal step on a busy server. The fault is a wait that no thread can end.

## 8. Deadlock or slow server?

A server that is still working on a request also leaves its clients in REPLY. Three checks tell the two cases apart.

The first is the cycle. In a deadlock each thread of the cycle waits for another one of the same cycle, and none of them runs or sleeps: none can take the step that frees the others. A slow chain ends at a thread that waits for nobody.

The second is the queues of the channels. `pidin channels` prints, for each channel, how many threads wait on it:

```sh
# on the target
pidin channels
```

```text
     pid tid name
...
   49157   1 proc/boot/devc-ser8250
		00000001: flags 0000004a PulseQ 0 SendQ 0 ReceiveQ 1 ReplyQ 1 Type -
...
 2318358   1 tmp/ipcd/audio-srv
		00000001: flags 0000004a PulseQ 0 SendQ 1 ReceiveQ 0 ReplyQ 1 Type -
 2342935   1 tmp/ipcd/config-srv
		00000001: flags 0000004a PulseQ 0 SendQ 0 ReceiveQ 0 ReplyQ 1 Type -
 2367512   1 tmp/ipcd/demo-client
...
```

The channel id is in hex. On the channel of audio-srv, `SendQ 1` is config-srv, waiting to be received; `ReceiveQ 0`: no thread of audio-srv receives; `ReplyQ 1` is demo-client, waiting for a reply. On config-srv, `ReplyQ 1` is audio-srv. The serial driver, for comparison, has `ksh` in `ReplyQ` and a free thread in `ReceiveQ`.

Add `-v` to see more in Blocked. `-v` cuts the value to the column, so widen it with `%60B`:

```sh
# on the target
pidin -v -F "%a %b %N %h %J %60B" | grep -E "STATE|SEND|REPLY"
```

```text
     pid tid name               thread name          STATE          Blocked
   57351   1 ksh                1                    REPLY          devc-ser8250(49157) 0-1-3s
 2318358   1 audio-srv          rx-0                 REPLY          config-srv(2342935) 2s-1-1s
 2342935   1 config-srv         rx-0                 SEND           audio-srv(2318358) 1s-1-1s
 2367512   1 demo-client        main                 REPLY          audio-srv(2318358) 1s-1-2s
...
```

Blocked now names the server, and after its pid gives the connection id of the client, the channel and the connection id on the server side. An `s` after an id marks a side-channel connection, the kind that `name_open()` makes. `ksh` waits on the serial driver through file descriptor 0, which is not one.

The third check is a second look. Run the filter of step 6 again:

```sh
# on the target
pidin -F "%a %b %N %h %J %B" | grep -E "STATE|SEND|REPLY"
```

```text
     pid tid name               thread name          STATE          Blocked
   57351   1 ksh                1                    REPLY          49157
 2318358   1 audio-srv          rx-0                 REPLY          2342935
 2342935   1 config-srv         rx-0                 SEND           2318358
 2367512   1 demo-client        main                 REPLY          2318358
 2838549   1 pidin              1                    REPLY          1
...
```

The demo rows have the same pids and states; only `pidin` is new. This alone proves nothing: a busy server can show the same wait twice. It only rules out a wait that was about to end. The proof is the cycle: the calls of the demo set no timeout, so its threads stay blocked until one of its processes is stopped.

Now compare a chain that is only slow. In `slow-chain`, audio-srv has two threads, and config-srv waits before it answers:

```bash
./scripts/scenario.sh slow-chain
```

```text
     pid tid name               thread name          STATE          Blocked
 3190806   1 audio-srv          rx-0                 RECEIVE        1
 3190806   2 audio-srv          rx-1                 REPLY          3215383
 3215383   1 config-srv         rx-0                 NANOSLEEP
 3239960   1 demo-client        main                 REPLY          3190806
```

As in the deadlock, demo-client waits for audio-srv and audio-srv `rx-1` waits for config-srv. But config-srv is in NANOSLEEP: it waits for nobody, and replies when it wakes up. And audio-srv has `rx-0` free in RECEIVE. Print the demo threads again, until the demo-client row is gone:

```bash
./scripts/scenario.sh status
```

```text
     pid tid name               thread name          STATE          Blocked
 3190806   1 audio-srv          rx-0                 RECEIVE        1
 3190806   2 audio-srv          rx-1                 RECEIVE        1
 3215383   1 config-srv         rx-0                 RECEIVE        1
```

The chain ended by itself, and the three threads of the servers are free again.

## 9. The same answer from `ipcdoctor check`

Start the deadlock again and run `check` from the host. It runs `pidin` on the target through `IPCD_SSH`, takes two samples and follows the waits:

```bash
./scripts/scenario.sh msg-deadlock
build/install/ipcdoctor/bin/ipcdoctor check --ssh-command "$IPCD_SSH"; echo "exit=$?"
```

```text
     pid tid name               thread name          STATE          Blocked
 5857302   1 audio-srv          rx-0                 REPLY          5881879
 5881879   1 config-srv         rx-0                 SEND           5857302
 5906456   1 demo-client        main                 REPLY          5857302
DEADLOCK: 1 cycle

Cycle 1, in 2 consecutive samples:
  audio-srv 5857302 thread 1 "rx-0": REPLY on config-srv 5881879, channel 1 (SendQ 0, ReceiveQ 0, ReplyQ 1)
  config-srv 5881879 thread 1 "rx-0": SEND on audio-srv 5857302, channel 1 (SendQ 1, ReceiveQ 0, ReplyQ 1)
Blocked behind it:
  demo-client 5906456 thread 1 "main": REPLY on audio-srv 5857302, channel 1 (SendQ 1, ReceiveQ 0, ReplyQ 1)
Why:
  audio-srv thread 1 waits for a reply from config-srv. Threads of config-srv in SEND, REPLY, MUTEX or JOIN: thread 1 (SEND).
  config-srv thread 1 sends to audio-srv on channel 1, and no thread of audio-srv is in RECEIVE on it. Threads of audio-srv in SEND, REPLY, MUTEX or JOIN: thread 1 (REPLY).
  These threads stay blocked until one of the processes is stopped.
exit=1
```

The pids are new: the scenario started again. The two lines of the cycle are points 2 and 3 of step 7, `Blocked behind it` is point 1, and `Why` is the reasoning on the single thread of each server.

What the tool adds to the work by hand:

- One command from the host reads threads, channels and connections. Nothing is installed or written on the target.
- A cycle counts only if it is in every sample: the second look of step 8, done each time.
- With incomplete data it does not report a deadlock.
- The exit status is 0 without a deadlock, 1 with one and 2 on an error, for a script or a CI job.

`check` also reads saved output, so you can capture on a target in the field and look later:

```bash
./scripts/capture.sh msg-deadlock
build/install/ipcdoctor/bin/ipcdoctor check --from captures/raw/msg-deadlock; echo "exit=$?"
```

`capture.sh` saves the output of four `pidin` commands in `captures/raw/msg-deadlock/`: the thread lists of steps 6 and 8, without `grep`, then `pidin channels` and `pidin fds`. It prints that path. `check --from` reads the directory as one sample:

```text
...
DEADLOCK: 1 cycle

Cycle 1, in 1 sample:
...
exit=1
```

On the slow chain, run `check` right after the script:

```bash
./scripts/scenario.sh slow-chain
build/install/ipcdoctor/bin/ipcdoctor check --ssh-command "$IPCD_SSH"; echo "exit=$?"
```

```text
     pid tid name               thread name          STATE          Blocked
 6668310   1 audio-srv          rx-0                 RECEIVE        1
 6668310   2 audio-srv          rx-1                 REPLY          6692887
 6692887   1 config-srv         rx-0                 NANOSLEEP
 6717464   1 demo-client        main                 REPLY          6668310
OK: no deadlock in 2 samples
Blocking waits: 3, all open:
  ksh 57351 thread 1 "1": REPLY on devc-ser8250 49157, channel 1 (SendQ 0, ReceiveQ 1, ReplyQ 1): open, no thread of devc-ser8250 is in SEND, REPLY, MUTEX or JOIN
  audio-srv 6668310 thread 2 "rx-1": REPLY on config-srv 6692887, channel 1 (SendQ 0, ReceiveQ 0, ReplyQ 1): open, no thread of config-srv is in SEND, REPLY, MUTEX or JOIN
  demo-client 6717464 thread 1 "main": REPLY on audio-srv 6668310, channel 1 (SendQ 0, ReceiveQ 1, ReplyQ 1): open, a thread it waits for is not blocked
exit=0
```

Every wait is open, with the reason why it can still end; the first is the shell of step 7. If the chain ended before `check` ran, the demo threads are not listed: start the scenario again and run `check` at once.

## 10. Watch it happen

`watch` takes samples until you stop it, and serves a page on 127.0.0.1 with the graph of who waits for whom:

```bash
build/install/ipcdoctor/bin/ipcdoctor watch --ssh-command "$IPCD_SSH"
```

```text
http://127.0.0.1:8787/
```

Open the address in a browser. In another terminal, go to the repository, export `IPCD_SSH` as in step 2, and start `ok-idle`:

```bash
./scripts/scenario.sh ok-idle
```

The strip at the top of the page is green, `OK: no deadlock`. Now keep the page in view and start the deadlock:

```bash
./scripts/scenario.sh msg-deadlock
```

The strip turns amber, `Possible deadlock`, for one sample only, then red, `DEADLOCK`, once the cycle is in two samples in a row. The cycle has thick red arrows, demo-client a thin dashed red one. A click on the title of the cycle, in the panel, selects its threads. Ctrl-C in the first terminal stops `watch`.

## 11. Fix the design

The deadlock comes from one call: config-srv sends to audio-srv while audio-srv waits for config-srv. In `hires_rate()`, in [`demo/config-srv.c`](../../demo/config-srv.c):

```c
static int hires_rate(int *rate)
...
    if (MsgSend(audio_coid, &query, sizeof query, &caps, sizeof caps) == -1)
```

The rule that prevents it is the [send hierarchy](https://www.qnx.com/developers/docs/8.0/com.qnx.doc.neutrino.getting_started/topic/s1_msg_sendhierarchy.html): put the processes on levels and send only downwards. Here demo-client is above audio-srv, and audio-srv above config-srv. The kernel does not enforce the rule. To tell a process above it something, a process uses a call that does not block: a pulse with [`MsgSendPulse()`](https://www.qnx.com/developers/docs/8.0/com.qnx.doc.neutrino.lib_ref/topic/m/msgsendpulse.html), or an event that the upper process gave it, with [`MsgDeliverEvent()`](https://www.qnx.com/developers/docs/8.0/com.qnx.doc.neutrino.lib_ref/topic/m/msgdeliverevent.html).

`--mode fixed`, the default of config-srv, answers hi-res requests from its own data and sends nothing. Start the servers with it and send the hi-res request again:

```bash
./scripts/scenario.sh ok-idle
```

```text
     pid tid name               thread name          STATE          Blocked
 8613910   1 audio-srv          rx-0                 RECEIVE        1
 8638487   1 config-srv         rx-0                 RECEIVE        1
```

```sh
# on the target
/tmp/ipcd/demo-client play-hires
```

It prints `play-hires ok:` and the rate.

## 12. Optional: a mutex in the chain

A cycle can also go through a mutex. In `mixed-deadlock`, audio-srv runs three threads and holds a mutex while it waits for config-srv:

```bash
./scripts/scenario.sh mixed-deadlock
```

```text
     pid tid name               thread name          STATE          Blocked
 9113622   1 audio-srv          rx-0                 MUTEX          (0x1f42a45008) 9113622-03 #0
 9113622   2 audio-srv          rx-1                 RECEIVE        1
 9113622   3 audio-srv          rx-2                 REPLY          9138199
 9138199   1 config-srv         rx-0                 REPLY          9113622
 9162776   1 demo-client        main                 REPLY          9113622
```

audio-srv has a thread in RECEIVE, so it looks free. But config-srv is in REPLY on audio-srv: `rx-0` received its query and waits in MUTEX. A MUTEX row gives the address of the mutex, then its owner as pid and tid: `9113622-03` is `rx-2`, the thread in REPLY on config-srv. All three threads run `rx_loop()`, so which one takes which role depends on which one receives each message. `check` follows the owner for you:

```bash
build/install/ipcdoctor/bin/ipcdoctor check --ssh-command "$IPCD_SSH"; echo "exit=$?"
```

```text
DEADLOCK: 1 cycle

Cycle 1, in 2 consecutive samples:
  audio-srv 9113622 thread 1 "rx-0": MUTEX on mutex 0x1f42a45008 held by thread 3 "rx-2"
  audio-srv 9113622 thread 3 "rx-2": REPLY on config-srv 9138199, channel 1 (SendQ 0, ReceiveQ 0, ReplyQ 1)
  config-srv 9138199 thread 1 "rx-0": REPLY on audio-srv 9113622, channel 1 (SendQ 0, ReceiveQ 1, ReplyQ 2)
Blocked behind it:
  demo-client 9162776 thread 1 "main": REPLY on audio-srv 9113622, channel 1 (SendQ 0, ReceiveQ 1, ReplyQ 2)
Why:
  audio-srv thread 1 waits for mutex 0x1f42a45008, held by thread 3 (REPLY).
  audio-srv thread 3 waits for a reply from config-srv. Threads of config-srv in SEND, REPLY, MUTEX or JOIN: thread 1 (REPLY).
  config-srv thread 1 waits for a reply from audio-srv. Threads of audio-srv in SEND, REPLY, MUTEX or JOIN: thread 1 (MUTEX), thread 3 (REPLY). Threads of audio-srv in other states: thread 2 (RECEIVE).
  Threads in other states are not followed and may still end a wait: see the limits in docs/MODEL.md.
exit=1
```

The last line points to the limits of the model: the thread in RECEIVE is not followed. `mutex-deadlock` is the same fault without messages, two threads that lock two mutexes in opposite order: see [`demo/README.md`](../../demo/README.md).

## 13. Clean up and next steps

Stop the demo programs and check that none is left:

```bash
./scripts/scenario.sh stop
./scripts/scenario.sh status
```

```text
     pid tid name               thread name          STATE          Blocked
```

`stop` sends SIGTERM, then SIGKILL, to config-srv, audio-srv, demo-client and mutex-demo. A thread in REPLY on the demo servers stays blocked after a signal, even SIGKILL, until the server replies or exits: `name_attach()` creates their channels with `_NTO_CHF_UNBLOCK`. A thread in SEND ends. So in the deadlock demo-client and audio-srv stay until config-srv, the thread in SEND, is gone; then all three exit. If `stop` reports a process still running, restart the target. The programs stay in `/tmp/ipcd`.

To go further:

- [`docs/MODEL.md`](../MODEL.md): the rules that `check` follows, and its limits.
- [`demo/README.md`](../../demo/README.md): the programs, their options and the scenarios.
- [`testdata/pidin/README.md`](../../testdata/pidin/README.md): the formats of `pidin` on QNX OS 8.0.
- [Channels and connections](https://www.qnx.com/developers/docs/8.0/com.qnx.doc.neutrino.sys_arch/topic/ipc_Channels.html) and [Robust implementations with Send/Receive/Reply](https://www.qnx.com/developers/docs/8.0/com.qnx.doc.neutrino.sys_arch/topic/ipc_Robust.html).
- [`slay`](https://www.qnx.com/developers/docs/8.0/com.qnx.doc.neutrino.utilities/topic/s/slay.html), which `scenario.sh` uses to stop the programs.
- [`ipcdoctor mcp`](../../README.md#mcp): the same check, served to a Model Context Protocol client.
