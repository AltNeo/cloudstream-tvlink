# 011 · Deadline red review found overlapping assertions

Opus rejected `13983956` because the duplicate handshake completion and first idle-refreshing frame happened at the same fake time. The red suite also let the scheduled callback decide the frame-at-deadline outcome, leaving the frame path unchecked.

The revised test separates those events and completes a frame at the deadline before running scheduled callbacks. Status: closed. The two assertions failed at the tagged stub on `d8c94d53` and passed on `e16ca456`. Sol reran the LAN Link suite and Opus approved the exact green.
