# 016 · Reconnect construction failure cleanup

Review found that reconnect key copies can remain uncleared when input sizes are invalid. Clear owned copies before throwing, without changing caller-owned buffers.

Status: open; regression guard and green verification pending.
