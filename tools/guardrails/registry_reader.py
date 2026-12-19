from pathlib import Path

from registry import RedAssertion


def read_entries(path: Path) -> list[RedAssertion]:
    raise NotImplementedError("TVLINK-RED:registry_reads_pending_assertions")
