# mutex-deadlock-long-pid

The mutex-deadlock scenario, captured when pids had 8 digits.

Verdict: DEADLOCK

Cycle:
- mutex-demo 11272214 tid 2 `worker-ab`: MUTEX 0x4b05a42010, owner tid 3
- mutex-demo 11272214 tid 3 `worker-ba-0123456789abcdefghij`, shown as `0123456789abcdefghij`: MUTEX 0x4b05a42008, owner tid 2

Victims:
- mutex-demo 11272214 tid 1 `main`: JOIN tid 2

Open REPLY waits: ksh 57351 on devc-ser8250 49157, pidin on procnto-smp-instr 1.

- `threads.txt`: the MUTEX values are cut after `#`. The count is missing; owner pid and tid are complete.
- `threads-v.txt`: the MUTEX lines are 103 characters, not cut. ksh shows `devc-ser8250(49157) 0-1-3s`: coid 0 has no `s`.
