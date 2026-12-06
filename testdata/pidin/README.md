# pidin captures

Real `pidin` output from QNX OS 8.0, x86_64, QEMU image built with `mkqnximage`, user root. One directory per scenario in `demo/README.md`, plus `baseline-idle` and three scenarios captured again with 8-digit pids: `msg-deadlock-long-pid`, `mutex-deadlock-long-pid`, `mixed-deadlock-long-pid`.

| File | Command on the target |
|---|---|
| `threads.txt` | `pidin -F "%a %b %N %h %J %B"` |
| `threads-v.txt` in `msg-deadlock-long-pid`, `mixed-deadlock-long-pid` | `pidin -v -F "%a %b %N %h %J %60B"` |
| `threads-v.txt` in the others | `pidin -v -F "%a %b %N %h %J %B"` |
| `channels.txt` | `pidin channels` |
| `fds.txt` | `timeout 5 pidin fds` |

- `EXPECTED.md`: verdict, cycle and victims.
- One sample per directory. Each file comes from a separate `pidin` run: the `pidin` pid differs between files. In `baseline-idle` the `sshd-session` and `sh` pids differ too.
- Captured with `scripts/capture.sh`, reduced with `scripts/reduce_capture.py`: header and whole process blocks, bytes unchanged. Kept: `procnto-smp-instr`, `pidin`, the demo processes, the processes a demo thread waits on and those that wait on a demo process.
- `baseline-idle`: idle system, no demos, no `threads-v.txt`. Reduced with `--keep` for each of `procnto-smp-instr`, `pidin`, `devc-ser8250`, `ksh`, `random`, `pipe`, `io-sock`, `dhcpcd`, `sshd`, `sshd-session`, `sh`, to cover edge cases.
- `mutex-deadlock-long-pid`: the mutex-deadlock scenario with 8-digit pids. Reduced with `--keep` for each of `procnto-smp-instr`, `pidin`, `mutex-demo`, `ksh`, `devc-ser8250`.
- `msg-deadlock-long-pid`, `mixed-deadlock-long-pid`: the msg-deadlock and mixed-deadlock scenarios with 8-digit pids, with Blocked 60 characters wide in `threads-v.txt`, as `scripts/capture.sh` asks.

## threads.txt

- One header line. Lines are 96 characters, padded with spaces; 128 with `%60B`.
- The pid column is 8 characters wide. Pids reached 8 digits after many demo runs: the line then starts with a digit. A 9-digit pid moves the rest of its line one character to the right, and the line is 97 characters, 129 with `%60B`; the header does not move. Seen on the target, not in these files.
- Blocked starts at column 69 and is 28 characters wide, or as wide as `-F` asks: `%60B` makes it 60.
- With `-v`, SEND and REPLY values are cut to the width of Blocked. With an 8-digit pid `config-srv(20787223) 2s-1-1s` is 28 characters: it fills the default column, with no space after it, as a cut value would. With a 9-digit pid and the default width it shows as `config-srv(103284759) 2s-1-1`, seen on the target. In `msg-deadlock-long-pid/threads-v.txt` spaces follow it.
- Without `-v`, a longer MUTEX value loses its end: with an 8-digit pid it shows `(0x4b05a42010) 11272214-03 #`. `%40B` shows the `#0`. In `mutex-deadlock-long-pid/threads.txt` and `mixed-deadlock-long-pid/threads.txt`.
- A 28-character MUTEX value can be complete or cut: `(0x560d0cb010) 7000086-03 #0` has a 7-digit pid, `(0x4b05a42010) 11272214-03 #` an 8-digit one.
- With `-v`, MUTEX is not cut: its lines are 102 characters with a 7-digit pid, 103 with an 8-digit pid. Nor is it padded: with `%60B` the line is still 103, shorter than the header of 128, in `mixed-deadlock-long-pid/threads-v.txt`. The same at every width tried on the target, from 20 to 100.
- Up to `%80B` every line but a MUTEX one of `-v` is as long as the header, one character longer with a 9-digit pid. In a wider column a line with a short value can be shorter. The header stops at 155 characters: from `%88B` a line with a long value is longer. Seen on the target, not in these files.
- Thread names are cut to 20 characters, keeping the end: `worker-ba-0123456789abcdefghij` shows as `0123456789abcdefghij`, `Entropy Collection Thread` as `py Collection Thread`. With `%40h` both show in full.
- Process names are cut to 18 characters, keeping the end, with and without `-v`: `mutex-demo-long-name-0123` shows as `emo-long-name-0123`. The other columns keep their place. Seen on the target, not in these files.
- `-F` copies other characters: `"%a|%b|%N|%h|%J|%B"` puts `|` between the padded fields. `%40N` and `%40h` widen the columns.
- A thread without a name shows its tid.

