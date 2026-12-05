# mixed-deadlock

Verdict: DEADLOCK

Cycle:
- audio-srv 7450646 tid 3 `rx-2`: REPLY on config-srv 7467031
- config-srv 7467031 tid 1 `rx-0`: REPLY on audio-srv 7450646
- audio-srv 7450646 tid 1 `rx-0`: MUTEX 0x330b4be008, owner tid 3

Victims:
- demo-client 7483416 tid 1 `main`: REPLY on audio-srv 7450646

Not in the cycle: audio-srv 7450646 tid 2 `rx-1`, RECEIVE chid 1. In audio-srv only the thread that received a message replies to it.

Channels:
- audio-srv chid 1: SendQ 0, ReceiveQ 1, ReplyQ 2
- config-srv chid 1: SendQ 0, ReceiveQ 0, ReplyQ 1
