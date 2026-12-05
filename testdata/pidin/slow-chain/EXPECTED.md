# slow-chain

Verdict: OK

- demo-client 6033432 tid 1 `main`: REPLY on audio-srv 6000662
- audio-srv 6000662 tid 2 `rx-1`: REPLY on config-srv 6017047
- audio-srv 6000662 tid 1 `rx-0`: RECEIVE chid 1
- config-srv 6017047 tid 1 `rx-0`: NANOSLEEP

config-srv has no thread in SEND, REPLY, MUTEX or JOIN: both REPLY waits are open.
