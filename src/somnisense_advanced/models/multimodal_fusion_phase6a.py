"""Phase 6A strictly causal bounded quality-gate, hard-clipping safety, abstention, and boundary-preserving fusion."""

from __future__ import annotations

import hashlib
import hmac
import json
import math
from dataclasses import dataclass
from pathlib import Path
from typing import Optional, Sequence

import numpy as np
import torch
import torch.nn as nn
import torch.nn.functional as F

from somnisense_advanced.models.causal_temporal import CausalConv1d
from somnisense_advanced.models.multimodal_fusion import (
    FUSION_QC_COLUMNS,
    _sanitize_qc_matrix,
    safe_masked_logits,
    validate_fusion_targets,
)


def _validate_norm_stats(qc_mean: np.ndarray, qc_std: np.ndarray, n_qc: int) -> tuple[np.ndarray, np.ndarray]:
    """Validate finite, positive QC normalization statistics."""
    qm = np.asarray(qc_mean, dtype=np.float32)
    qs = np.asarray(qc_std, dtype=np.float32)
    if qm.ndim != 1 or qs.ndim != 1 or qm.shape[0] != n_qc or qs.shape[0] != n_qc:
        raise ValueError(f"Normalization stats must be 1D of length {n_qc}; got {qm.shape} and {qs.shape}.")
    if not (np.all(np.isfinite(qm)) and np.all(np.isfinite(qs))):
        raise ValueError("Normalization stats must contain only finite values.")
    if np.any(qs <= 0.0):
        raise ValueError("Normalization std must be strictly positive.")
    return qm, qs


def apply_hard_safety_masks(
    *,
    phys_mask: np.ndarray,
    audio_mask: np.ndarray,
    qc_matrix: np.ndarray,
    qc_names: Sequence[str] = FUSION_QC_COLUMNS,
    clip_threshold: float = 0.01,
    min_audio_support: Optional[float] = None,
    min_phys_support: Optional[float] = None,
) -> tuple[np.ndarray, np.ndarray, np.ndarray]:
    """Apply hard quality-based safety gating and sanitize QC matrix.

    Enforces:
    - ``qc_clip_frac_30s >= clip_threshold`` (default ``0.01``) or non-finite clip rate
      sets ``audio_mask_effective = 0.0`` so corrupted clipped audio contributes strictly zero.
    - Non-finite QC entries (NaN / ±inf) are replaced with ``0.0`` after safety masking.
    - Optional minimum causal support thresholds map low-support windows cleanly to ``0.0``.
    """
    mp_in = np.asarray(phys_mask, dtype=np.float32)
    ma_in = np.asarray(audio_mask, dtype=np.float32)
    if mp_in.ndim != 1 or ma_in.ndim != 1 or mp_in.shape != ma_in.shape:
        raise ValueError("phys_mask and audio_mask must be 1D arrays of equal length.")
    n = mp_in.shape[0]
    raw_qc = np.asarray(qc_matrix, dtype=np.float32)
    if raw_qc.ndim != 2 or raw_qc.shape[0] != n or raw_qc.shape[1] != len(qc_names):
        raise ValueError(f"qc_matrix must have shape ({n}, {len(qc_names)}); got {raw_qc.shape}.")

    mp_eff = (np.isfinite(mp_in) & (mp_in > 0.5)).astype(np.float32)
    ma_eff = (np.isfinite(ma_in) & (ma_in > 0.5)).astype(np.float32)

    qc_idx = {name: i for i, name in enumerate(qc_names)}
    if "qc_clip_frac_30s" in qc_idx:
        c_col = raw_qc[:, qc_idx["qc_clip_frac_30s"]]
        # Non-finite or excessive clipping strictly disables the audio branch
        unsafe_clip = (~np.isfinite(c_col)) | (c_col >= float(clip_threshold))
        ma_eff = np.where(unsafe_clip, 0.0, ma_eff).astype(np.float32)

    if min_audio_support is not None and "qc_valid_support_frac_30s" in qc_idx:
        sup_a = raw_qc[:, qc_idx["qc_valid_support_frac_30s"]]
        unsafe_sup_a = (~np.isfinite(sup_a)) | (sup_a < float(min_audio_support))
        ma_eff = np.where(unsafe_sup_a, 0.0, ma_eff).astype(np.float32)

    if min_phys_support is not None and "spo2_causal_30s_valid_frac" in qc_idx:
        sup_p = raw_qc[:, qc_idx["spo2_causal_30s_valid_frac"]]
        unsafe_sup_p = (~np.isfinite(sup_p)) | (sup_p < float(min_phys_support))
        mp_eff = np.where(unsafe_sup_p, 0.0, mp_eff).astype(np.float32)

    qm_clean = _sanitize_qc_matrix(raw_qc, n_samples=n, expected_cols=len(qc_names))
    return mp_eff, ma_eff, qm_clean


