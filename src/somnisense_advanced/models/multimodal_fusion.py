"""Strictly causal audio + SpO2 late and quality-aware gated multimodal fusion models."""

from __future__ import annotations

from dataclasses import dataclass
from typing import Optional, Sequence

import numpy as np
import torch
import torch.nn as nn
import torch.nn.functional as F

from somnisense_advanced.evaluation.calibration import probs_to_logits


# Explicitly strictly <= 30 s causal QC indicators (never > 30 s cascaded filters)
FUSION_QC_COLUMNS: tuple[str, ...] = (
    "qc_clip_frac_30s",
    "qc_zero_frac_30s",
    "qc_silent_frac_30s",
    "qc_abrupt_jump_frac_30s",
    "qc_valid_support_frac_30s",
    "db_30s_iqr_proxy",
    "spo2_causal_30s_valid_frac",
)


def safe_masked_logits(
    probs: np.ndarray,
    avail_mask: np.ndarray,
    *,
    eps: float = 1e-6,
) -> np.ndarray:
    """Convert probabilities to logits, forcing neutral ``0.0`` whenever modality is unavailable."""
    p = np.asarray(probs, dtype=np.float64)
    m = np.asarray(avail_mask, dtype=np.float64) > 0.5
    if p.ndim != 1 or p.shape != m.shape:
        raise ValueError("probs and avail_mask must be 1D arrays of equal length.")
    if np.any(m & (~np.isfinite(p))):
        raise ValueError("Available modality positions must contain only finite probabilities.")
    safe_p = np.where(m, np.clip(p, eps, 1.0 - eps), 0.5)
    logits = np.log(safe_p / (1.0 - safe_p))
    return np.where(m, logits, 0.0).astype(np.float32)


def validate_fusion_targets(y_true: np.ndarray) -> np.ndarray:
    """Validate strictly binary ``{0, 1}`` training/evaluation targets (mask -1 IGNORE first)."""
    yt = np.asarray(y_true)
    if yt.ndim != 1 or yt.size == 0:
        raise ValueError("y_true must be a non-empty 1D array.")
    if not np.all(np.isin(yt, (0, 1))):
        raise ValueError("y_true must contain strictly binary {0, 1} targets (mask -1 IGNORE first).")
    return yt.astype(np.int64)


def verify_nested_folds_disjoint(
    all_pids: Sequence[str],
    outer_folds: Sequence[tuple[Sequence[str], Sequence[str]]],
    inner_folds_by_outer: Sequence[Sequence[tuple[Sequence[str], Sequence[str]]]],
) -> None:
    """Verify complete patient-level disjointness across nested outer and inner partitions."""
    all_set = set(all_pids)
    if len(outer_folds) != len(inner_folds_by_outer):
        raise ValueError("Mismatch between outer_folds and inner_folds_by_outer lengths.")

    seen_outer_test: list[str] = []
    for k, ((tr_out, te_out), inner_list) in enumerate(zip(outer_folds, inner_folds_by_outer)):
        s_tr, s_te = set(tr_out), set(te_out)
        if not s_tr.isdisjoint(s_te):
            raise RuntimeError(f"Outer fold {k} leaks patients between train and test: {s_tr & s_te}")
        if (s_tr | s_te) != all_set:
            raise RuntimeError(f"Outer fold {k} does not cover exact cohort patient set.")
        seen_outer_test.extend(te_out)

        seen_inner_val: list[str] = []
        for j, (fit_in, val_in) in enumerate(inner_list):
            s_fit, s_val = set(fit_in), set(val_in)
            if not s_fit.isdisjoint(s_val):
                raise RuntimeError(f"Outer {k} inner {j} leaks fit vs val: {s_fit & s_val}")
            if not s_te.isdisjoint(s_fit | s_val):
                raise RuntimeError(f"Outer {k} inner {j} exposes outer test patients inside inner pool.")
            if (s_fit | s_val) != s_tr:
                raise RuntimeError(f"Outer {k} inner {j} does not match exact outer train patients.")
            seen_inner_val.extend(val_in)

        if sorted(seen_inner_val) != sorted(tr_out):
            raise RuntimeError(f"Outer fold {k} inner OOF partitions do not cover each train patient exactly once.")

    if sorted(seen_outer_test) != sorted(all_pids):
        raise RuntimeError("Outer test partitions do not cover each cohort patient exactly once.")


def _sanitize_qc_matrix(
    qc_matrix: np.ndarray,
    *,
    n_samples: int,
    expected_cols: Optional[int] = None,
) -> np.ndarray:
    """Validate 2D QC feature shape and neutralize NaN/inf entries."""
    qm = np.asarray(qc_matrix, dtype=np.float32)
    if qm.ndim != 2:
        raise ValueError(f"qc_matrix must be 2D; got {qm.ndim}D array.")
    if qm.shape[0] != n_samples:
        raise ValueError("qc_matrix length mismatch with probability arrays.")
    if expected_cols is not None and qm.shape[1] != expected_cols:
        raise ValueError(f"qc_matrix expected {expected_cols} columns; got {qm.shape[1]}.")
    if not np.all(np.isfinite(qm)):
        qm = np.nan_to_num(qm, nan=0.0, posinf=0.0, neginf=0.0)
    return qm.astype(np.float32, copy=False)


