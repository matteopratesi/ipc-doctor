# Demo scenarios

Programs for QNX OS 8.0 that put the target in a known state. The deadlocks are intentional.

```bash
./scripts/build-demo.sh               # qcc; output in demo/build/x86_64/
./scripts/deploy-demo.sh              # copies the programs to /tmp/ipcd on the target
./scripts/scenario.sh msg-deadlock    # stops the previous scenario, starts this one
./scripts/scenario.sh status
./scripts/capture.sh msg-deadlock     # raw pidin output in captures/raw/msg-deadlock/
./scripts/scenario.sh stop
```

| Scenario | Programs | State |
|---|---|---|
| `ok-idle` | `audio-srv`, `config-srv --mode fixed` | Both in RECEIVE. `demo-client play` returns. |
| `slow-chain` | `audio-srv --threads 2`, `config-srv --mode fixed --delay-ms 20000`, `demo-client play` | Client REPLY on audio-srv, one audio-srv thread REPLY on config-srv, the other in RECEIVE, config-srv in NANOSLEEP. Not a deadlock: it ends when config-srv replies. |
| `msg-deadlock` | `audio-srv`, `config-srv --mode buggy`, `demo-client play-hires` | Client REPLY on audio-srv, audio-srv REPLY on config-srv, config-srv SEND on audio-srv. |
| `mutex-deadlock` | `mutex-demo` | Two threads in MUTEX, each owning the other's mutex. Main thread in JOIN. |
| `mixed-deadlock` | `audio-srv --threads 3 --lock-across-send`, `config-srv --mode buggy`, `demo-client play-hires` | Client REPLY on audio-srv. One audio-srv thread holds the lock and is REPLY on config-srv. config-srv REPLY on audio-srv. A second audio-srv thread in MUTEX on the first, the third in RECEIVE. |

`scenario.sh` waits for the state in the table, then prints the demo threads. It fails if the state is not reached. `stop` sends SIGTERM, then SIGKILL, to `config-srv`, `audio-srv`, `demo-client` and `mutex-demo`, in this order.

The scripts read `IPCD_SSH`, `IPCD_SSH_TIMEOUT`, `IPCD_REMOTE_DIR` and `QNX_ENV`; defaults in `scripts/env.sh`.