@dataclass(frozen=True)
class FusionPredictionOutput:
    """Hardened fusion output preserving explicit abstention when all modalities lack support."""

    probs_abstain: np.ndarray  # float32 [N], np.nan wherever abstain_mask is True
    probs_filled: np.ndarray  # float32 [N], 0.5 only where abstain_mask is True
    valid_pred_mask: np.ndarray  # bool [N]
    abstain_mask: np.ndarray  # bool [N]
    gate_phys: np.ndarray  # float32 [N], strictly in [0.0, g_max]
    gate_audio: np.ndarray  # float32 [N], strictly in [0.0, g_max], exact 0.0 when audio masked
    phys_mask_effective: np.ndarray  # float32 [N]
    audio_mask_effective: np.ndarray  # float32 [N]
    logits_raw: np.ndarray  # float32 [N], 0.0 where abstain_mask is True


class BoundedQualityGateFusion(nn.Module):
    """Strictly bounded positive-gate fusion with availability masking.

    ``g_m(qc) = g_max * sigmoid(bias_m + W_m^T qc_std) * m_m``
    ensuring ``0.0 <= g_m <= g_max`` under all finite inputs and ``g_m == 0.0`` when masked.
    """

    def __init__(self, n_qc_features: int, g_max: float = 2.0) -> None:
        super().__init__()
        if not math.isfinite(g_max) or g_max <= 0.0:
            raise ValueError(f"g_max must be finite and positive; got {g_max}.")
        self.n_qc_features = int(n_qc_features)
        self.g_max = float(g_max)
        self.out_bias = nn.Parameter(torch.zeros(1))
        # bias=0.0 -> initial sigmoid(0) * g_max = 0.5 * 2.0 = 1.0 balanced initial gain
        self.phys_bias = nn.Parameter(torch.zeros(1))
        self.aud_bias = nn.Parameter(torch.zeros(1))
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
        gp = (self.g_max * torch.sigmoid(p_raw)) * m_phys
        ga = (self.g_max * torch.sigmoid(a_raw)) * m_aud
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
class FittedBoundedQualityGateFusion:
    """Self-contained hardened bounded quality-gate fusion artifact."""

    model_state: dict[str, torch.Tensor]
    n_qc: int
    qc_mean: np.ndarray
    qc_std: np.ndarray
    qc_names: tuple[str, ...] = FUSION_QC_COLUMNS
    g_max: float = 2.0
    clip_threshold: float = 0.01

    def __post_init__(self) -> None:
        if len(self.qc_names) != self.n_qc:
            raise ValueError(f"qc_names length {len(self.qc_names)} != n_qc {self.n_qc}.")
        self.qc_mean, self.qc_std = _validate_norm_stats(self.qc_mean, self.qc_std, self.n_qc)
        if not math.isfinite(self.g_max) or self.g_max <= 0.0:
            raise ValueError("g_max must be finite and positive.")

    def predict_safe(
        self,
        *,
        p_phys: np.ndarray,
        p_audio: np.ndarray,
        phys_mask: np.ndarray,
        audio_mask: np.ndarray,
        qc_matrix: np.ndarray,
        min_audio_support: Optional[float] = None,
        min_phys_support: Optional[float] = None,
        clip_threshold: Optional[float] = None,
    ) -> FusionPredictionOutput:
        """Predict fusion probabilities with hard clipping mask, bounded gates, and explicit abstention."""
        p_p_arr = np.asarray(p_phys, dtype=np.float32)
        p_a_arr = np.asarray(p_audio, dtype=np.float32)
        if p_p_arr.ndim != 1 or p_a_arr.ndim != 1 or p_p_arr.shape != p_a_arr.shape:
            raise ValueError("p_phys and p_audio must be 1D arrays of equal length.")
        n = p_p_arr.shape[0]
        if n == 0:
            mp_in = np.asarray(phys_mask, dtype=np.float32)
            ma_in = np.asarray(audio_mask, dtype=np.float32)
            if mp_in.ndim != 1 or ma_in.ndim != 1 or mp_in.shape != (0,) or ma_in.shape != (0,):
                raise ValueError("phys_mask and audio_mask must be empty 1D arrays when p_phys/p_audio are empty.")
            _sanitize_qc_matrix(qc_matrix, n_samples=0, expected_cols=self.n_qc)
            empty_f = np.zeros(0, dtype=np.float32)
            empty_b = np.zeros(0, dtype=bool)
            return FusionPredictionOutput(
                probs_abstain=empty_f.copy(),
                probs_filled=empty_f.copy(),
                valid_pred_mask=empty_b.copy(),
                abstain_mask=empty_b.copy(),
                gate_phys=empty_f.copy(),
                gate_audio=empty_f.copy(),
                phys_mask_effective=empty_f.copy(),
                audio_mask_effective=empty_f.copy(),
                logits_raw=empty_f.copy(),
            )

        c_thr = self.clip_threshold if clip_threshold is None else float(clip_threshold)
        mp_eff, ma_eff, qm = apply_hard_safety_masks(
            phys_mask=phys_mask,
            audio_mask=audio_mask,
            qc_matrix=qc_matrix,
            qc_names=self.qc_names,
            clip_threshold=c_thr,
            min_audio_support=min_audio_support,
            min_phys_support=min_phys_support,
        )
        zp = safe_masked_logits(p_p_arr, mp_eff)
        za = safe_masked_logits(p_a_arr, ma_eff)
        qc_norm = np.clip((qm - self.qc_mean[None, :]) / self.qc_std[None, :], -6.0, 6.0).astype(np.float32)

        net = BoundedQualityGateFusion(self.n_qc, g_max=self.g_max)
        net.load_state_dict(self.model_state)
        net.eval()
        with torch.no_grad():
            tzp = torch.from_numpy(zp)
            tza = torch.from_numpy(za)
            tmp = torch.from_numpy(mp_eff)
            tma = torch.from_numpy(ma_eff)
            tqc = torch.from_numpy(qc_norm)
            logits_t = net(tzp, tza, tmp, tma, tqc)
            gp_t, ga_t = net.gates(tqc, tmp, tma)
            probs_t = torch.sigmoid(logits_t)

        valid_pred = (mp_eff > 0.5) | (ma_eff > 0.5)
        abstain = ~valid_pred
        logits_np = np.where(valid_pred, logits_t.numpy(), 0.0).astype(np.float32)
        probs_filled = np.where(valid_pred, probs_t.numpy(), 0.5).astype(np.float32)
        probs_abstain = np.where(valid_pred, probs_t.numpy(), np.nan).astype(np.float32)

        return FusionPredictionOutput(
            probs_abstain=probs_abstain,
            probs_filled=probs_filled,
            valid_pred_mask=valid_pred,
            abstain_mask=abstain,
            gate_phys=gp_t.numpy().astype(np.float32),
            gate_audio=ga_t.numpy().astype(np.float32),
            phys_mask_effective=mp_eff,
            audio_mask_effective=ma_eff,
            logits_raw=logits_np,
        )


