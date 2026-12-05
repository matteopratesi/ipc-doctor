# mutex-deadlock

Verdict: DEADLOCK

Cycle:
- mutex-demo 7000086 tid 2 `worker-ab`: MUTEX 0x560d0cb010, owner tid 3
- mutex-demo 7000086 tid 3 `worker-ba-0123456789abcdefghij`, shown as `0123456789abcdefghij`: MUTEX 0x560d0cb008, owner tid 2

Victims:
- mutex-demo 7000086 tid 1 `main`: JOIN tid 2
