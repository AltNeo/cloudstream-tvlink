"""Protected-base policy stubs used only by registered red tests."""


class CiError(RuntimeError):
    pass


def protected_blob(repo, commit, path):
    raise NotImplementedError("TVLINK-RED:ci_checker_replacement")


def require_history(repo, *commits):
    raise NotImplementedError("TVLINK-RED:ci_missing_history")
