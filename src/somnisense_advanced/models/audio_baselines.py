"""Unimodal causal audio models (tabular baselines + compact causal mel-CNN) and complementarity analysis."""

from __future__ import annotations

from dataclasses import dataclass
from typing import Optional, Sequence

import numpy as np
import torch
import torch.nn as nn
import torch.nn.functional as F

from somnisense_advanced.data.readers.sciencedb19070 import CanonicalEvent
from somnisense_advanced.evaluation.postprocessing import (
    HysteresisConfig,
    reconstruct_events_from_1hz_probs,
)
from somnisense_advanced.models.causal_temporal import CausalConv1d, ChannelLayerNorm, _CausalResidualBlock


class CausalAudioMelCNN1D(nn.Module):
    """Lightweight causal dilated 1D-CNN operating directly on 4 Hz log-mel spectrograms.

    Every layer uses strictly left-padded ``CausalConv1d`` (0.0 s future lookahead)
    and outputs predictions subsampled right-aligned at 1 Hz (indices ``3::4``).
    Total receptive field at 4 Hz with default dilations (1, 2, 4, 8, 15):
    ``1 + 2 * 4 * (1 + 2 + 4 + 8 + 15) = 241`` frames = **60.25 s** strictly trailing.
    """

    def __init__(
        self,
        n_mels: int = 40,
        hidden_channels: int = 32,
        kernel_size: int = 5,
        dilations: tuple[int, ...] = (1, 2, 4, 8, 15),
        dropout: float = 0.15,
    ) -> None:
        super().__init__()
        self.proj = nn.Conv1d(n_mels, hidden_channels, kernel_size=1)
        self.proj_norm = ChannelLayerNorm(hidden_channels)
        self.blocks = nn.ModuleList(
            [
                _CausalResidualBlock(
                    hidden_channels,
                    kernel_size=kernel_size,
                    dilation=d,
                    dropout=dropout,
                )
                for d in dilations
            ]
        )
        self.head = nn.Conv1d(hidden_channels, 1, kernel_size=1)

    def forward_4hz(self, x_4hz: torch.Tensor) -> torch.Tensor:
        """Forward pass on ``[B, n_mels, T_4hz]`` returning logits ``[B, T_4hz]``."""
        h = F.gelu(self.proj_norm(self.proj(x_4hz)))
        for blk in self.blocks:
            h = blk(h)
        return self.head(h).squeeze(1)

    def forward(self, x_4hz: torch.Tensor) -> torch.Tensor:
        """Forward pass returning right-aligned 1 Hz logits ``[B, T_4hz // 4]``."""
        logits_4hz = self.forward_4hz(x_4hz)
        return logits_4hz[:, 3::4]


def compute_calibration_ece_mce(y_true: np.ndarray, y_prob: np.ndarray, n_bins: int = 10) -> tuple[float, float]:
    """Compute uniform-bin Expected Calibration Error and Maximum Calibration Error."""
    yt = np.asarray(y_true, dtype=np.float64)
    yp = np.clip(np.asarray(y_prob, dtype=np.float64), 0.0, 1.0)
    if len(yt) == 0:
        return 0.0, 0.0
    edges = np.linspace(0.0, 1.0, n_bins + 1)
    ece = 0.0
    mce = 0.0
    n = float(len(yt))
    for i in range(n_bins):
        lo, hi = edges[i], edges[i + 1]
        m = (yp >= lo) & (yp < hi) if i < n_bins - 1 else (yp >= lo) & (yp <= hi)
        cnt = int(np.sum(m))
        if cnt == 0:
            continue
        gap = abs(float(np.mean(yp[m])) - float(np.mean(yt[m])))
        ece += (cnt / n) * gap
        if gap > mce:
            mce = gap
    return round(float(ece), 5), round(float(mce), 5)


def select_validation_subset(
    train_pids: Sequence[str],
    pos_rates: dict[str, float],
    val_frac: float = 0.20,
) -> tuple[list[str], list[str]]:
    """Deterministically partition outer training fold into inner-fit and inner-val patients."""
    from sklearn.model_selection import StratifiedGroupKFold

    pids = sorted(set(train_pids))
    n_splits = max(3, int(round(1.0 / val_frac)))
    rates = np.asarray([pos_rates[p] for p in pids], dtype=np.float64)
    qs = np.quantile(rates, [0.25, 0.50, 0.75])
    strata = np.searchsorted(qs, rates)
    sgkf = StratifiedGroupKFold(n_splits=n_splits)
    tr_idx, va_idx = next(sgkf.split(np.zeros(len(pids)), strata, pids))
    fit_pids = [pids[i] for i in tr_idx]
    val_pids = [pids[i] for i in va_idx]
    if not set(fit_pids).isdisjoint(set(val_pids)):
        raise RuntimeError("Overlap between inner fit and inner validation patients.")
    return fit_pids, val_pids


