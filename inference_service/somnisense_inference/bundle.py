"""Runtime model bundle manifest verification without unverified pickle/torch execution."""

from __future__ import annotations

import hashlib
import hmac
import json
from dataclasses import dataclass
from pathlib import Path
from typing import Any

from somnisense_advanced.models.multimodal_fusion import FUSION_QC_COLUMNS
from somnisense_inference.security import (
    InternalSecurityError,
    compute_file_sha256,
    normalize_sha256,
    resolve_contained_path,
    verify_file_sha256,
)

REQUIRED_MANIFEST_KEYS = (
    "schema_version",
    "bundle_id",
    "bundle_version",
    "architecture",
    "qualification_status",
    "active_for_research",
    "runtime_inference_enabled",
    "preprocessing_version",
    "physiological_input",
    "audio_input",
    "fusion_qc_columns",
    "quality_rule_profiles",
    "calibration_policy",
    "aggregation_policy",
    "operating_regimes",
    "sync_contract",
    "artifacts",
    "fold_pipelines",
    "bundle_sha256",
    "environment",
    "non_clinical_disclaimer",
)


def compute_bundle_commitment_sha256(artifacts: list[dict[str, Any]]) -> str:
    """Deterministic SHA-256 over sorted (relative_path, sha256) pairs across all bundle files."""
    pairs = sorted((str(a["relative_path"]), str(a["sha256"]).lower()) for a in artifacts)
    canon = json.dumps(pairs, separators=(",", ":"), allow_nan=False).encode("utf-8")
    return hashlib.sha256(canon).hexdigest()


@dataclass(frozen=True)
class BundleVerificationSummary:
    """Verified metadata returned by health/bundle endpoints (never exposes host paths)."""

    bundle_id: str
    bundle_version: str
    bundle_sha256: str
    qualification_status: str
    active_for_research: bool
    runtime_inference_enabled: bool
    artifact_count: int
    manifest_verified: bool
    verification_error: str | None = None


