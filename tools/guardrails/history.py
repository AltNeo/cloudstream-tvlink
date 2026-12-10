"""History traversal and full legacy audit for T00a."""


class HistoryError(RuntimeError):
    pass


def range_commits(repo, boundary, head, upstream):
    raise NotImplementedError("TVLINK-RED:range_excludes_upstream_commits")


def validate_message_shape(message, changed_paths, added_lines, deleted_lines):
    raise NotImplementedError("TVLINK-RED:message_prefix_and_size")


def scan_legacy_history(repo, boundary, head, upstream, configured_terms, public_names=(), trusted_bot_names=(), trusted_bot_emails=()):
    raise NotImplementedError("TVLINK-RED:legacy_scan_privacy_only")
