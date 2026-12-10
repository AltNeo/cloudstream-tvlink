"""Pre-push ref checks for T00a."""


class PushPolicyError(RuntimeError):
    pass


def parse_ref_records(raw):
    raise NotImplementedError("TVLINK-RED:prepush_wrong_remote")


def validate_push_destination(remote_url, enrolled_url):
    raise NotImplementedError("TVLINK-RED:prepush_wrong_remote")


def check_ref_names(local_ref, remote_ref):
    raise NotImplementedError("TVLINK-RED:prepush_ref_name_leak")


def protected_update_is_fast_forward(repo, old_sha, new_sha):
    raise NotImplementedError("TVLINK-RED:prepush_protected_non_ff_refused")
