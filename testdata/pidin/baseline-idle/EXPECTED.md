# baseline-idle

Verdict: OK

REPLY waits in `threads.txt`, all open: the server has no thread in SEND, REPLY, MUTEX or JOIN.
- ksh 57351 tid 1: REPLY on devc-ser8250 49157 (its chid 1 has ReplyQ 1)
- sshd-session 798738 tid 1: REPLY on io-sock 163853
- pidin 802837 tid 1: REPLY on procnto-smp-instr 1

No SEND, MUTEX or JOIN.

`channels.txt` and `fds.txt` come from other SSH sessions: sshd-session, sh and pidin have other pids there.