| State | Blocked | With `-v` |
|---|---|---|
| RECEIVE | chid: `1` | Same |
| REPLY | Server pid: `6524951` | `config-srv(6524951) 2s-1-1s` |
| SEND | Server pid: `6508566` | `audio-srv(6508566) 1s-1-1s` |
| MUTEX | `(0x560d0cb010) 7000086-03 #0` | `(0x560d0cb010) self(7000086)-03 #0` |
| JOIN | tid: `2` | Same |
| CONDVAR | `(0x3f5e40234c)` | Same; seen in a full capture, not in these files |
| SEM | `3f5e55f1d8` | Same; seen in a full capture, not in these files |

- SEND and REPLY with `-v`: `name(pid) coid-chid-scoid`. A trailing `s` marks a side-channel coid or scoid. A coid that is an ordinary fd has no `s`: ksh shows `devc-ser8250(49157) 0-1-3s`.
- MUTEX: mutex address, owner `pid-tid` with the tid padded to two digits, then `#0` in every capture (meaning not checked). With `-v` the owner pid is `self(pid)` when it is the same process.
- In the demo rows, `-v` changes Blocked only for SEND, REPLY and MUTEX. The line count does not change.
- RECEIVE can have an empty Blocked: seen on `pipe` threads, in the default format and once with `-v`. Not in these files.

## channels.txt and fds.txt

- Channels made by `name_attach(NULL, …)`: flags `0000004a`, that is `_NTO_CHF_UNBLOCK | _NTO_CHF_DISCONNECT | _NTO_CHF_COID_DISCONNECT`.
- The chid is hex in `channels.txt` (`0000000a` is 10) and decimal in Blocked.
- msg-deadlock: audio-srv chid 1 has `SendQ 1` (config-srv) and `ReplyQ 1` (demo-client).
- Processes started from `/tmp/ipcd` show as `tmp/ipcd/audio-srv`, without the leading `/`.
- A `name_open()` connection is a side channel: `2s 6524951 <config-srv>:1`, that is fd, server pid, `<name>:chid`.

## Target behaviour

- `name_attach()` works as root. The names appear in `/dev/name/local/`.
- `name_open()` sends no message to the server: neither server logged a system-range message. A probe that sent `_IO_CONNECT` explicitly was logged.
- `pidin fds` during msg-deadlock and mixed-deadlock exits 0 under `timeout 5`, with full output. Not tested: a deadlocked server reached through ordinary fds.
- `slay` with SIGTERM or SIGKILL does not end a thread REPLY-blocked on a channel with `_NTO_CHF_UNBLOCK`. Its process stays until the server replies or exits; the other threads end. The server channel gets a pulse: `PulseQ 1` while no server thread receives.
  - slow-chain: slaying audio-srv ends rx-0. rx-1 stays in REPLY until config-srv replies, then audio-srv and demo-client exit.
  - msg-deadlock: demo-client and audio-srv survive until config-srv, the thread in SEND, is slain. Then all three exit.
  - mixed-deadlock: config-srv and demo-client survive. Slaying audio-srv, which has a thread in RECEIVE, ends all three.
- `scripts/scenario.sh stop` slays config-srv, audio-srv, demo-client and mutex-demo in this order. It left no demo process in any scenario.
- `slay` queries before acting when several processes match (`use slay`): scripts pass `-f -Q`. It exits 0 also when nothing matches.
- `timeout` is toybox 0.8.11. It exits 124 on timeout.
- `/tmp` links to `/data/var/tmp` on disk: `/tmp/ipcd` survives a VM restart.

## SSH

- The remote `/bin/sh` is ksh. Its predefined aliases include `stop` and `suspend`: they cannot be function names.
- With `set -u`, an empty `"$@"` is an error: use `${1+"$@"}`.
- Detached start needs stdin, stdout and stderr redirected. Then `nohup cmd … &`, `cmd … &` and `on -d cmd …` all return at once.
- Without redirections, `nohup cmd &` and `on -d cmd` keep the SSH session open. The command survives when the session is killed.
- `cp /tmp/ipcd/mutex-demo /tmp/ipcd/mutex-demo-long-name-0123 && cd /tmp/ipcd && nohup ./mutex-demo-long-name-0123 >/dev/null 2>&1 </dev/null &` keeps the session open too: `&` puts the whole list in the background, and the list has no redirections. The program survived when the session was killed.
- OpenSSH 10.2p1 on the host writes three lines to stderr at each connection to the VM. The first is `** WARNING: connection is not using a post-quantum key exchange algorithm.` With `-o LogLevel=ERROR`, as in `~/qnx-ssh` of the top-level README, they do not appear. `check` with a destination does not pass that option: the lines become warnings of each sample, `target: ** WARNING: ...`.