def fit_bounded_quality_gate_fusion(
    *,
    y_true: np.ndarray,
    p_phys: np.ndarray,
    p_audio: np.ndarray,
    phys_mask: np.ndarray,
    audio_mask: np.ndarray,
    qc_matrix: np.ndarray,
    qc_names: Sequence[str] = FUSION_QC_COLUMNS,
    g_max: float = 2.0,
    clip_threshold: float = 0.01,
    use_modality_dropout: bool = True,
    weight_decay: float = 0.05,
    epochs: int = 45,
    batch_size: int = 2048,
    lr: float = 0.03,
    seed: int = 42,
) -> FittedBoundedQualityGateFusion:
    """Fit L2-regularized Bounded Quality-Gate Fusion strictly on outer-train samples."""
    yt = validate_fusion_targets(y_true)
    mp_eff, ma_eff, qm = apply_hard_safety_masks(
        phys_mask=phys_mask,
        audio_mask=audio_mask,
        qc_matrix=qc_matrix,
        qc_names=qc_names,
        clip_threshold=clip_threshold,
    )
    zp = safe_masked_logits(p_phys, mp_eff)
    za = safe_masked_logits(p_audio, ma_eff)

    qc_mean = np.mean(qm, axis=0).astype(np.float32)
    qc_std = np.maximum(np.std(qm, axis=0), 1e-3).astype(np.float32)
    _validate_norm_stats(qc_mean, qc_std, len(qc_names))

    qc_idx = {name: i for i, name in enumerate(qc_names)}
    silent_i = qc_idx.get("qc_silent_frac_30s")
    clip_i = qc_idx.get("qc_clip_frac_30s")
    asup_i = qc_idx.get("qc_valid_support_frac_30s")
    ssup_i = qc_idx.get("spo2_causal_30s_valid_frac")

    torch.manual_seed(seed)
    rng = np.random.default_rng(seed)
    net = BoundedQualityGateFusion(qm.shape[1], g_max=g_max)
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
            bmp = mp_eff[idx].copy()
            bma = ma_eff[idx].copy()
            bqc = qm[idx].copy()

            if use_modality_dropout:
                u = rng.random(len(idx))
                # Structured simulation of missing audio (15%), missing SpO2 (15%), mild noise (7%), clip-masked (8%)
                drop_a = u < 0.15
                drop_p = (u >= 0.15) & (u < 0.30)
                deg_a = (u >= 0.30) & (u < 0.37)
                clip_a = (u >= 0.37) & (u < 0.45)

                bma[drop_a] = 0.0
                bza[drop_a] = 0.0
                if asup_i is not None:
                    bqc[drop_a, asup_i] = 0.0

                bma[clip_a] = 0.0
                bza[clip_a] = 0.0
                if clip_i is not None:
                    bqc[clip_a, clip_i] = rng.uniform(clip_threshold, 0.25, size=int(np.sum(clip_a))).astype(np.float32)

                bmp[drop_p] = 0.0
                bzp[drop_p] = 0.0
                if ssup_i is not None:
                    bqc[drop_p, ssup_i] = 0.0

                bza[deg_a] = 0.25 * bza[deg_a] + rng.normal(0.0, 0.35, size=int(np.sum(deg_a))).astype(np.float32)
                if silent_i is not None:
                    bqc[deg_a, silent_i] = np.clip(bqc[deg_a, silent_i] + 0.35, 0.0, 1.0)
                if clip_i is not None:
                    bqc[deg_a, clip_i] = np.clip(bqc[deg_a, clip_i] + 0.005, 0.0, clip_threshold * 0.9)

            bqc_norm = np.clip((bqc - qc_mean[None, :]) / qc_std[None, :], -6.0, 6.0).astype(np.float32)
            opt.zero_grad()
            logits = net(
                torch.from_numpy(bzp),
                torch.from_numpy(bza),
                torch.from_numpy(bmp),
                torch.from_numpy(bma),
                torch.from_numpy(bqc_norm),
            )
            valid_b = (bmp > 0.5) | (bma > 0.5)
            if not np.any(valid_b):
                continue
            vb_t = torch.from_numpy(valid_b)
            loss = F.binary_cross_entropy_with_logits(logits[vb_t], torch.from_numpy(yf[idx])[vb_t])
            loss.backward()
            opt.step()

    net.eval()
    return FittedBoundedQualityGateFusion(
        model_state={k: v.detach().cpu().clone() for k, v in net.state_dict().items()},
        n_qc=qm.shape[1],
        qc_mean=qc_mean,
        qc_std=qc_std,
        qc_names=tuple(qc_names),
        g_max=float(g_max),
        clip_threshold=float(clip_threshold),
    )


