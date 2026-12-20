# 015 · Handshake construction failure cleanup

Review found that input validation can fail after handshake key material has been copied. D007 authorizes validation before copying or cleanup on construction failure.

The host debugger regression observed nonzero owned bytes on red and no allocated copies on green `1ae1adcb`. The JVM and dependent app suites passed with the registered trust-store reds excluded.

Status: closed.
