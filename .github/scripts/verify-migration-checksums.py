"""Verify V1-V14 migration SHA-256 checksums directly from canonical Git blobs.

This avoids Windows CRLF vs Linux LF working-tree checkout differences by
reading raw committed Git blob bytes via ``git cat-file blob <commit>:<path>``.
"""

from __future__ import annotations

import argparse
import hashlib
import re
import subprocess
import sys
from pathlib import Path

DEFAULT_BASELINE_COMMIT = "e14163c4254d93c3cb217608f51ca5172dc2a3fd"
DEFAULT_MANIFEST_REL = "docs/quality_assurance/V1-V14_MIGRATION_SHA256SUMS.txt"
DEFAULT_MIGRATION_DIR = "backend/src/main/resources/db/migration"
DEFAULT_EXPECTED_COUNT = 14

_HEX64_RE = re.compile(r"^[0-9a-f]{64}$")
_VERSION_SORT_RE = re.compile(r"/V(\d+)__")


def _migration_sort_key(path: str) -> tuple[int, str]:
    m = _VERSION_SORT_RE.search("/" + path.replace("\\", "/"))
    return (int(m.group(1)) if m else sys.maxsize, path)


def _git_bytes(repo_root: Path, *args: str) -> bytes:
    proc = subprocess.run(
        ["git", "-C", str(repo_root), *args],
        capture_output=True,
        check=False,
    )
    if proc.returncode != 0:
        err = proc.stderr.decode("utf-8", errors="replace").strip()
        raise RuntimeError(f"git {' '.join(args)} failed (exit {proc.returncode}): {err}")
    return proc.stdout


def _git_text(repo_root: Path, *args: str) -> str:
    return _git_bytes(repo_root, *args).decode("utf-8", errors="strict")


def _require_commit(repo_root: Path, rev: str, label: str) -> str:
    obj_type = _git_text(repo_root, "cat-file", "-t", rev).strip()
    if obj_type != "commit":
        raise RuntimeError(f"{label} {rev!r} is not a git commit (found {obj_type!r}).")
    return _git_text(repo_root, "rev-parse", "--verify", f"{rev}^{{commit}}").strip()


def _list_tree_files(repo_root: Path, commit: str, migration_dir: str) -> set[str]:
    norm_dir = migration_dir.strip("/").replace("\\", "/")
    out = _git_text(repo_root, "ls-tree", "-r", "--name-only", commit, "--", norm_dir)
    return {line.strip().replace("\\", "/") for line in out.splitlines() if line.strip()}


def _blob_sha256(repo_root: Path, commit: str, rel_path: str) -> str:
    raw = _git_bytes(repo_root, "cat-file", "blob", f"{commit}:{rel_path}")
    return hashlib.sha256(raw).hexdigest()


def parse_manifest(manifest_path: Path, *, expected_count: int = DEFAULT_EXPECTED_COUNT) -> dict[str, str]:
    if not manifest_path.is_file():
        raise ValueError(f"Missing checksum manifest: {manifest_path}")

    raw_text = manifest_path.read_text(encoding="utf-8")
    entries: dict[str, str] = {}
    for lineno, raw_line in enumerate(raw_text.splitlines(), start=1):
        line = raw_line.strip()
        if not line:
            raise ValueError(f"Manifest line {lineno} is blank; blank lines are not permitted.")
        parts = line.split("  ", 1)
        if len(parts) != 2:
            raise ValueError(f"Manifest line {lineno} has invalid format (expected '<sha256>  <path>').")
        digest, path = parts[0].strip().lower(), parts[1].strip().replace("\\", "/")
        if not _HEX64_RE.match(digest):
            raise ValueError(f"Manifest line {lineno} has invalid SHA-256 hex digest: {parts[0]!r}")
        if not path or path.startswith("/") or ".." in Path(path).parts:
            raise ValueError(f"Manifest line {lineno} has unsafe migration path: {path!r}")
        if path in entries:
            raise ValueError(f"Duplicate migration path in manifest: {path}")
        entries[path] = digest

    if len(entries) != expected_count:
        raise ValueError(
            f"Expected exactly {expected_count} manifest entries, found {len(entries)}."
        )
    return entries


