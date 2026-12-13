"""Unit tests for M1-B1 security controls, path containment, and runtime bundle SHA-256 verification."""

from __future__ import annotations

import hashlib
import json
import os
import shutil
from pathlib import Path

import pytest
from fastapi.testclient import TestClient

from somnisense_advanced.models.calibration_phase6b import FittedCalibrator6B, save_phase6b_calibrator_json
from somnisense_advanced.models.multimodal_fusion import FUSION_QC_COLUMNS
from somnisense_inference.bundle import compute_bundle_commitment_sha256, verify_runtime_bundle
from somnisense_inference.config import ServiceSettings
from somnisense_inference.main import create_app
from somnisense_inference.security import (
    InternalSecurityError,
    compute_file_sha256,
    resolve_contained_path,
    verify_internal_token,
)


def _create_synthetic_bundle(bundles_root: Path, bundle_id: str = "TestBundle_v1") -> Path:
    bdir = bundles_root / bundle_id
    art = bdir / "artifacts"
    (art / "p4b02").mkdir(parents=True, exist_ok=True)

    p4b_w = art / "p4b02/model_weights.pt"
    p4b_w.write_bytes(b"p4b02_dummy_weights")
    p4b_sha = compute_file_sha256(p4b_w)
    (art / "p4b02/frozen_model_manifest.json").write_text(
        json.dumps({"weights_sha256": p4b_sha}), encoding="utf-8"
    )

    fold_pipelines = []
    files: list[tuple[str, Path]] = [
        ("artifacts/p4b02/model_weights.pt", p4b_w),
        ("artifacts/p4b02/frozen_model_manifest.json", art / "p4b02/frozen_model_manifest.json"),
    ]
    for k in range(4):
        fdir = art / f"fold_{k}"
        fdir.mkdir(parents=True, exist_ok=True)
        aw = fdir / "audio_mel_cnn.pt"
        aw.write_bytes(f"aud_{k}".encode())
        aw_sha = compute_file_sha256(aw)
        an = fdir / "audio_norm_and_cal.json"
        an.write_text(json.dumps({"weights_sha256": aw_sha}), encoding="utf-8")

        gw = fdir / "bounded_gate_weights.pt"
        gw.write_bytes(f"gate_{k}".encode())
        gw_sha = compute_file_sha256(gw)
        dw = fdir / "dual_path_boundary_weights.pt"
        dw.write_bytes(f"dual_{k}".encode())
        dw_sha = compute_file_sha256(dw)
        fm = fdir / "fusion_checkpoint_meta.json"
        fm.write_text(
            json.dumps({"checksums": {"bounded_gate_sha256": gw_sha, "dual_path_sha256": dw_sha}}),
            encoding="utf-8",
        )

        cp = fdir / "calibrator_platt.json"
        c_sha = save_phase6b_calibrator_json(cp, FittedCalibrator6B(kind="platt", slope=0.8, intercept=-0.2), fold=k)

        files.extend(
            [
                (f"artifacts/fold_{k}/audio_mel_cnn.pt", aw),
                (f"artifacts/fold_{k}/audio_norm_and_cal.json", an),
                (f"artifacts/fold_{k}/bounded_gate_weights.pt", gw),
                (f"artifacts/fold_{k}/dual_path_boundary_weights.pt", dw),
                (f"artifacts/fold_{k}/fusion_checkpoint_meta.json", fm),
                (f"artifacts/fold_{k}/calibrator_platt.json", cp),
            ]
        )
        fold_pipelines.append(
            {
                "fold": k,
                "audio_weights_path": f"artifacts/fold_{k}/audio_mel_cnn.pt",
                "audio_norm_and_cal_path": f"artifacts/fold_{k}/audio_norm_and_cal.json",
                "bounded_gate_weights_path": f"artifacts/fold_{k}/bounded_gate_weights.pt",
                "dual_path_weights_path": f"artifacts/fold_{k}/dual_path_boundary_weights.pt",
                "fusion_meta_path": f"artifacts/fold_{k}/fusion_checkpoint_meta.json",
                "calibrator_path": f"artifacts/fold_{k}/calibrator_platt.json",
                "calibrator_payload_sha256": c_sha,
            }
        )

    art_records = [
        {"relative_path": rel, "byte_size": p.stat().st_size, "sha256": compute_file_sha256(p)}
        for rel, p in files
    ]
    manifest = {
        "schema_version": "1.0.0",
        "bundle_id": bundle_id,
        "bundle_version": "1.0.0",
        "architecture": "CausalCNN1D+DualPath",
        "qualification_status": "M1B1_SPECIFIED_PENDING_M1B2_PARITY",
        "active_for_research": False,
        "runtime_inference_enabled": False,
        "preprocessing_version": "phase6b_causal_1hz_4hz_v1",
        "physiological_input": {
            "manifest_path": "artifacts/p4b02/frozen_model_manifest.json",
            "weights_path": "artifacts/p4b02/model_weights.pt",
        },
        "audio_input": {"canonical_sample_rate_hz": 4000},
        "fusion_qc_columns": list(FUSION_QC_COLUMNS),
        "quality_rule_profiles": {},
        "calibration_policy": {"kind": "platt"},
        "aggregation_policy": {},
        "operating_regimes": {},
        "sync_contract": {},
        "artifacts": art_records,
        "fold_pipelines": fold_pipelines,
        "bundle_sha256": compute_bundle_commitment_sha256(art_records),
        "environment": {"allow_pickle": False},
        "non_clinical_disclaimer": "NON_CLINICAL_RESEARCH_PROTOTYPE_ONLY",
    }
    (bdir / "bundle_manifest.json").write_text(json.dumps(manifest, indent=2), encoding="utf-8")
    return bdir