def build_coarse_horizon_bags(
    *,
    patient_ids: Sequence[str],
    t_abs_1hz: np.ndarray,
    features_1hz: np.ndarray,
    y_1hz: np.ndarray,
    valid_mask_1hz: np.ndarray,
    horizon_s: int = 30,
    min_valid_frac: float = 0.70,
    min_pos_seconds: int = 10,
) -> dict[str, np.ndarray]:
    """Slice contiguous per-patient 1 Hz sequences into non-overlapping coarse ``horizon_s`` bags.

    Uses the trailing ``features_1hz`` vector at the right edge of each ``[k, k + horizon_s)`` block
    (strictly causal inside that block!) paired with block event occupancy label:
    - ``1`` if positive obstructive seconds inside block ``>= min_pos_seconds``
    - ``0`` if clean block with ``0`` positive seconds and clean valid fraction ``>= min_valid_frac``
    - Insufficient valid coverage, ``-1`` (`IGNORE`/Central/Mixed), and brief boundary transitions
      (``1..min_pos_seconds-1``) are omitted (skipped) rather than emitting negative ``0`` targets.
    """
    n = len(y_1hz)
    out_pids: list[str] = []
    out_x: list[np.ndarray] = []
    out_y: list[int] = []
    out_t_end: list[float] = []
    out_pos_frac: list[float] = []

    pids_arr = np.asarray(patient_ids)
    # Process contiguous patient slices sequentially
    start = 0
    while start < n:
        pid = str(pids_arr[start])
        end = start
        while end < n and str(pids_arr[end]) == pid:
            end += 1

        # Slice blocks within this patient
        for b0 in range(start + horizon_s - 1, end, horizon_s):
            w0 = b0 - horizon_s + 1
            yv = y_1hz[w0 : b0 + 1]
            vm = valid_mask_1hz[w0 : b0 + 1]
            if float(np.mean(vm > 0.5)) < min_valid_frac:
                continue
            n_pos = int(np.sum(yv == 1))
            n_neg = int(np.sum(yv == 0))
            n_ign = int(np.sum(yv == -1))
            if n_pos >= min_pos_seconds:
                lbl = 1
            elif n_pos == 0 and n_neg >= int(round(horizon_s * min_valid_frac)):
                lbl = 0
            elif n_ign > 0 and n_pos == 0:
                continue  # Ignore Central/Mixed/uncertain boundary blocks cleanly
            else:
                continue  # Ambiguous brief transition (<10s overlap inside bag) masked for clean training/eval

            out_pids.append(pid)
            out_x.append(features_1hz[b0])
            out_y.append(lbl)
            out_t_end.append(float(t_abs_1hz[b0]))
            out_pos_frac.append(float(n_pos) / float(horizon_s))

        start = end

    return {
        "patient_id": np.asarray(out_pids, dtype=str) if out_pids else np.zeros(0, dtype="<U16"),
        "features": np.vstack(out_x).astype(np.float32) if out_x else np.zeros((0, features_1hz.shape[1]), dtype=np.float32),
        "y_bag": np.asarray(out_y, dtype=np.int8),
        "t_end_s": np.asarray(out_t_end, dtype=np.float64),
        "pos_frac": np.asarray(out_pos_frac, dtype=np.float32),
    }


