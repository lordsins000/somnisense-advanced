from __future__ import annotations

import hashlib
import importlib.util
import os
import subprocess
import sys
from pathlib import Path

import pytest


def _load_verifier_module():
    repo_root = Path(__file__).resolve().parents[2]
    script_path = repo_root / ".github" / "scripts" / "verify-migration-checksums.py"
    assert script_path.is_file(), f"Missing verifier script: {script_path}"
    spec = importlib.util.spec_from_file_location("verify_migration_checksums", script_path)
    assert spec is not None and spec.loader is not None
    mod = importlib.util.module_from_spec(spec)
    sys.modules[spec.name] = mod
    spec.loader.exec_module(mod)
    return mod


def _git(repo: Path, *args: str) -> str:
    proc = subprocess.run(
        ["git", "-C", str(repo), *args],
        capture_output=True,
        text=True,
        check=True,
    )
    return proc.stdout


def _init_migration_repo(tmp_path: Path, count: int = 14) -> tuple[Path, str, Path]:
    repo = tmp_path / "repo"
    mig_rel = "backend/src/main/resources/db/migration"
    mig_dir = repo / mig_rel
    mig_dir.mkdir(parents=True)
    _git(repo, "init")
    _git(repo, "config", "user.name", "CI Verifier Test")
    _git(repo, "config", "user.email", "ci-test@example.invalid")
    _git(repo, "config", "core.autocrlf", "false")

    manifest_lines: list[str] = []
    for idx in range(1, count + 1):
        name = f"V{idx}__migration_{idx}.sql"
        content = f"-- V{idx}\nSELECT {idx};\n".encode("utf-8")
        p = mig_dir / name
        p.write_bytes(content)
        manifest_lines.append(f"{hashlib.sha256(content).hexdigest()}  {mig_rel}/{name}")

    manifest_path = repo / "docs" / "quality_assurance" / "V1-V14_MIGRATION_SHA256SUMS.txt"
    manifest_path.parent.mkdir(parents=True, exist_ok=True)
    manifest_path.write_text("\n".join(manifest_lines) + "\n", encoding="utf-8")
    _git(repo, "add", ".")
    _git(repo, "commit", "-m", "baseline migrations")
    baseline = _git(repo, "rev-parse", "HEAD").strip()
    return repo, baseline, manifest_path


def test_canonical_blob_verifier_passes_14_of_14_even_if_working_tree_has_crlf(tmp_path: Path) -> None:
    mod = _load_verifier_module()
    repo, baseline, manifest_path = _init_migration_repo(tmp_path, count=14)

    # Simulate Windows CRLF checkout in working tree while committed Git blobs remain LF.
    v1_path = repo / "backend/src/main/resources/db/migration/V1__migration_1.sql"
    v1_path.write_bytes(b"-- V1\r\nSELECT 1;\r\n")

    ok, lines = mod.verify_migrations(
        repo_root=repo,
        manifest_path=manifest_path,
        baseline_commit=baseline,
        target_commit="HEAD",
    )
    assert ok is True, "\n".join(lines)
    assert lines[-1] == "VERIFICATION RESULT: 14/14 PASS"
    assert sum(1 for ln in lines if ln.startswith("PASS backend/src/main/resources/db/migration/")) == 14


def test_canonical_blob_verifier_rejects_modified_target_extra_v15_and_duplicate_or_missing_entries(
    tmp_path: Path,
) -> None:
    mod = _load_verifier_module()
    repo, baseline, manifest_path = _init_migration_repo(tmp_path, count=14)

    # 1. Extra V15 SQL file added in target commit
    v15_path = repo / "backend/src/main/resources/db/migration/V15__unauthorized.sql"
    v15_path.write_bytes(b"SELECT 15;\n")
    _git(repo, "add", ".")
    _git(repo, "commit", "-m", "add unauthorized V15")
    ok_v15, lines_v15 = mod.verify_migrations(
        repo_root=repo, manifest_path=manifest_path, baseline_commit=baseline, target_commit="HEAD"
    )
    assert ok_v15 is False
    assert any("extra_unmanifested_file" in ln for ln in lines_v15)
    assert lines_v15[-1].startswith("VERIFICATION FAILED:")

    # 2. Mutated V12 migration content in target commit (with V15 removed)
    v15_path.unlink()
    (repo / "backend/src/main/resources/db/migration/V12__migration_12.sql").write_bytes(b"-- altered\n")
    _git(repo, "add", "-A")
    _git(repo, "commit", "-m", "mutate V12")
    ok_mut, lines_mut = mod.verify_migrations(
        repo_root=repo, manifest_path=manifest_path, baseline_commit=baseline, target_commit="HEAD"
    )
    assert ok_mut is False
    assert any("V12__migration_12.sql" in ln and "target_vs_manifest_mismatch" in ln for ln in lines_mut)

    # 3. Duplicate path in manifest rejected fail-closed
    orig_lines = manifest_path.read_text(encoding="utf-8").splitlines()
    dup_manifest = tmp_path / "dup.txt"
    dup_manifest.write_text("\n".join([orig_lines[0]] + orig_lines[:13]) + "\n", encoding="utf-8")
    ok_dup, lines_dup = mod.verify_migrations(
        repo_root=repo, manifest_path=dup_manifest, baseline_commit=baseline, target_commit=baseline
    )
    assert ok_dup is False
    assert any("Duplicate migration path" in ln for ln in lines_dup)

    # 4. Wrong entry count (13 instead of 14) rejected fail-closed
    short_manifest = tmp_path / "short.txt"
    short_manifest.write_text("\n".join(orig_lines[:13]) + "\n", encoding="utf-8")
    ok_short, lines_short = mod.verify_migrations(
        repo_root=repo, manifest_path=short_manifest, baseline_commit=baseline, target_commit=baseline
    )
    assert ok_short is False
    assert any("Expected exactly 14 manifest entries" in ln for ln in lines_short)
