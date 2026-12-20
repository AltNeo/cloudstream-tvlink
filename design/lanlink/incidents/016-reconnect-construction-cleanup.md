# 016 · Reconnect construction failure cleanup

Review found that reconnect key copies can remain uncleared when input sizes are invalid. Clear owned copies before throwing, without changing caller-owned buffers.

The host debugger regression observed nonzero owned bytes on red and cleared copies on green `75836ee7`. The JVM and dependent app suites passed on that commit with the registered handshake and trust-store reds excluded.

Status: closed.
