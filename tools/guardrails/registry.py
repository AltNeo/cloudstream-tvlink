"""Public interface for reading pending behavioral red assertions."""

from pathlib import Path
from typing import TypedDict


class RedAssertion(TypedDict):
    suite: str
    path: str
    id: str
    scope: str


class RegistryError(ValueError):
    """The registry could not be read as valid assertion data."""


def read_registry(path: Path) -> list[RedAssertion]:
    """Return pending assertions or raise RegistryError for invalid data."""
    from registry_reader import read_entries

    return read_entries(path)