def build_causal_audio_edge_features(
    z_audio: np.ndarray,
    audio_mask: np.ndarray,
) -> np.ndarray:
    """Construct strictly causal (0.0 s lookahead) acoustic edge/onset-offset features [T, 5].

    Trailing sums reset across missing-audio runs (``audio_mask <= 0.5``) so corrupted or
    unaligned segments never bleed into newly active intervals.
    """
    za = np.asarray(z_audio, dtype=np.float64)
    ma = np.asarray(audio_mask, dtype=np.float64) > 0.5
    if za.ndim != 1 or ma.shape != za.shape:
        raise ValueError("z_audio and audio_mask must be 1D arrays of equal length.")
    n = len(za)
    out = np.zeros((n, 5), dtype=np.float32)
    if n == 0:
        return out

    za_clean = np.where(ma & np.isfinite(za), za, 0.0)
    run_start = 0
    for i in range(n + 1):
        ended = (i == n) or (not ma[i])
        if ended:
            if i > run_start:
                seg = za_clean[run_start:i]
                L = len(seg)
                dz1 = np.zeros(L, dtype=np.float64)
                if L > 1:
                    dz1[1:] = seg[1:] - seg[:-1]
                csum = np.concatenate([[0.0], np.cumsum(seg)])
                idx = np.arange(L, dtype=np.int64)
                s3 = np.maximum(0, idx - 2)
                s10 = np.maximum(0, idx - 9)
                m3 = (csum[idx + 1] - csum[s3]) / (idx - s3 + 1)
                m10 = (csum[idx + 1] - csum[s10]) / (idx - s10 + 1)
                out[run_start:i, 0] = seg.astype(np.float32)
                out[run_start:i, 1] = dz1.astype(np.float32)
                out[run_start:i, 2] = (seg - m3).astype(np.float32)
                out[run_start:i, 3] = (seg - m10).astype(np.float32)
                out[run_start:i, 4] = m3.astype(np.float32)
            run_start = i + 1
    return out


