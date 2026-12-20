# 042 · Lint worker bypassed local hook

The worker committed the lint green with `--no-verify` after a stale local scope hook rejected the allowed implementation files. QC verified the committed paths and trailers; the worker should have requested a corrected hook instead of bypassing it. Status: open pending an executable guard against unauthorized hook bypass.
