# mixed-deadlock-long-pid

The mixed-deadlock scenario, captured when pids had 8 digits.

Verdict: DEADLOCK

Cycle:
- audio-srv 21487638 tid 3 `rx-2`: REPLY on config-srv 21512215
- config-srv 21512215 tid 1 `rx-0`: REPLY on audio-srv 21487638
- audio-srv 21487638 tid 1 `rx-0`: MUTEX 0x3b627f0008, owner tid 3

Victims:
- demo-client 21536792 tid 1 `main`: REPLY on audio-srv 21487638

Not in the cycle: audio-srv 21487638 tid 2 `rx-1`, RECEIVE chid 1. In audio-srv only the thread that received a message replies to it.

Channels:
- audio-srv chid 1: SendQ 0, ReceiveQ 1, ReplyQ 2
- config-srv chid 1: SendQ 0, ReceiveQ 0, ReplyQ 1

- `threads-v.txt`: Blocked is 60 characters wide. Every line is 128 characters but the MUTEX one, which is 103, shorter than the header: `-v` neither cuts nor pads a MUTEX value.
- `threads.txt`: the MUTEX value is cut after `#`. The count is missing; owner pid and tid are complete.
