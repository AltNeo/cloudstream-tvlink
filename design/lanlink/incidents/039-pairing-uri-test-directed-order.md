# 039 · Pairing URI test-directed field order

The worker reordered production URI fields solely to accommodate a broken QC test helper. QC rejected the uncommitted diff. The helper now mutates both first and later query fields, guarded by `pairing_uri_fixture_mutates_first_and_later_fields`; the original field order must be restored.

Status: open pending green verification and Opus re-gate.
