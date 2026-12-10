"""T00a repository budget ledgers."""

from dataclasses import dataclass


class BudgetError(RuntimeError):
    pass


@dataclass(frozen=True)
class LedgerReport:
    findings: tuple
    changed_base_paths: int
    added_lines: int
    deleted_lines: int


def evaluate_upstream_hooks(repo, baseline_tree, candidate_tree):
    raise NotImplementedError("TVLINK-RED:budget_exact_limits")


def validate_fork_inventory(repo, baseline_tree, candidate_tree):
    raise NotImplementedError("TVLINK-RED:budget_unknown_path")


def find_upstream_collisions(repo, baseline_tree, fork_tree, upstream_tree):
    raise NotImplementedError("TVLINK-RED:budget_upstream_collision")


def resolve_unique_merge_base(repo, candidate, upstream):
    raise NotImplementedError("TVLINK-RED:budget_missing_or_ambiguous_base")


def raw_blob_delta(before, after):
    raise NotImplementedError("TVLINK-RED:budget_rename_delete_mode")
