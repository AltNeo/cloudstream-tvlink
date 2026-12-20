# 015 · Handshake construction failure cleanup

Review found that input validation can fail after handshake key material has been copied. D007 authorizes validation before copying or cleanup on construction failure.

Status: open; regression guard and green verification pending.