class DualPathBoundaryFusion(nn.Module):
    """Dual-path fusion separating Path A confidence from strictly causal Path B acoustic boundary refinement.

    ``z_dual(t) = z_conf(t) + m_aud(t) * delta_max * tanh(head(CausalConv1d([x_edge(t), z_conf(t)])))``
    """

    def __init__(self, in_edge_dims: int = 6, hidden: int = 12, delta_max: float = 1.5) -> None:
        super().__init__()
        self.delta_max = float(delta_max)
        self.conv = CausalConv1d(in_edge_dims, hidden, kernel_size=5, dilation=1)
        self.proj = nn.Conv1d(hidden, 1, kernel_size=1)
        nn.init.zeros_(self.proj.weight)
        nn.init.zeros_(self.proj.bias)

    def forward(
        self,
        z_conf: torch.Tensor,  # [B, T]
        edge_feats: torch.Tensor,  # [B, 5, T]
        m_aud: torch.Tensor,  # [B, T]
    ) -> torch.Tensor:
        x_in = torch.cat([edge_feats, z_conf.unsqueeze(1)], dim=1)  # [B, 6, T]
        h = F.gelu(self.conv(x_in))
        delta = self.delta_max * torch.tanh(self.proj(h).squeeze(1))
        return z_conf + m_aud * delta


@dataclass
class FittedDualPathBoundaryFusion:
    """Self-contained Dual-Path (Bounded QualityGate Path A + Causal Edge Refinement Path B)."""

    base_gate: FittedBoundedQualityGateFusion
    boundary_state: dict[str, torch.Tensor]
    edge_mean: np.ndarray
    edge_std: np.ndarray
    delta_max: float = 1.5

    def __post_init__(self) -> None:
        if not isinstance(self.base_gate, FittedBoundedQualityGateFusion):
            raise ValueError("base_gate must be a FittedBoundedQualityGateFusion instance.")
        self.edge_mean, self.edge_std = _validate_norm_stats(self.edge_mean, self.edge_std, 5)
        if not math.isfinite(self.delta_max) or self.delta_max <= 0.0:
            raise ValueError(f"delta_max must be finite and positive; got {self.delta_max}.")
        if not isinstance(self.boundary_state, dict) or not self.boundary_state:
            raise ValueError("boundary_state must be a non-empty state dict.")
        for k, v in self.boundary_state.items():
            if not isinstance(v, torch.Tensor) or not bool(torch.all(torch.isfinite(v)).item()):
                raise ValueError(f"boundary_state parameter {k!r} must be a finite torch.Tensor.")

    def predict_safe(
        self,
        *,
        p_phys: np.ndarray,
        p_audio: np.ndarray,
        phys_mask: np.ndarray,
        audio_mask: np.ndarray,
        qc_matrix: np.ndarray,
        min_audio_support: Optional[float] = None,
        min_phys_support: Optional[float] = None,
    ) -> FusionPredictionOutput:
        base_out = self.base_gate.predict_safe(
            p_phys=p_phys,
            p_audio=p_audio,
            phys_mask=phys_mask,
            audio_mask=audio_mask,
            qc_matrix=qc_matrix,
            min_audio_support=min_audio_support,
            min_phys_support=min_phys_support,
        )
        n = len(base_out.probs_filled)
        if n == 0:
            return base_out

        za = safe_masked_logits(p_audio, base_out.audio_mask_effective)
        edges = build_causal_audio_edge_features(za, base_out.audio_mask_effective)
        edges_norm = np.clip((edges - self.edge_mean[None, :]) / self.edge_std[None, :], -6.0, 6.0).astype(np.float32)

        head = DualPathBoundaryFusion(in_edge_dims=6, hidden=12, delta_max=self.delta_max)
        head.load_state_dict(self.boundary_state)
        head.eval()
        with torch.no_grad():
            tzc = torch.from_numpy(base_out.logits_raw[None, :])
            te = torch.from_numpy(edges_norm.T[None, :, :])
            tma = torch.from_numpy(base_out.audio_mask_effective[None, :])
            z_dual = head(tzc, te, tma).squeeze(0).numpy().astype(np.float32)

        valid_pred = base_out.valid_pred_mask
        p_dual = (1.0 / (1.0 + np.exp(-np.clip(z_dual, -30.0, 30.0)))).astype(np.float32)
        probs_filled = np.where(valid_pred, p_dual, 0.5).astype(np.float32)
        probs_abstain = np.where(valid_pred, p_dual, np.nan).astype(np.float32)
        return FusionPredictionOutput(
            probs_abstain=probs_abstain,
            probs_filled=probs_filled,
            valid_pred_mask=valid_pred,
            abstain_mask=base_out.abstain_mask,
            gate_phys=base_out.gate_phys,
            gate_audio=base_out.gate_audio,
            phys_mask_effective=base_out.phys_mask_effective,
            audio_mask_effective=base_out.audio_mask_effective,
            logits_raw=np.where(valid_pred, z_dual, 0.0).astype(np.float32),
        )