def test_startup_validation_fails_closed_without_secret_or_with_symlinks(tmp_path: Path) -> None:
    bad_empty = ServiceSettings(storage_root=tmp_path, runtime_bundles_root=tmp_path, internal_service_token=None)
    with pytest.raises(RuntimeError, match="SOMNISENSE_INTERNAL_SERVICE_TOKEN"):
        bad_empty.validate_startup()

    bad_short = ServiceSettings(storage_root=tmp_path, runtime_bundles_root=tmp_path, internal_service_token="short")
    with pytest.raises(RuntimeError, match="SOMNISENSE_INTERNAL_SERVICE_TOKEN"):
        bad_short.validate_startup()

    bad_sym = ServiceSettings(
        storage_root=tmp_path,
        runtime_bundles_root=tmp_path,
        internal_service_token="valid-internal-token-0123456789",
        allow_symlinks=True,
    )
    with pytest.raises(RuntimeError, match="allow_symlinks"):
        bad_sym.validate_startup()


def test_constant_time_token_verification_and_path_containment(tmp_path: Path) -> None:
    expected = "super-secret-internal-token-9999"
    verify_internal_token(expected, expected)
    for bad in (None, "", "wrong-token", expected[:-1] + "0"):
        with pytest.raises(InternalSecurityError) as exc:
            verify_internal_token(bad, expected)
        assert exc.value.status_code == 401

    good_file = tmp_path / "sessions/s1/audio.wav"
    good_file.parent.mkdir(parents=True)
    good_file.write_bytes(b"abc")
    resolved = resolve_contained_path(tmp_path, "sessions/s1/audio.wav", expected_sha256=compute_file_sha256(good_file))
    assert resolved == good_file.resolve()

    for bad_key in (
        "",
        ".",
        "../outside.wav",
        "sessions/../../escape.wav",
        "/etc/passwd",
        r"I:\SOMNISENSE_ADVANCED_DATA\a.wav",
        r"F:\forbidden\a.wav",
        "file:///tmp/a.wav",
        ".staging/temp.wav",
        "sessions/.staging/temp.wav",
        "sessions\\win\\slash.wav",
    ):
        with pytest.raises(InternalSecurityError) as key_exc:
            resolve_contained_path(tmp_path, bad_key, must_exist=False)
        assert key_exc.value.status_code == 400

    # Check symlink rejection when OS allows creating symlinks
    link_path = tmp_path / "sessions/s1/symlink.wav"
    try:
        os.symlink(good_file, link_path)
    except (OSError, NotImplementedError):
        return
    with pytest.raises(InternalSecurityError, match="Symlink"):
        resolve_contained_path(tmp_path, "sessions/s1/symlink.wav")