def load_verified_bundle_manifest(bundles_root: Path, bundle_id: str) -> tuple[BundleVerificationSummary, Path, dict[str, Any]]:
    """Strictly verify bundle_manifest.json, every artifact SHA-256, and cross-file pairings, returning (summary, bundle_dir, manifest)."""
    if not bundle_id or "/" in bundle_id or "\\" in bundle_id or ".." in bundle_id:
        raise InternalSecurityError(400, "INVALID_BUNDLE_ID", "Invalid runtime bundle identifier.")

    manifest_key = f"{bundle_id}/bundle_manifest.json"
    manifest_path = resolve_contained_path(bundles_root, manifest_key, must_exist=True, forbid_staging=True)
    bundle_dir = manifest_path.parent

    try:
        manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    except Exception as exc:
        raise InternalSecurityError(500, "BUNDLE_MANIFEST_CORRUPT", "Malformed bundle_manifest.json.") from exc

    if not isinstance(manifest, dict):
        raise InternalSecurityError(500, "BUNDLE_MANIFEST_CORRUPT", "bundle_manifest.json must be a JSON object.")

    for req_key in REQUIRED_MANIFEST_KEYS:
        if req_key not in manifest:
            raise InternalSecurityError(500, "BUNDLE_MANIFEST_INVALID", f"Missing required manifest field: {req_key}")

    if manifest["bundle_id"] != bundle_id:
        raise InternalSecurityError(500, "BUNDLE_ID_MISMATCH", "Manifest bundle_id does not match directory.")

    if not isinstance(manifest["fusion_qc_columns"], list) or tuple(manifest["fusion_qc_columns"]) != FUSION_QC_COLUMNS:
        raise InternalSecurityError(
            500,
            "BUNDLE_QC_COLUMN_MISMATCH",
            "Manifest fusion_qc_columns does not match FUSION_QC_COLUMNS contract.",
        )

    artifacts = manifest["artifacts"]
    if not isinstance(artifacts, list) or not artifacts:
        raise InternalSecurityError(500, "BUNDLE_MANIFEST_INVALID", "Manifest artifacts list must be non-empty.")

    try:
        verified_digests: dict[str, str] = {}
        for entry in artifacts:
            if not isinstance(entry, dict):
                raise InternalSecurityError(500, "BUNDLE_MANIFEST_INVALID", "Malformed artifact entry.")
            rel_path = str(entry["relative_path"])
            if rel_path in verified_digests:
                raise InternalSecurityError(500, "BUNDLE_MANIFEST_INVALID", f"Duplicate artifact entry: {rel_path}")
            exp_sha = normalize_sha256(str(entry["sha256"]), label=rel_path)
            exp_size = int(entry["byte_size"])
            if rel_path.lower().endswith((".pkl", ".pickle", ".joblib")):
                raise InternalSecurityError(500, "PICKLE_ARTIFACT_FORBIDDEN", f"Pickle artifact forbidden: {rel_path}")

            art_path = resolve_contained_path(bundle_dir, rel_path, must_exist=True, forbid_staging=True)
            if art_path.stat().st_size != exp_size:
                raise InternalSecurityError(500, "ARTIFACT_SIZE_MISMATCH", f"Byte size mismatch for {rel_path}.")
            verified_digests[rel_path] = verify_file_sha256(art_path, exp_sha, label=rel_path)

        expected_bundle_sha = normalize_sha256(str(manifest["bundle_sha256"]), label="bundle_sha256")
        actual_bundle_sha = compute_bundle_commitment_sha256(artifacts)
        if not hmac.compare_digest(actual_bundle_sha, expected_bundle_sha):
            raise InternalSecurityError(500, "BUNDLE_COMMITMENT_MISMATCH", "Overall bundle_sha256 commitment mismatch.")

        # Cross-check intra-JSON digests AND ensure all referenced metadata JSONs belong to verified_digests
        def _require_verified_entry(rel: str) -> Path:
            if rel not in verified_digests:
                raise InternalSecurityError(
                    500, "BUNDLE_PAIRING_MISMATCH", f"Referenced bundle file missing from artifacts digest list: {rel}"
                )
            return resolve_contained_path(bundle_dir, rel, must_exist=True, forbid_staging=True)

        phys_in = manifest["physiological_input"]
        phys_meta_rel = str(phys_in["manifest_path"])
        phys_weights_rel = str(phys_in["weights_path"])
        _require_verified_entry(phys_weights_rel)
        phys_meta = json.loads(_require_verified_entry(phys_meta_rel).read_text(encoding="utf-8"))
        if not hmac.compare_digest(
            str(phys_meta["weights_sha256"]).lower(), verified_digests[phys_weights_rel].lower()
        ):
            raise InternalSecurityError(500, "BUNDLE_PAIRING_MISMATCH", "P4B-02 weights_sha256 mismatch.")

        folds = manifest["fold_pipelines"]
        if not isinstance(folds, list) or len(folds) != 4:
            raise InternalSecurityError(500, "BUNDLE_MANIFEST_INVALID", "Expected exactly 4 fold pipelines.")

        seen_apsaa_pids: set[str] = set()
        for expected_idx, fold_cfg in enumerate(folds):
            if not isinstance(fold_cfg, dict) or int(fold_cfg["fold"]) != expected_idx:
                raise InternalSecurityError(
                    500, "BUNDLE_PAIRING_MISMATCH", f"Invalid or out-of-order fold pipeline at index {expected_idx}."
                )
            for pid in fold_cfg.get("test_apsaa_pids", []):
                pid_str = str(pid)
                if pid_str in seen_apsaa_pids:
                    raise InternalSecurityError(
                        500, "BUNDLE_PAIRING_MISMATCH", f"Duplicate APSAA fold assignment for {pid_str}."
                    )
                seen_apsaa_pids.add(pid_str)

            aud_norm_rel = str(fold_cfg["audio_norm_and_cal_path"])
            aud_meta = json.loads(_require_verified_entry(aud_norm_rel).read_text(encoding="utf-8"))
            aud_w_rel = str(fold_cfg["audio_weights_path"])
            _require_verified_entry(aud_w_rel)
            if not hmac.compare_digest(str(aud_meta["weights_sha256"]).lower(), verified_digests[aud_w_rel].lower()):
                raise InternalSecurityError(
                    500, "BUNDLE_PAIRING_MISMATCH", f"Audio weights_sha256 mismatch on fold {expected_idx}."
                )

            fus_meta_rel = str(fold_cfg["fusion_meta_path"])
            fus_meta = json.loads(_require_verified_entry(fus_meta_rel).read_text(encoding="utf-8"))
            gate_w_rel = str(fold_cfg["bounded_gate_weights_path"])
            dual_w_rel = str(fold_cfg["dual_path_weights_path"])
            _require_verified_entry(gate_w_rel)
            _require_verified_entry(dual_w_rel)
            if not hmac.compare_digest(
                str(fus_meta["checksums"]["bounded_gate_sha256"]).lower(), verified_digests[gate_w_rel].lower()
            ) or not hmac.compare_digest(
                str(fus_meta["checksums"]["dual_path_sha256"]).lower(), verified_digests[dual_w_rel].lower()
            ):
                raise InternalSecurityError(
                    500, "BUNDLE_PAIRING_MISMATCH", f"Fusion checkpoint checksum mismatch on fold {expected_idx}."
                )

            cal_rel = str(fold_cfg["calibrator_path"])
            cal_wrapper = json.loads(_require_verified_entry(cal_rel).read_text(encoding="utf-8"))
            cal_payload = cal_wrapper["payload"]
            if int(cal_payload["fold"]) != expected_idx:
                raise InternalSecurityError(
                    500, "BUNDLE_PAIRING_MISMATCH", f"Calibrator fold index mismatch on fold {expected_idx}."
                )
            actual_payload_sha = hashlib.sha256(
                json.dumps(cal_payload, sort_keys=True, separators=(",", ":"), allow_nan=False).encode("utf-8")
            ).hexdigest()
            if not hmac.compare_digest(actual_payload_sha, str(cal_wrapper["payload_sha256"]).lower()):
                raise InternalSecurityError(
                    500, "BUNDLE_PAIRING_MISMATCH", f"Calibrator payload_sha256 mismatch on fold {expected_idx}."
                )
            if not hmac.compare_digest(
                str(cal_wrapper["payload_sha256"]).lower(), str(fold_cfg["calibrator_payload_sha256"]).lower()
            ):
                raise InternalSecurityError(
                    500, "BUNDLE_PAIRING_MISMATCH", f"Manifest calibrator digest mismatch on fold {expected_idx}."
                )
    except InternalSecurityError:
        raise
    except (KeyError, TypeError, ValueError, json.JSONDecodeError) as exc:
        raise InternalSecurityError(500, "BUNDLE_MANIFEST_INVALID", f"Invalid runtime bundle structure: {type(exc).__name__}") from exc

    summary = BundleVerificationSummary(
        bundle_id=str(manifest["bundle_id"]),
        bundle_version=str(manifest["bundle_version"]),
        bundle_sha256=actual_bundle_sha,
        qualification_status=str(manifest["qualification_status"]),
        active_for_research=bool(manifest["active_for_research"]),
        runtime_inference_enabled=bool(manifest["runtime_inference_enabled"]),
        artifact_count=len(artifacts),
        manifest_verified=True,
        verification_error=None,
    )
    return summary, bundle_dir, manifest


def verify_runtime_bundle(bundles_root: Path, bundle_id: str) -> BundleVerificationSummary:
    """Strictly verify bundle_manifest.json, every artifact SHA-256, and cross-file pairings."""
    summary, _, _ = load_verified_bundle_manifest(bundles_root, bundle_id)
    return summary
