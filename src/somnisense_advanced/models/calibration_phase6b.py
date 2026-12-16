"""Phase 6B-03: Training-only post-hoc calibration procedures and reliability evaluation for DualPath."""

from __future__ import annotations

import hashlib
import hmac
import json
from dataclasses import dataclass
from pathlib import Path
from typing import Literal

import numpy as np
from sklearn.linear_model import LogisticRegression
from sklearn.preprocessing import PolynomialFeatures

from somnisense_advanced.evaluation.calibration import (
    _validate_binary_calibration_inputs,
    _validate_probs_1d,
    apply_platt_calibrator,
    fit_isotonic_calibrator,
    fit_platt_calibrator,
    probs_to_logits,
)

CalibratorKind = Literal["temperature_only", "platt", "isotonic", "cubic_logit"]


@dataclass(frozen=True)
class FittedCalibrator6B:
    """Strictly training-partition fitted probability calibrator preserving patient isolation."""

    kind: CalibratorKind
    slope: float = 1.0
    intercept: float = 0.0
    iso_x: np.ndarray | None = None
    iso_y: np.ndarray | None = None
    poly_coef: np.ndarray | None = None
    poly_intercept: float = 0.0

    def transform(self, y_prob_raw: np.ndarray) -> np.ndarray:
        """Transform raw uncalibrated model probabilities into calibrated probabilities."""
        yp = _validate_probs_1d(y_prob_raw)
        if self.kind in ("temperature_only", "platt"):
            return apply_platt_calibrator(yp, self.slope, self.intercept)
        if self.kind == "isotonic":
            if self.iso_x is None or self.iso_y is None:
                raise ValueError("Isotonic calibration knot arrays missing.")
            p_clip = np.clip(yp, 1e-6, 1.0 - 1e-6)
            return np.clip(np.interp(p_clip, self.iso_x, self.iso_y), 1e-6, 1.0 - 1e-6).astype(np.float32)
        if self.kind == "cubic_logit":
            if self.poly_coef is None:
                raise ValueError("Cubic logit coefficients missing.")
            z = probs_to_logits(yp)
            X_p = np.column_stack([z, z ** 2, z ** 3])
            out_z = np.clip(X_p @ self.poly_coef + self.poly_intercept, -30.0, 30.0)
            return (1.0 / (1.0 + np.exp(-out_z))).astype(np.float32)
        raise ValueError(f"Unknown calibrator kind: {self.kind!r}")


def fit_temperature_only_calibrator(y_true: np.ndarray, y_prob: np.ndarray) -> float:
    """Fit 1-DOF temperature scalar ``a > 0`` on logits ``sigmoid(a * z)`` strictly on train data."""
    yt, yp = _validate_binary_calibration_inputs(y_true, y_prob, require_two_classes=True)
    logits = probs_to_logits(yp).reshape(-1, 1)
    lr = LogisticRegression(C=1e6, fit_intercept=False, solver="lbfgs", max_iter=500)
    lr.fit(logits, yt)
    return float(max(0.05, lr.coef_[0][0]))


def fit_phase6b_calibrator(
    kind: CalibratorKind,
    y_true: np.ndarray,
    y_prob_raw: np.ndarray,
) -> FittedCalibrator6B:
    """Fit selected calibration procedure strictly inside outer-train calibration partitions."""
    yt, yp = _validate_binary_calibration_inputs(y_true, y_prob_raw, require_two_classes=True)
    if kind == "temperature_only":
        slope = fit_temperature_only_calibrator(yt, yp)
        return FittedCalibrator6B(kind="temperature_only", slope=slope, intercept=0.0)
    if kind == "platt":
        slope, intercept = fit_platt_calibrator(yt, yp)
        return FittedCalibrator6B(kind="platt", slope=slope, intercept=intercept)
    if kind == "isotonic":
        iso = fit_isotonic_calibrator(yt, yp)
        return FittedCalibrator6B(
            kind="isotonic",
            iso_x=np.asarray(iso.X_thresholds_, dtype=np.float64),
            iso_y=np.asarray(iso.y_thresholds_, dtype=np.float64),
        )
    if kind == "cubic_logit":
        z = probs_to_logits(yp)
        poly = PolynomialFeatures(degree=3, include_bias=False)
        X_p = poly.fit_transform(z.reshape(-1, 1))
        lr = LogisticRegression(C=1.0, solver="lbfgs", max_iter=1000)
        lr.fit(X_p, yt)
        return FittedCalibrator6B(
            kind="cubic_logit",
            poly_coef=lr.coef_[0].astype(np.float64),
            poly_intercept=float(lr.intercept_[0]),
        )
    raise ValueError(f"Unsupported calibrator kind: {kind!r}")


