# msg-deadlock

Verdict: DEADLOCK

Cycle:
- audio-srv 6508566 tid 1 `rx-0`: REPLY on config-srv 6524951
- config-srv 6524951 tid 1 `rx-0`: SEND on audio-srv 6508566

Victims:
- demo-client 6541336 tid 1 `main`: REPLY on audio-srv 6508566

Channels:
- audio-srv chid 1: SendQ 1, ReceiveQ 0, ReplyQ 1
- config-srv chid 1: SendQ 0, ReceiveQ 0, ReplyQ 1

`threads-v.txt` gives chid 1 for all three waits.