def test_bundle_verification_passes_valid_and_rejects_tamper_and_pickle(tmp_path: Path) -> None:
    bundles_root = tmp_path / "bundles"
    bdir = _create_synthetic_bundle(bundles_root, "TestBundle_v1")

    summary = verify_runtime_bundle(bundles_root, "TestBundle_v1")
    assert summary.manifest_verified is True
    assert summary.active_for_research is False
    assert summary.runtime_inference_enabled is False
    assert summary.artifact_count == 26

    # Tamper 1 byte in fold_2 calibrator -> fails checksum check cleanly
    cal_path = bdir / "artifacts/fold_2/calibrator_platt.json"
    orig = cal_path.read_text(encoding="utf-8")
    cal_path.write_text(orig.replace("0.8", "0.9"), encoding="utf-8")
    with pytest.raises(InternalSecurityError) as exc:
        verify_runtime_bundle(bundles_root, "TestBundle_v1")
    assert exc.value.error_code == "ARTIFACT_CHECKSUM_MISMATCH"

    # Reject pickle artifact declaration even if hash matches
    pkl_bundle = _create_synthetic_bundle(bundles_root, "BadPickle_v1")
    pkl = pkl_bundle / "artifacts/evil.pkl"
    pkl.write_bytes(b"pickle")
    manifest = json.loads((pkl_bundle / "bundle_manifest.json").read_text(encoding="utf-8"))
    manifest["artifacts"].append({"relative_path": "artifacts/evil.pkl", "byte_size": 6, "sha256": compute_file_sha256(pkl)})
    manifest["bundle_sha256"] = compute_bundle_commitment_sha256(manifest["artifacts"])
    (pkl_bundle / "bundle_manifest.json").write_text(json.dumps(manifest), encoding="utf-8")
    with pytest.raises(InternalSecurityError) as pkl_exc:
        verify_runtime_bundle(bundles_root, "BadPickle_v1")
    assert pkl_exc.value.error_code == "PICKLE_ARTIFACT_FORBIDDEN"

    # Swapped / out-of-order fold indices rejected cleanly with BUNDLE_PAIRING_MISMATCH
    swap_bundle = _create_synthetic_bundle(bundles_root, "SwappedFold_v1")
    sm = json.loads((swap_bundle / "bundle_manifest.json").read_text(encoding="utf-8"))
    sm["fold_pipelines"][0]["fold"] = 1
    (swap_bundle / "bundle_manifest.json").write_text(json.dumps(sm), encoding="utf-8")
    with pytest.raises(InternalSecurityError) as swap_exc:
        verify_runtime_bundle(bundles_root, "SwappedFold_v1")
    assert swap_exc.value.error_code == "BUNDLE_PAIRING_MISMATCH"

    # Missing required manifest key -> InternalSecurityError (maps to 200 DEGRADED on health, never 500)
    bad_man = _create_synthetic_bundle(bundles_root, "CorruptMeta_v1")
    cm = json.loads((bad_man / "bundle_manifest.json").read_text(encoding="utf-8"))
    del cm["physiological_input"]["manifest_path"]
    (bad_man / "bundle_manifest.json").write_text(json.dumps(cm), encoding="utf-8")
    with pytest.raises(InternalSecurityError) as bad_exc:
        verify_runtime_bundle(bundles_root, "CorruptMeta_v1")
    assert bad_exc.value.error_code == "BUNDLE_MANIFEST_INVALID"


def test_portable_storage_and_runtime_bundles_defaults_and_blank_rejection(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    repo_root = Path(__file__).resolve().parents[2]
    monkeypatch.chdir(tmp_path)
    defaults = ServiceSettings(internal_service_token="x" * 16)
    assert "SOMNISENSE_ADVANCED_DATA" not in str(defaults.storage_root)
    assert "SOMNISENSE_ADVANCED_DATA" not in str(defaults.runtime_bundles_root)
    assert defaults.storage_root == (repo_root / "data" / "app_storage").resolve()
    assert defaults.runtime_bundles_root == (repo_root / "data" / "runtime_bundles").resolve()

    rel_override = ServiceSettings(
        storage_root="./data/app_storage",
        runtime_bundles_root="./data/runtime_bundles",
        internal_service_token="x" * 16,
    )
    assert rel_override.storage_root == (repo_root / "data" / "app_storage").resolve()
    assert rel_override.runtime_bundles_root == (repo_root / "data" / "runtime_bundles").resolve()

    forward_slash_storage = (tmp_path / "app_storage").as_posix()
    forward_slash_bundles = (tmp_path / "runtime_bundles").as_posix()
    overridden = ServiceSettings(
        storage_root=forward_slash_storage,
        runtime_bundles_root=forward_slash_bundles,
        internal_service_token="x" * 16,
    )
    assert overridden.storage_root == Path(forward_slash_storage)
    assert overridden.runtime_bundles_root == Path(forward_slash_bundles)

    with pytest.raises(ValueError):
        ServiceSettings(storage_root="   ", internal_service_token="x" * 16)
    with pytest.raises(ValueError):
        ServiceSettings(runtime_bundles_root="   ", internal_service_token="x" * 16)


def test_loopback_host_validation_enforced_by_default() -> None:
    for valid_host in ("127.0.0.1", "::1", "localhost"):
        ServiceSettings(host=valid_host, internal_service_token="x" * 16).validate_startup()

    for invalid_host in ("0.0.0.0", "192.168.1.50", "example.com"):
        cfg = ServiceSettings(host=invalid_host, internal_service_token="x" * 16)
        with pytest.raises(RuntimeError, match="loopback"):
            cfg.validate_startup()
        with pytest.raises(RuntimeError, match="loopback"):
            with TestClient(create_app(cfg)):
                pass

    ServiceSettings(
        host="0.0.0.0",
        allow_non_loopback=True,
        internal_service_token="x" * 16,
    ).validate_startup()
