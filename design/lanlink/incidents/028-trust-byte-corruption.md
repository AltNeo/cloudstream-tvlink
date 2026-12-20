# 028 · Trust data corruption was not detected

QC found that changing a saved trust-data byte without changing the file structure could leave the record accepted on reload. Guarded by `modified_trust_bytes_require_repair`.

Status: open until verified green.
