# msg-deadlock-long-pid

The msg-deadlock scenario, captured when pids had 8 digits.

Verdict: DEADLOCK

Cycle:
- audio-srv 20762646 tid 1 `rx-0`: REPLY on config-srv 20787223
- config-srv 20787223 tid 1 `rx-0`: SEND on audio-srv 20762646

Victims:
- demo-client 20811800 tid 1 `main`: REPLY on audio-srv 20762646

Channels:
- audio-srv chid 1: SendQ 1, ReceiveQ 0, ReplyQ 1
- config-srv chid 1: SendQ 0, ReceiveQ 0, ReplyQ 1

`threads-v.txt` gives chid 1 for all three waits.

- `threads-v.txt`: Blocked is 60 characters wide and every line is 128 characters. `config-srv(20787223) 2s-1-1s` is 28 characters, the default width of Blocked.