def compute_reliability_diagram_bins(
    y_true: np.ndarray,
    y_prob: np.ndarray,
    *,
    n_bins: int = 10,
) -> dict:
    """Compute exact 10-bin reliability table plus ECE and MCE."""
    yt = np.asarray(y_true, dtype=np.float64)
    yp = np.clip(_validate_probs_1d(y_prob), 0.0, 1.0)
    if yt.ndim != 1 or len(yt) != len(yp):
        raise ValueError("y_true and y_prob must be 1D arrays of equal length.")
    if not np.all(np.isin(yt, (0.0, 1.0))):
        raise ValueError("y_true must contain strictly binary {0, 1} labels.")
    edges = np.linspace(0.0, 1.0, n_bins + 1)
    n = float(len(yt))
    ece = 0.0
    mce = 0.0
    bins: list[dict] = []
    for i in range(n_bins):
        lo, hi = float(edges[i]), float(edges[i + 1])
        m = (yp >= lo) & (yp < hi) if i < n_bins - 1 else (yp >= lo) & (yp <= hi)
        cnt = int(np.sum(m))
        if cnt == 0:
            bins.append({"bin_idx": i, "range": [round(lo, 2), round(hi, 2)], "count": 0, "mean_pred": None, "frac_pos": None, "abs_gap": None})
            continue
        mp = float(np.mean(yp[m]))
        fp = float(np.mean(yt[m]))
        gap = abs(mp - fp)
        ece += (cnt / n) * gap
        if gap > mce:
            mce = gap
        bins.append({
            "bin_idx": i,
            "range": [round(lo, 2), round(hi, 2)],
            "count": cnt,
            "mean_pred": round(mp, 5),
            "frac_pos": round(fp, 5),
            "abs_gap": round(gap, 5),
        })
    return {"n_bins": n_bins, "ece": round(ece, 5), "mce": round(mce, 5), "bins": bins}


def save_phase6b_calibrator_json(out_path: Path, cal: FittedCalibrator6B, *, fold: int) -> str:
    """Persist fitted Phase 6B calibrator purely in JSON (zero pickle) with SHA-256 self-digest."""
    out_path = Path(out_path)
    out_path.parent.mkdir(parents=True, exist_ok=True)
    payload = {
        "schema_version": "1.0.0",
        "fold": int(fold),
        "kind": cal.kind,
        "slope": float(cal.slope),
        "intercept": float(cal.intercept),
        "iso_x": cal.iso_x.tolist() if cal.iso_x is not None else None,
        "iso_y": cal.iso_y.tolist() if cal.iso_y is not None else None,
        "poly_coef": cal.poly_coef.tolist() if cal.poly_coef is not None else None,
        "poly_intercept": float(cal.poly_intercept),
    }
    canon = json.dumps(payload, sort_keys=True, separators=(",", ":"), allow_nan=False).encode("utf-8")
    digest = hashlib.sha256(canon).hexdigest()
    wrapper = {"payload": payload, "payload_sha256": digest}
    out_path.write_text(json.dumps(wrapper, indent=2, allow_nan=False), encoding="utf-8")
    return digest


def load_phase6b_calibrator_json(path: Path) -> FittedCalibrator6B:
    """Verify SHA-256 digest and safely reload a Phase 6B pure-JSON calibrator."""
    raw_path = Path(path)
    if raw_path.is_symlink():
        raise RuntimeError(f"Refusing symlink calibrator path: {raw_path}")
    p = raw_path.resolve(strict=True)
    if not p.is_file():
        raise RuntimeError(f"Invalid calibrator path: {p}")
    wrapper = json.loads(p.read_text(encoding="utf-8"))
    if not isinstance(wrapper, dict) or "payload" not in wrapper or "payload_sha256" not in wrapper:
        raise ValueError("Malformed Phase 6B calibrator wrapper JSON.")
    payload = wrapper["payload"]
    if not isinstance(payload, dict) or payload.get("kind") not in ("temperature_only", "platt", "isotonic", "cubic_logit"):
        raise ValueError("Malformed Phase 6B calibrator payload schema or unsupported kind.")
    expected = str(wrapper["payload_sha256"])
    actual = hashlib.sha256(json.dumps(payload, sort_keys=True, separators=(",", ":"), allow_nan=False).encode("utf-8")).hexdigest()
    if not hmac.compare_digest(actual.lower(), expected.lower()):
        raise RuntimeError(f"Phase 6B calibrator SHA-256 mismatch: expected {expected}, got {actual}")
    return FittedCalibrator6B(
        kind=payload["kind"],
        slope=float(payload["slope"]),
        intercept=float(payload["intercept"]),
        iso_x=np.asarray(payload["iso_x"], dtype=np.float64) if payload["iso_x"] is not None else None,
        iso_y=np.asarray(payload["iso_y"], dtype=np.float64) if payload["iso_y"] is not None else None,
        poly_coef=np.asarray(payload["poly_coef"], dtype=np.float64) if payload["poly_coef"] is not None else None,
        poly_intercept=float(payload["poly_intercept"]),
    )