def verify_migrations(
    *,
    repo_root: Path,
    manifest_path: Path,
    baseline_commit: str = DEFAULT_BASELINE_COMMIT,
    target_commit: str = "HEAD",
    migration_dir: str = DEFAULT_MIGRATION_DIR,
    expected_count: int = DEFAULT_EXPECTED_COUNT,
) -> tuple[bool, list[str]]:
    lines: list[str] = []
    structural_errors: list[str] = []

    try:
        manifest = parse_manifest(manifest_path, expected_count=expected_count)
    except ValueError as exc:
        return False, [f"FAIL MANIFEST {exc}"]

    try:
        resolved_baseline = _require_commit(repo_root, baseline_commit, "baseline_commit")
        resolved_target = _require_commit(repo_root, target_commit, "target_commit")
        baseline_files = _list_tree_files(repo_root, resolved_baseline, migration_dir)
        target_files = _list_tree_files(repo_root, resolved_target, migration_dir)
    except RuntimeError as exc:
        return False, [f"FAIL GIT {exc}"]

    norm_prefix = migration_dir.strip("/").replace("\\", "/") + "/"
    manifest_paths = set(manifest.keys())
    bad_manifest_paths = sorted(p for p in manifest_paths if not p.startswith(norm_prefix))
    if bad_manifest_paths:
        structural_errors.append(f"manifest entries outside {norm_prefix}: {bad_manifest_paths}")

    if len(baseline_files) != expected_count:
        structural_errors.append(
            f"baseline commit {resolved_baseline[:12]} has {len(baseline_files)} migration files (expected {expected_count})"
        )
    if len(target_files) != expected_count:
        structural_errors.append(
            f"target commit {resolved_target[:12]} has {len(target_files)} migration files (expected {expected_count})"
        )

    all_paths = sorted(manifest_paths | baseline_files | target_files, key=_migration_sort_key)
    passed_count = 0
    for path in all_paths:
        expected_sha = manifest.get(path)
        if expected_sha is None:
            lines.append(f"FAIL {path} reason=extra_unmanifested_file")
            continue
        if path not in baseline_files:
            lines.append(f"FAIL {path} reason=missing_in_baseline")
            continue
        if path not in target_files:
            lines.append(f"FAIL {path} reason=missing_in_target")
            continue

        baseline_sha = _blob_sha256(repo_root, resolved_baseline, path)
        if baseline_sha != expected_sha:
            lines.append(
                f"FAIL {path} reason=manifest_vs_baseline_mismatch expected={expected_sha} baseline={baseline_sha}"
            )
            continue

        target_sha = _blob_sha256(repo_root, resolved_target, path)
        if target_sha != expected_sha:
            lines.append(
                f"FAIL {path} reason=target_vs_manifest_mismatch expected={expected_sha} target={target_sha}"
            )
            continue

        passed_count += 1
        lines.append(f"PASS {path} {expected_sha}")

    for err in structural_errors:
        lines.append(f"FAIL STRUCTURE {err}")

    ok = (not structural_errors) and passed_count == expected_count and len(all_paths) == expected_count
    if ok:
        lines.append(f"VERIFICATION RESULT: {passed_count}/{expected_count} PASS")
    else:
        lines.append(f"VERIFICATION FAILED: {passed_count}/{expected_count} PASS")
    return ok, lines


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Verify V1-V14 Flyway migration checksums from canonical Git blobs.")
    parser.add_argument("--repo-root", default=".")
    parser.add_argument("--manifest", default=DEFAULT_MANIFEST_REL)
    parser.add_argument("--baseline-commit", default=DEFAULT_BASELINE_COMMIT)
    parser.add_argument("--target-commit", default="HEAD")
    parser.add_argument("--migration-dir", default=DEFAULT_MIGRATION_DIR)
    parser.add_argument("--expected-count", type=int, default=DEFAULT_EXPECTED_COUNT)
    args = parser.parse_args(argv)

    repo_root = Path(args.repo_root).resolve()
    manifest_path = Path(args.manifest)
    if not manifest_path.is_absolute():
        manifest_path = (repo_root / manifest_path).resolve()

    ok, output_lines = verify_migrations(
        repo_root=repo_root,
        manifest_path=manifest_path,
        baseline_commit=args.baseline_commit,
        target_commit=args.target_commit,
        migration_dir=args.migration_dir,
        expected_count=args.expected_count,
    )
    for line in output_lines:
        print(line)
    return 0 if ok else 1


if __name__ == "__main__":
    raise SystemExit(main())
