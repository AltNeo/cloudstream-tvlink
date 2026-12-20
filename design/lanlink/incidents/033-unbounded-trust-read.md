# 033 · Unbounded trust-file read

The store must reject a trust file one byte beyond its computed maximum before bulk-reading it. Guarded by `oversized_trust_file_is_rejected_before_bulk_read`, verified on `b5bc6205`. Status: closed.
