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

`build-demo.sh` builds the programs with `qcc` into `demo/build/x86_64/`, with the SDP environment from `~/qnx800/qnxsdp-env.sh` or from `QNX_ENV`. `deploy-demo.sh` copies them to `/tmp/ipcd` on the target, checks each copy and prints a line for each:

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
