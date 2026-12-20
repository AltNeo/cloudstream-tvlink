# 046 · TCP red only exercised deadline checks at entry

Opus blocked the initial socket-binding red because the fake scheduler discarded its action. A wrapper that checked the deadline before reading could pass while leaving a blocking read or live socket after expiry.

The socket safety red drives both timers while a real TCP read is pending, verifies closure and alarm cancellation, and checks that malformed lengths stop at the four-byte header. A source guard requires the existing frame writer and timed inbound factory. The timed transport delegates header validation to the existing codec, which validates length before allocating payload storage.

Status: open until the revised red and green are verified.