def build_fusion_tabular_features(
    *,
    p_phys: np.ndarray,
    p_audio: np.ndarray,
    phys_mask: np.ndarray,
    audio_mask: np.ndarray,
    qc_matrix: Optional[np.ndarray] = None,
) -> np.ndarray:
    """Construct leakage-free tabular features for candidate logistic/tree late-fusion heads."""
    zp = safe_masked_logits(p_phys, phys_mask)
    za = safe_masked_logits(p_audio, audio_mask)
    mp = (np.asarray(phys_mask, dtype=np.float32) > 0.5).astype(np.float32)
    ma = (np.asarray(audio_mask, dtype=np.float32) > 0.5).astype(np.float32)
    both = mp * ma
    base = np.column_stack([zp, za, mp, ma, both, zp * za * both]).astype(np.float32)
    if qc_matrix is None:
        return base
    qm = _sanitize_qc_matrix(qc_matrix, n_samples=len(zp))
    return np.hstack([base, qm]).astype(np.float32)


class QualityAwareGatedFusion(nn.Module):
    """Interpretable positive-gate additive logit fusion with explicit availability masking.

    ``logit_fused = bias + g_phys(qc) * (m_phys * z_phys) + g_aud(qc) * (m_aud * z_aud)``
    where ``g_m(qc) = softplus(bias_m + w_m^T qc_std) * m_m`` is strictly non-negative when present
    and identically ``0.0`` when unavailable.
    """

    def __init__(self, n_qc_features: int) -> None:
        super().__init__()
        self.n_qc_features = int(n_qc_features)
        self.out_bias = nn.Parameter(torch.zeros(1))
        self.phys_bias = nn.Parameter(torch.tensor([0.55]))  # softplus(0.55) ~ 1.00 initial gain
        self.aud_bias = nn.Parameter(torch.tensor([0.55]))
        self.phys_gate = nn.Linear(n_qc_features, 1, bias=False) if n_qc_features > 0 else None
        self.aud_gate = nn.Linear(n_qc_features, 1, bias=False) if n_qc_features > 0 else None
        if self.phys_gate is not None:
            nn.init.zeros_(self.phys_gate.weight)
        if self.aud_gate is not None:
            nn.init.zeros_(self.aud_gate.weight)

    def gates(
        self,
        qc_std: torch.Tensor,
        m_phys: torch.Tensor,
        m_aud: torch.Tensor,
    ) -> tuple[torch.Tensor, torch.Tensor]:
        p_raw = self.phys_bias + (self.phys_gate(qc_std).squeeze(-1) if self.phys_gate is not None else 0.0)
        a_raw = self.aud_bias + (self.aud_gate(qc_std).squeeze(-1) if self.aud_gate is not None else 0.0)
        gp = F.softplus(p_raw) * m_phys
        ga = F.softplus(a_raw) * m_aud
        return gp, ga

    def forward(
        self,
        z_phys: torch.Tensor,
        z_aud: torch.Tensor,
        m_phys: torch.Tensor,
        m_aud: torch.Tensor,
        qc_std: torch.Tensor,
    ) -> torch.Tensor:
        gp, ga = self.gates(qc_std, m_phys, m_aud)
        return self.out_bias + gp * (m_phys * z_phys) + ga * (m_aud * z_aud)


@dataclass
class FittedQualityGateFusion:
    """Self-contained outer-train fitted quality-aware gate with train-only QC scaler."""

    model_state: dict[str, torch.Tensor]
    n_qc: int
    qc_mean: np.ndarray
    qc_std: np.ndarray

    def predict_proba_and_gates(
        self,
        *,
        p_phys: np.ndarray,
        p_audio: np.ndarray,
        phys_mask: np.ndarray,
        audio_mask: np.ndarray,
        qc_matrix: np.ndarray,
    ) -> tuple[np.ndarray, np.ndarray, np.ndarray]:
        zp = safe_masked_logits(p_phys, phys_mask)
        za = safe_masked_logits(p_audio, audio_mask)
        mp = (np.asarray(phys_mask, dtype=np.float32) > 0.5).astype(np.float32)
        ma = (np.asarray(audio_mask, dtype=np.float32) > 0.5).astype(np.float32)
        qm = _sanitize_qc_matrix(qc_matrix, n_samples=len(zp), expected_cols=self.n_qc)
        qc_norm = ((qm - self.qc_mean[None, :]) / self.qc_std[None, :]).clip(-6.0, 6.0)

        net = QualityAwareGatedFusion(self.n_qc)
        net.load_state_dict(self.model_state)
        net.eval()
        with torch.no_grad():
            tzp = torch.from_numpy(zp)
            tza = torch.from_numpy(za)
            tmp = torch.from_numpy(mp)
            tma = torch.from_numpy(ma)
            tqc = torch.from_numpy(qc_norm)
            logits = net(tzp, tza, tmp, tma, tqc)
            probs = torch.sigmoid(logits).numpy().astype(np.float32)
            gp, ga = net.gates(tqc, tmp, tma)
        return probs, gp.numpy().astype(np.float32), ga.numpy().astype(np.float32)


