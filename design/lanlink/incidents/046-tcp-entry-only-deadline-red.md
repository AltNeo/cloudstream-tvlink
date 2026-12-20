# 046 · TCP red only exercised deadline checks at entry

Opus blocked the initial socket-binding red because the fake scheduler discarded its action. A wrapper that checked the deadline before reading could pass while leaving a blocking read or live socket after expiry.

The socket safety red drives both timers while a real TCP read is pending, verifies closure and alarm cancellation, and checks that malformed lengths stop at the four-byte header. A source guard requires the existing frame writer and timed inbound factory. The timed transport delegates header validation to the existing codec, which validates length before allocating payload storage.

The revised red reproduced all 13 missing behaviors and the approved binding passed the same tests. The follow-up replay verified that a partial write closes the stream before another writer can send, that small frames are coalesced, and that both deadline consumers use the same lanlink budget. All 16 TCP binding tests passed at `63469a24`.

Status: closed.