def analyze_audio_phys_complementarity(
    *,
    patient_ids: Sequence[str],
    t_by_pid: dict[str, np.ndarray],
    y_resp_by_pid: dict[str, np.ndarray],
    vmask_by_pid: dict[str, np.ndarray],
    gt_events_by_pid: dict[str, list[CanonicalEvent]],
    phys_probs_by_pid: dict[str, np.ndarray],
    phys_cfg: HysteresisConfig,
    audio_probs_by_pid: dict[str, np.ndarray],
    audio_cfg: HysteresisConfig,
    audio_qc_silent_by_pid: Optional[dict[str, np.ndarray]] = None,
) -> dict:
    """Descriptive complementarity analysis between frozen P4B-02 and held-out audio predictions.

    Zero fusion model training; purely evaluates:
    1. Event rescue inside P4B-02 missed events (at IoU>=0.30 and Any-overlap misses).
    2. Discrimination between P4B-02 true alarms (TP) and false alarms (FP).
    3. 1 Hz and per-patient error correlation.
    """
    from somnisense_advanced.evaluation.metrics import _fast_auroc_auprc

    p_phys_all: list[np.ndarray] = []
    p_aud_all: list[np.ndarray] = []
    y_all: list[np.ndarray] = []

    phys_tp_aud_scores: list[float] = []
    phys_fp_aud_scores: list[float] = []
    phys_tp_aud_overlap = 0
    phys_fp_aud_overlap = 0

    total_gt = 0
    phys_hit_iou03 = 0
    phys_missed_iou03 = 0
    phys_missed_rescued_any = 0
    phys_missed_rescued_iou03 = 0
    phys_missed_anyhit_zero = 0
    phys_missed_anyhit_rescued = 0

    per_pt_err_phys: list[float] = []
    per_pt_err_aud: list[float] = []

    for pid in sorted(set(patient_ids)):
        t_arr = t_by_pid[pid]
        yv = y_resp_by_pid[pid]
        vm = vmask_by_pid[pid]
        pp = phys_probs_by_pid[pid]
        pa = audio_probs_by_pid[pid]
        gt_evs = gt_events_by_pid[pid]

        valid_bin = (yv == 0) | (yv == 1)
        p_phys_all.append(pp[valid_bin])
        p_aud_all.append(pa[valid_bin])
        y_all.append(yv[valid_bin])

        per_pt_err_phys.append(float(np.mean(np.abs(pp[valid_bin] - yv[valid_bin]))))
        per_pt_err_aud.append(float(np.mean(np.abs(pa[valid_bin] - yv[valid_bin]))))

        phys_preds = reconstruct_events_from_1hz_probs(t_arr, pp, phys_cfg, valid_eval_mask=vm)
        aud_preds = reconstruct_events_from_1hz_probs(t_arr, pa, audio_cfg, valid_eval_mask=vm)

        # Match phys_preds against GT cleanly at IoU>=0.30
        cands: list[tuple[float, int, int]] = []
        for gi, ev in enumerate(gt_evs):
            for pi, (ps, pe) in enumerate(phys_preds):
                inter = max(0.0, min(ev.offset_abs_seconds, pe) - max(ev.onset_abs_seconds, ps))
                if inter <= 0.0:
                    continue
                union = max(ev.offset_abs_seconds, pe) - min(ev.onset_abs_seconds, ps)
                iou = inter / union if union > 0 else 0.0
                if iou >= 0.30 - 1e-9:
                    cands.append((iou, gi, pi))
        cands.sort(key=lambda x: -x[0])
        matched_gt, matched_pr = set(), set()
        for _, gi, pi in cands:
            if gi not in matched_gt and pi not in matched_pr:
                matched_gt.add(gi)
                matched_pr.add(pi)

        total_gt += len(gt_evs)
        phys_hit_iou03 += len(matched_gt)

        for gi, ev in enumerate(gt_evs):
            if gi not in matched_gt:
                phys_missed_iou03 += 1
                any_aud = any(min(ev.offset_abs_seconds, ae) > max(ev.onset_abs_seconds, as_) for as_, ae in aud_preds)
                iou3_aud = any(
                    (max(0.0, min(ev.offset_abs_seconds, ae) - max(ev.onset_abs_seconds, as_)) /
                     max(1e-9, max(ev.offset_abs_seconds, ae) - min(ev.onset_abs_seconds, as_))) >= 0.30 - 1e-9
                    for as_, ae in aud_preds
                )
                if any_aud:
                    phys_missed_rescued_any += 1
                if iou3_aud:
                    phys_missed_rescued_iou03 += 1
            if not any(min(ev.offset_abs_seconds, pe) > max(ev.onset_abs_seconds, ps) for ps, pe in phys_preds):
                phys_missed_anyhit_zero += 1
                if any(min(ev.offset_abs_seconds, ae) > max(ev.onset_abs_seconds, as_) for as_, ae in aud_preds):
                    phys_missed_anyhit_rescued += 1

        # Partition phys_preds into matched TP vs unmatched FP
        for pi, (ps, pe) in enumerate(phys_preds):
            i0 = max(0, int(np.floor(ps - t_arr[0])))
            i1 = min(len(t_arr), int(np.ceil(pe - t_arr[0])))
            mean_aud = float(np.mean(pa[i0:i1])) if i1 > i0 else 0.0
            aud_ov = any(min(pe, ae) > max(ps, as_) for as_, ae in aud_preds)
            if pi in matched_pr:
                phys_tp_aud_scores.append(mean_aud)
                if aud_ov:
                    phys_tp_aud_overlap += 1
            else:
                phys_fp_aud_scores.append(mean_aud)
                if aud_ov:
                    phys_fp_aud_overlap += 1

    pp_cat = np.concatenate(p_phys_all)
    pa_cat = np.concatenate(p_aud_all)
    y_cat = np.concatenate(y_all)
    err_phys = np.abs(pp_cat - y_cat)
    err_aud = np.abs(pa_cat - y_cat)

    prob_r = float(np.corrcoef(pp_cat, pa_cat)[0, 1]) if np.std(pp_cat) > 0 and np.std(pa_cat) > 0 else 0.0
    err_r = float(np.corrcoef(err_phys, err_aud)[0, 1]) if np.std(err_phys) > 0 and np.std(err_aud) > 0 else 0.0
    pt_err_r = (
        float(np.corrcoef(per_pt_err_phys, per_pt_err_aud)[0, 1])
        if len(per_pt_err_phys) > 2 and np.std(per_pt_err_phys) > 0 and np.std(per_pt_err_aud) > 0
        else 0.0
    )

    tp_fp_labels = np.array([1] * len(phys_tp_aud_scores) + [0] * len(phys_fp_aud_scores), dtype=np.int64)
    tp_fp_scores = np.array(phys_tp_aud_scores + phys_fp_aud_scores, dtype=np.float64)
    if len(phys_tp_aud_scores) > 0 and len(phys_fp_aud_scores) > 0:
        tp_fp_auroc, _ = _fast_auroc_auprc(tp_fp_labels, tp_fp_scores)
    else:
        tp_fp_auroc = float("nan")

    return {
        "n_patients": len(set(patient_ids)),
        "total_gt_events": int(total_gt),
        "phys_matched_tp_iou03": int(phys_hit_iou03),
        "phys_missed_iou03": int(phys_missed_iou03),
        "phys_missed_iou03_rescued_any_overlap": int(phys_missed_rescued_any),
        "phys_missed_iou03_rescued_any_pct": round(100.0 * phys_missed_rescued_any / max(1, phys_missed_iou03), 2),
        "phys_missed_iou03_rescued_iou03": int(phys_missed_rescued_iou03),
        "phys_missed_iou03_rescued_iou03_pct": round(100.0 * phys_missed_rescued_iou03 / max(1, phys_missed_iou03), 2),
        "phys_missed_zero_overlap": int(phys_missed_anyhit_zero),
        "phys_missed_zero_overlap_rescued": int(phys_missed_anyhit_rescued),
        "phys_missed_zero_overlap_rescued_pct": round(
            100.0 * phys_missed_anyhit_rescued / max(1, phys_missed_anyhit_zero), 2
        ),
        "phys_tp_n": len(phys_tp_aud_scores),
        "phys_fp_n": len(phys_fp_aud_scores),
        "phys_tp_mean_audio_prob": round(float(np.mean(phys_tp_aud_scores)) if phys_tp_aud_scores else 0.0, 4),
        "phys_fp_mean_audio_prob": round(float(np.mean(phys_fp_aud_scores)) if phys_fp_aud_scores else 0.0, 4),
        "phys_tp_audio_overlap_pct": round(100.0 * phys_tp_aud_overlap / max(1, len(phys_tp_aud_scores)), 2),
        "phys_fp_audio_overlap_pct": round(100.0 * phys_fp_aud_overlap / max(1, len(phys_fp_aud_scores)), 2),
        "audio_sep_phys_tp_vs_fp_auroc": round(float(tp_fp_auroc), 4) if not np.isnan(tp_fp_auroc) else None,
        "score_corr_1hz_pearson": round(prob_r, 4),
        "abs_error_corr_1hz_pearson": round(err_r, 4),
        "patient_mae_corr_pearson": round(pt_err_r, 4),
    }
