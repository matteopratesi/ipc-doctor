# Demo programs

C programs for QNX OS 8.0 that put the target in a known state. The deadlocks are intentional. Build, deploy and run them with the scripts in `scripts/`: see [Full demo on QNX OS 8.0](../README.md#full-demo-on-qnx-os-80).

## Programs

| Program | Usage | Registers |
|---|---|---|
| `audio-srv` | `audio-srv [--threads N] [--lock-across-send]` | `ipcd-audio` |
| `config-srv` | `config-srv [--mode fixed\|buggy] [--delay-ms N]` | `ipcd-config` |
| `demo-client` | `demo-client play\|play-hires\|loop` | |
| `mutex-demo` | `mutex-demo` | |

The servers register their names with `name_attach()`. They appear in `/dev/name/local/`.

- `audio-srv` answers play requests with the rate it gets from `config-srv`.
  - `--threads N`: receive threads, 1 to 8. Default 1.
  - `--lock-across-send`: holds its device mutex while it waits for `config-srv`.
- `config-srv` answers rate requests.
  - `--mode fixed`, the default, answers at once.
  - `--mode buggy` asks `audio-srv` for its capabilities before it answers a hi-res request. It connects to `audio-srv` at startup, so `audio-srv` must be running.
  - `--delay-ms N`: waits N milliseconds before each answer, 0 to 3600000.
- `demo-client`: `play` and `play-hires` send one request and print the rate. `loop` sends `play` over and over, with a pause between two requests, until an error.
- `mutex-demo`: two threads lock two mutexes in opposite order. `main` waits in `pthread_join()`. One thread name is 30 characters long, to show how `pidin` cuts it.

Each program logs to stderr. `scripts/scenario.sh` writes the logs to `<program>.log` in `IPCD_REMOTE_DIR`.

## Scenarios

| Scenario | Programs | State |
|---|---|---|
| `ok-idle` | `audio-srv`, `config-srv --mode fixed` | Both in RECEIVE. `demo-client play` returns. |
| `slow-chain` | `audio-srv --threads 2`, `config-srv --mode fixed --delay-ms 20000`, `demo-client play` | Client REPLY on audio-srv, one audio-srv thread REPLY on config-srv, the other in RECEIVE, config-srv in NANOSLEEP. Not a deadlock: it ends when config-srv replies. |
| `msg-deadlock` | `audio-srv`, `config-srv --mode buggy`, `demo-client play-hires` | Client REPLY on audio-srv, audio-srv REPLY on config-srv, config-srv SEND on audio-srv. |
| `mutex-deadlock` | `mutex-demo` | Two threads in MUTEX, each owning the other's mutex. Main thread in JOIN. |
| `mixed-deadlock` | `audio-srv --threads 3 --lock-across-send`, `config-srv --mode buggy`, `demo-client play-hires` | Client REPLY on audio-srv. One audio-srv thread holds the lock and is REPLY on config-srv. config-srv REPLY on audio-srv. A second audio-srv thread in MUTEX on the first, the third in RECEIVE. |

How the deadlocks form:

- `msg-deadlock`: the client sends `play-hires` to audio-srv. audio-srv asks config-srv for the hi-res rate and waits for the reply. config-srv sends a capabilities query back to audio-srv, whose only thread is the one waiting for config-srv.
- `mixed-deadlock`: one audio-srv thread holds the device mutex while it waits for config-srv. The capabilities query reaches another thread, which waits for the mutex. The third thread stays in RECEIVE, so audio-srv looks able to receive. Which thread gets which role depends on which one receives each message.
- `mutex-deadlock`: each thread holds one mutex and waits for the other.

## Commands

```bash
./scripts/scenario.sh <scenario>    # stops the previous scenario, starts this one
./scripts/scenario.sh status        # prints the demo threads
./scripts/scenario.sh stop
./scripts/demo.sh                   # the whole demo, one step at each Enter
```

`scenario.sh <scenario>` waits for the state in the table, then prints the demo threads. It fails if the state is not reached. `stop` sends SIGTERM, then SIGKILL, to `config-srv`, `audio-srv`, `demo-client` and `mutex-demo`, in this order.

A thread REPLY-blocked on these servers ignores signals until the server replies or exits, so the order matters. If `stop` reports a process still running, restart the target. The programs in `IPCD_REMOTE_DIR` stay if that directory is on disk: `/tmp` is, on an image built by `mkqnximage`.

`demo.sh` runs `ok-idle`, `watch`, `demo-client play`, `slow-chain`, `msg-deadlock`, `check` and `mixed-deadlock`, then stops the scenario and its `watch`, also on an error or a signal. `--dry-run` prints the steps and runs nothing, `--short` leaves out `slow-chain` and `mixed-deadlock`, `--http-port <n>` sets the port of the page, 8787 by default.