def fit_dual_path_boundary_fusion(
    *,
    base_gate: FittedBoundedQualityGateFusion,
    y_by_pid: dict[str, np.ndarray],
    p_phys_by_pid: dict[str, np.ndarray],
    p_aud_by_pid: dict[str, np.ndarray],
    m_phys_by_pid: dict[str, np.ndarray],
    m_aud_by_pid: dict[str, np.ndarray],
    qc_by_pid: dict[str, np.ndarray],
    delta_max: float = 1.5,
    epochs: int = 16,
    lr: float = 0.01,
    seed: int = 42,
) -> FittedDualPathBoundaryFusion:
    """Fit Path B causal edge refinement strictly on per-patient contiguous sequences inside T_k."""
    pids = sorted(y_by_pid.keys())
    seq_data: list[tuple[np.ndarray, np.ndarray, np.ndarray, np.ndarray]] = []
    edge_list: list[np.ndarray] = []

    for pid in pids:
        out_a = base_gate.predict_safe(
            p_phys=p_phys_by_pid[pid],
            p_audio=p_aud_by_pid[pid],
            phys_mask=m_phys_by_pid[pid],
            audio_mask=m_aud_by_pid[pid],
            qc_matrix=qc_by_pid[pid],
        )
        za = safe_masked_logits(p_aud_by_pid[pid], out_a.audio_mask_effective)
        edges = build_causal_audio_edge_features(za, out_a.audio_mask_effective)
        yv = np.asarray(y_by_pid[pid], dtype=np.int64)
        vm = (yv == 0) | (yv == 1)
        if np.any(vm & (out_a.audio_mask_effective > 0.5)):
            edge_list.append(edges[vm & (out_a.audio_mask_effective > 0.5)])
        seq_data.append((out_a.logits_raw, edges, out_a.audio_mask_effective, yv))

    if edge_list:
        all_e = np.vstack(edge_list)
        e_mean = np.mean(all_e, axis=0).astype(np.float32)
        e_std = np.maximum(np.std(all_e, axis=0), 1e-3).astype(np.float32)
    else:
        e_mean = np.zeros(5, dtype=np.float32)
        e_std = np.ones(5, dtype=np.float32)

    torch.manual_seed(seed)
    head = DualPathBoundaryFusion(in_edge_dims=6, hidden=12, delta_max=delta_max)
    opt = torch.optim.AdamW(head.parameters(), lr=lr, weight_decay=1e-3)

    rng = np.random.default_rng(seed)
    head.train()
    for _ in range(epochs):
        order = rng.permutation(len(seq_data))
        for idx_s in order:
            zc, edges, ma, yv = seq_data[idx_s]
            vm = (yv == 0) | (yv == 1)
            if not np.any(vm):
                continue
            en = np.clip((edges - e_mean[None, :]) / e_std[None, :], -6.0, 6.0).astype(np.float32)
            tzc = torch.from_numpy(zc[None, :])
            te = torch.from_numpy(en.T[None, :, :])
            tma = torch.from_numpy(ma[None, :])
            ty = torch.from_numpy(yv.astype(np.float32)[None, :])
            tvm = torch.from_numpy(vm[None, :])

            opt.zero_grad()
            zd = head(tzc, te, tma)
            bce = F.binary_cross_entropy_with_logits(zd[tvm], ty[tvm])
            # Mild soft-Dice term across sequence preserves sharp respiratory boundaries
            pr = torch.sigmoid(zd[tvm])
            yt_f = ty[tvm]
            inter = torch.sum(pr * yt_f)
            dice_loss = 1.0 - (2.0 * inter + 1.0) / (torch.sum(pr) + torch.sum(yt_f) + 1.0)
            loss = 0.75 * bce + 0.25 * dice_loss
            loss.backward()
            torch.nn.utils.clip_grad_norm_(head.parameters(), 1.0)
            opt.step()

    head.eval()
    return FittedDualPathBoundaryFusion(
        base_gate=base_gate,
        boundary_state={k: v.detach().cpu().clone() for k, v in head.state_dict().items()},
        edge_mean=e_mean,
        edge_std=e_std,
        delta_max=float(delta_max),
    )