def fit_quality_aware_gated_fusion(
    *,
    y_true: np.ndarray,
    p_phys: np.ndarray,
    p_audio: np.ndarray,
    phys_mask: np.ndarray,
    audio_mask: np.ndarray,
    qc_matrix: np.ndarray,
    qc_names: Sequence[str] = FUSION_QC_COLUMNS,
    use_modality_dropout: bool = False,
    weight_decay: float = 1e-2,
    epochs: int = 40,
    batch_size: int = 2048,
    lr: float = 0.03,
    seed: int = 42,
) -> FittedQualityGateFusion:
    """Fit L2-regularized Quality-Aware Gated Fusion strictly on training data."""
    yt = validate_fusion_targets(y_true)
    zp = safe_masked_logits(p_phys, phys_mask)
    za = safe_masked_logits(p_audio, audio_mask)
    mp = (np.asarray(phys_mask, dtype=np.float32) > 0.5).astype(np.float32)
    ma = (np.asarray(audio_mask, dtype=np.float32) > 0.5).astype(np.float32)
    qm = _sanitize_qc_matrix(qc_matrix, n_samples=len(yt))

    qc_mean = np.mean(qm, axis=0).astype(np.float32)
    qc_std = np.maximum(np.std(qm, axis=0), 1e-3).astype(np.float32)

    qc_idx = {name: i for i, name in enumerate(qc_names)}
    silent_i = qc_idx.get("qc_silent_frac_30s")
    clip_i = qc_idx.get("qc_clip_frac_30s")
    asup_i = qc_idx.get("qc_valid_support_frac_30s")
    ssup_i = qc_idx.get("spo2_causal_30s_valid_frac")

    torch.manual_seed(seed)
    rng = np.random.default_rng(seed)
    net = QualityAwareGatedFusion(qm.shape[1])
    # Regularize gate weights heavily while keeping intercepts minimally regularized
    opt = torch.optim.AdamW(
        [
            {"params": [net.out_bias, net.phys_bias, net.aud_bias], "weight_decay": 1e-4},
            {
                "params": ([net.phys_gate.weight] if net.phys_gate is not None else [])
                + ([net.aud_gate.weight] if net.aud_gate is not None else []),
                "weight_decay": weight_decay,
            },
        ],
        lr=lr,
    )

    n = len(yt)
    yf = yt.astype(np.float32)
    net.train()
    for _ in range(epochs):
        perm = rng.permutation(n)
        for s in range(0, n, batch_size):
            idx = perm[s : s + batch_size]
            bzp = zp[idx].copy()
            bza = za[idx].copy()
            bmp = mp[idx].copy()
            bma = ma[idx].copy()
            bqc = qm[idx].copy()

            if use_modality_dropout:
                u = rng.random(len(idx))
                # 15% drop audio, 15% drop SpO2, 10% synthetic audio degradation (strictly label-independent)
                drop_a = u < 0.15
                drop_p = (u >= 0.15) & (u < 0.30)
                deg_a = (u >= 0.30) & (u < 0.40)

                bma[drop_a] = 0.0
                bza[drop_a] = 0.0
                if asup_i is not None:
                    bqc[drop_a, asup_i] = 0.0

                bmp[drop_p] = 0.0
                bzp[drop_p] = 0.0
                if ssup_i is not None:
                    bqc[drop_p, ssup_i] = 0.0

                bza[deg_a] = 0.25 * bza[deg_a] + rng.normal(0.0, 0.35, size=int(np.sum(deg_a))).astype(np.float32)
                if silent_i is not None:
                    bqc[deg_a, silent_i] = np.clip(bqc[deg_a, silent_i] + 0.35, 0.0, 1.0)
                if clip_i is not None:
                    bqc[deg_a, clip_i] = np.clip(bqc[deg_a, clip_i] + 0.05, 0.0, 1.0)

            bqc_norm = ((bqc - qc_mean[None, :]) / qc_std[None, :]).clip(-6.0, 6.0).astype(np.float32)
            opt.zero_grad()
            logits = net(
                torch.from_numpy(bzp),
                torch.from_numpy(bza),
                torch.from_numpy(bmp),
                torch.from_numpy(bma),
                torch.from_numpy(bqc_norm),
            )
            loss = F.binary_cross_entropy_with_logits(logits, torch.from_numpy(yf[idx]))
            loss.backward()
            opt.step()

    net.eval()
    return FittedQualityGateFusion(
        model_state={k: v.detach().cpu().clone() for k, v in net.state_dict().items()},
        n_qc=qm.shape[1],
        qc_mean=qc_mean,
        qc_std=qc_std,
    )


def summarize_probs_logit_shift_check(p_a: np.ndarray, p_b: np.ndarray) -> float:
    """Diagnostic correlation between modality logits on clean shared indices."""
    za = probs_to_logits(p_a)
    zb = probs_to_logits(p_b)
    if np.std(za) < 1e-9 or np.std(zb) < 1e-9:
        return 0.0
    return float(np.corrcoef(za, zb)[0, 1])