def reconstruct_events_audio_priority_causal(
    *,
    t_abs_1hz: np.ndarray,
    p_conf: np.ndarray,
    p_audio: np.ndarray,
    audio_mask: np.ndarray,
    valid_eval_mask: Optional[np.ndarray],
    t_enter: float,
    t_exit: float,
    t_aud_exit: float = 0.22,
    t_conf_ceiling: float = 0.80,
    merge_gap_s: int = 0,
    min_dur_s: float = 10.0,
) -> list[tuple[float, float]]:
    """Strictly causal boundary refinement using instantaneous trailing 3 s audio recovery.

    Never shifts boundaries using future samples (> t) and disables early exit cleanly
    whenever ``audio_mask == 0``.
    """
    pc = np.asarray(p_conf, dtype=np.float64)
    pa = np.asarray(p_audio, dtype=np.float64)
    ma_raw = np.asarray(audio_mask, dtype=np.float64)
    t_arr = np.asarray(t_abs_1hz, dtype=np.float64)
    if pc.ndim != 1 or pa.ndim != 1 or ma_raw.ndim != 1 or t_arr.ndim != 1:
        raise ValueError("t_abs_1hz, p_conf, p_audio, and audio_mask must be 1D arrays.")
    n = len(pc)
    if not (len(pa) == n and len(ma_raw) == n and len(t_arr) == n):
        raise ValueError("t_abs_1hz, p_conf, p_audio, and audio_mask must have identical length.")
    if valid_eval_mask is not None:
        vm_in = np.asarray(valid_eval_mask)
        if vm_in.ndim != 1 or len(vm_in) != n:
            raise ValueError("valid_eval_mask must be a 1D array matching p_conf length.")
        vm = vm_in.astype(bool) & np.isfinite(pc)
    else:
        vm = np.isfinite(pc)
    if not np.all(np.isfinite(t_arr)):
        raise ValueError("t_abs_1hz must contain only finite timestamps.")
    if n > 1 and np.any(np.diff(t_arr) < 0.0):
        raise ValueError("t_abs_1hz must be monotonically non-decreasing.")
    if t_enter <= t_exit or min_dur_s < 0.0 or merge_gap_s < 0:
        raise ValueError("Invalid hysteresis thresholds or non-negative duration/gap settings.")
    if n == 0:
        return []
    ma = (np.isfinite(ma_raw) & (ma_raw > 0.5))

    active = np.zeros(n, dtype=bool)
    in_ev = False
    for i in range(n):
        jump = i > 0 and (t_arr[i] - t_arr[i - 1]) > 1.5
        if not vm[i] or jump:
            in_ev = False
        elif not in_ev:
            if pc[i] >= t_enter:
                in_ev = True
        else:
            # Causal trailing 3s audio mean (strictly [<= i]) inside safe active finite audio
            j0 = max(0, i - 2)
            aud_ok_3s = bool(np.all(ma[j0 : i + 1] & np.isfinite(pa[j0 : i + 1])))
            aud_quiet = aud_ok_3s and float(np.mean(pa[j0 : i + 1])) < t_aud_exit and pc[i] < t_conf_ceiling
            if pc[i] < t_exit or aud_quiet:
                in_ev = False
        active[i] = in_ev

    padded = np.concatenate([[False], active, [False]])
    diff = np.diff(padded.astype(np.int8))
    starts = np.where(diff == 1)[0]
    ends = np.where(diff == -1)[0]
    raw_ivs = [(float(t_arr[s]), float(t_arr[e - 1]) + 1.0) for s, e in zip(starts, ends)]
    if not raw_ivs:
        return []

    merged: list[tuple[float, float]] = [raw_ivs[0]]
    for s, e in raw_ivs[1:]:
        ps, pe = merged[-1]
        if s - pe <= float(merge_gap_s) + 1e-6:
            merged[-1] = (ps, max(pe, e))
        else:
            merged.append((s, e))
    return [(s, e) for s, e in merged if (e - s) >= float(min_dur_s) - 1e-6]


def save_phase6a_fusion_checkpoint(
    save_dir: Path,
    *,
    gate: FittedBoundedQualityGateFusion,
    dual: Optional[FittedDualPathBoundaryFusion] = None,
) -> dict[str, str]:
    """Save Phase 6A fusion weights safely via torch state_dict + JSON stats (zero pickle)."""
    save_dir = Path(save_dir)
    save_dir.mkdir(parents=True, exist_ok=True)
    w_gate = save_dir / "bounded_gate_weights.pt"
    torch.save({k: v.detach().cpu() for k, v in gate.model_state.items()}, w_gate)
    hashes = {"bounded_gate_sha256": hashlib.sha256(w_gate.read_bytes()).hexdigest()}

    meta = {
        "n_qc": gate.n_qc,
        "qc_mean": gate.qc_mean.tolist(),
        "qc_std": gate.qc_std.tolist(),
        "qc_names": list(gate.qc_names),
        "g_max": float(gate.g_max),
        "clip_threshold": float(gate.clip_threshold),
        "has_dual": dual is not None,
    }
    if dual is not None:
        w_dual = save_dir / "dual_path_boundary_weights.pt"
        torch.save({k: v.detach().cpu() for k, v in dual.boundary_state.items()}, w_dual)
        hashes["dual_path_sha256"] = hashlib.sha256(w_dual.read_bytes()).hexdigest()
        meta["edge_mean"] = dual.edge_mean.tolist()
        meta["edge_std"] = dual.edge_std.tolist()
        meta["delta_max"] = float(dual.delta_max)

    meta["checksums"] = hashes
    (save_dir / "fusion_checkpoint_meta.json").write_text(json.dumps(meta, indent=2), encoding="utf-8")
    return hashes


def _resolve_verified_checkpoint_file(base_dir: Path, filename: str, expected_sha256: str) -> Path:
    """Resolve an exact in-directory checkpoint file without symlink escape and verify SHA-256."""
    if not isinstance(expected_sha256, str) or len(expected_sha256) != 64:
        raise ValueError(f"Invalid SHA-256 digest format for {filename!r}.")
    try:
        bytes.fromhex(expected_sha256)
    except ValueError as exc:
        raise ValueError(f"Non-hex SHA-256 digest for {filename!r}.") from exc

    cand = base_dir / filename
    if cand.is_symlink():
        raise RuntimeError(f"Checkpoint file {cand} must not be a symlink.")
    if not cand.exists() or not cand.is_file():
        raise FileNotFoundError(f"Missing required checkpoint file: {cand}")
    resolved = cand.resolve(strict=True)
    if resolved.parent != base_dir or resolved.name != filename:
        raise RuntimeError(f"Unexpected resolved checkpoint path {resolved} outside {base_dir}.")

    actual_sha256 = hashlib.sha256(resolved.read_bytes()).hexdigest()
    if not hmac.compare_digest(actual_sha256.lower(), expected_sha256.lower()):
        raise RuntimeError(
            f"SHA-256 integrity mismatch for {filename}: expected {expected_sha256}, got {actual_sha256}."
        )
    return resolved


def load_phase6a_fusion_checkpoint(
    load_dir: Path,
) -> tuple[FittedBoundedQualityGateFusion, Optional[FittedDualPathBoundaryFusion]]:
    """Safely verify SHA-256 checksums inside ``load_dir`` and reload weights with ``weights_only=True``."""
    base_dir = Path(load_dir).resolve(strict=True)
    if not base_dir.is_dir():
        raise ValueError(f"Checkpoint directory does not exist: {load_dir}")
    meta_cand = base_dir / "fusion_checkpoint_meta.json"
    if meta_cand.is_symlink() or not meta_cand.is_file():
        raise FileNotFoundError(f"Missing checkpoint metadata file: {meta_cand}")
    meta_path = meta_cand.resolve(strict=True)
    if meta_path.parent != base_dir or meta_path.name != "fusion_checkpoint_meta.json":
        raise RuntimeError(f"Unexpected resolved metadata path: {meta_path}")

    meta = json.loads(meta_path.read_text(encoding="utf-8"))
    if not isinstance(meta, dict):
        raise ValueError("Checkpoint metadata JSON must be an object.")
    checksums = meta.get("checksums")
    if not isinstance(checksums, dict) or "bounded_gate_sha256" not in checksums:
        raise ValueError("Checkpoint metadata is missing required 'checksums.bounded_gate_sha256'.")
    for req_key in ("n_qc", "qc_mean", "qc_std", "qc_names", "g_max", "clip_threshold"):
        if req_key not in meta:
            raise ValueError(f"Checkpoint metadata is missing required key: {req_key!r}")

    gate_path = _resolve_verified_checkpoint_file(base_dir, "bounded_gate_weights.pt", checksums["bounded_gate_sha256"])
    state_gate = torch.load(gate_path, map_location="cpu", weights_only=True)
    if not isinstance(state_gate, dict) or not state_gate:
        raise ValueError("Loaded bounded_gate_weights.pt is empty or malformed.")

    gate = FittedBoundedQualityGateFusion(
        model_state=state_gate,
        n_qc=int(meta["n_qc"]),
        qc_mean=np.asarray(meta["qc_mean"], dtype=np.float32),
        qc_std=np.asarray(meta["qc_std"], dtype=np.float32),
        qc_names=tuple(meta["qc_names"]),
        g_max=float(meta["g_max"]),
        clip_threshold=float(meta["clip_threshold"]),
    )
    if not meta.get("has_dual", False):
        return gate, None
    if "dual_path_sha256" not in checksums:
        raise ValueError("Checkpoint metadata declares has_dual=True without 'checksums.dual_path_sha256'.")
    for req_key in ("edge_mean", "edge_std", "delta_max"):
        if req_key not in meta:
            raise ValueError(f"Checkpoint metadata is missing required dual-path key: {req_key!r}")

    dual_path = _resolve_verified_checkpoint_file(base_dir, "dual_path_boundary_weights.pt", checksums["dual_path_sha256"])
    state_dual = torch.load(dual_path, map_location="cpu", weights_only=True)
    dual = FittedDualPathBoundaryFusion(
        base_gate=gate,
        boundary_state=state_dual,
        edge_mean=np.asarray(meta["edge_mean"], dtype=np.float32),
        edge_std=np.asarray(meta["edge_std"], dtype=np.float32),
        delta_max=float(meta["delta_max"]),
    )
    return gate, dual
