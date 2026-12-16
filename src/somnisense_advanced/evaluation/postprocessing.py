"""Causal probability smoothing, hysteresis event reconstruction, and localization metrics."""

from __future__ import annotations

from collections import defaultdict
from dataclasses import dataclass
from typing import Optional, Sequence

import numpy as np

from somnisense_advanced.data.readers.sciencedb19070 import CanonicalEvent
from somnisense_advanced.preprocessing.causal_sequence import CODE_TO_STAGE
from somnisense_advanced.preprocessing.phys_pipeline import merge_intervals


@dataclass(frozen=True)
class HysteresisConfig:
    """Strictly causal post-processing hyperparameters (selected on inner validation only)."""

    smooth_s: int = 5
    t_enter: float = 0.50
    t_exit: float = 0.35
    merge_gap_s: int = 5
    min_dur_s: float = 10.0


def causal_moving_average_1hz(probs: np.ndarray, smooth_s: int) -> np.ndarray:
    """Causal trailing moving average over [t - smooth_s + 1, t] (0.0 s lookahead)."""
    p = np.asarray(probs, dtype=np.float64)
    if smooth_s <= 1 or len(p) == 0:
        return p.copy()
    csum = np.concatenate([[0.0], np.cumsum(p)])
    idx = np.arange(len(p), dtype=np.int64)
    starts = np.maximum(0, idx - smooth_s + 1)
    counts = (idx - starts + 1).astype(np.float64)
    return (csum[idx + 1] - csum[starts]) / counts


def reconstruct_events_from_1hz_probs(
    t_abs_1hz: np.ndarray,
    probs: np.ndarray,
    cfg: HysteresisConfig,
    valid_eval_mask: Optional[np.ndarray] = None,
) -> list[tuple[float, float]]:
    """Apply causal smoothing per contiguous valid run, hysteresis, gap-merge, and min-duration."""
    if len(probs) == 0:
        return []
    p_arr = np.asarray(probs, dtype=np.float64)
    t_arr = np.asarray(t_abs_1hz, dtype=np.float64)
    vmask = np.isfinite(p_arr) if valid_eval_mask is None else (np.asarray(valid_eval_mask, dtype=bool) & np.isfinite(p_arr))

    # Smooth strictly within contiguous valid runs (reset across gaps/jumps > 1.5s and invalid spans)
    smoothed = np.zeros(len(p_arr), dtype=np.float64)
    run_start: Optional[int] = None
    for i in range(len(p_arr)):
        jump = i > 0 and (t_arr[i] - t_arr[i - 1]) > 1.5
        if not vmask[i] or jump:
            if run_start is not None:
                smoothed[run_start:i] = causal_moving_average_1hz(p_arr[run_start:i], cfg.smooth_s)
                run_start = None
        if vmask[i] and run_start is None:
            run_start = i
    if run_start is not None:
        smoothed[run_start:] = causal_moving_average_1hz(p_arr[run_start:], cfg.smooth_s)

    active = np.zeros(len(smoothed), dtype=bool)
    in_ev = False
    for i, val in enumerate(smoothed):
        if not vmask[i] or (i > 0 and (t_arr[i] - t_arr[i - 1]) > 1.5):
            in_ev = False
        elif not in_ev and val >= cfg.t_enter:
            in_ev = True
        elif in_ev and val < cfg.t_exit:
            in_ev = False
        active[i] = in_ev

    # Extract active [start, end) intervals
    padded = np.concatenate([[False], active, [False]])
    diff = np.diff(padded.astype(np.int8))
    starts = np.where(diff == 1)[0]
    ends = np.where(diff == -1)[0]
    raw_ivs = [(float(t_arr[s]), float(t_arr[e - 1]) + 1.0) for s, e in zip(starts, ends)]
    if not raw_ivs:
        return []

    # Short-gap merge (bridge gaps <= cfg.merge_gap_s within same recording)
    merged: list[tuple[float, float]] = [raw_ivs[0]]
    for s, e in raw_ivs[1:]:
        ps, pe = merged[-1]
        if s - pe <= float(cfg.merge_gap_s) + 1e-6:
            merged[-1] = (ps, max(pe, e))
        else:
            merged.append((s, e))

    return [(s, e) for s, e in merged if (e - s) >= cfg.min_dur_s - 1e-6]


def evaluate_1hz_event_predictions(
    *,
    patient_ids: Sequence[str],
    t_abs_by_patient: dict[str, np.ndarray],
    probs_by_patient: dict[str, np.ndarray],
    valid_mask_by_patient: dict[str, np.ndarray],
    gt_events_by_patient: dict[str, list[CanonicalEvent]],
    patient_hours: dict[str, float],
    cfg: HysteresisConfig,
    stage_code_by_patient: Optional[dict[str, np.ndarray]] = None,
    iou_thresholds: Sequence[float] = (0.1, 0.3, 0.5),
) -> dict:
    """Evaluate 1 Hz predicted events: IoU F1, FA/hr, detection delay, fragmentation, stage FPs."""
    unique_pids = sorted(set(patient_ids))
    total_gt = 0
    total_pred = 0
    total_any_hit = 0
    total_hours = sum(patient_hours.get(pid, 0.0) for pid in unique_pids)
    pred_by_pid: dict[str, list[tuple[float, float]]] = {}
    stage_fp_seconds: dict[str, int] = defaultdict(int)
    stage_total_neg_seconds: dict[str, int] = defaultdict(int)

    for pid in unique_pids:
        t_arr = t_abs_by_patient[pid]
        p_arr = probs_by_patient[pid]
        vmask = valid_mask_by_patient[pid]
        preds = reconstruct_events_from_1hz_probs(t_arr, p_arr, cfg, valid_eval_mask=vmask)
        pred_by_pid[pid] = preds
        total_pred += len(preds)

        gt_evs = gt_events_by_patient.get(pid, [])
        total_gt += len(gt_evs)
        for ev in gt_evs:
            if any(min(ev.offset_abs_seconds, pe) > max(ev.onset_abs_seconds, ps) for ps, pe in preds):
                total_any_hit += 1

        if stage_code_by_patient is not None and pid in stage_code_by_patient:
            scodes = stage_code_by_patient[pid]
            gt_union = merge_intervals([(e.onset_abs_seconds, e.offset_abs_seconds) for e in gt_evs])
            t0 = float(t_arr[0])
            n = len(t_arr)
            gt_bool = np.zeros(n, dtype=bool)
            for gs, ge in gt_union:
                i0, i1 = max(0, int(np.floor(gs - t0))), min(n, int(np.ceil(ge - t0)))
                if i1 > i0:
                    gt_bool[i0:i1] = True
            pr_bool = np.zeros(n, dtype=bool)
            for ps, pe in preds:
                i0, i1 = max(0, int(np.floor(ps - t0))), min(n, int(np.ceil(pe - t0)))
                if i1 > i0:
                    pr_bool[i0:i1] = True
            neg_valid = vmask & (~gt_bool)
            fp_sec_mask = neg_valid & pr_bool
            for code_i in np.unique(scodes):
                sname = CODE_TO_STAGE.get(int(code_i), "UNKNOWN")
                stage_total_neg_seconds[sname] += int(np.sum(neg_valid & (scodes == code_i)))
                stage_fp_seconds[sname] += int(np.sum(fp_sec_mask & (scodes == code_i)))

    # Fragmentation ratio: how many distinct predicted events overlap each hit GT event
    frag_pred_counts = []
    for pid in unique_pids:
        preds = pred_by_pid[pid]
        for ev in gt_events_by_patient.get(pid, []):
            hits = sum(
                1 for ps, pe in preds if min(ev.offset_abs_seconds, pe) > max(ev.onset_abs_seconds, ps)
            )
            if hits > 0:
                frag_pred_counts.append(hits)
    frag_ratio = float(np.mean(frag_pred_counts)) if frag_pred_counts else 1.0

    by_iou: dict[str, dict] = {}
    for iou_thr in iou_thresholds:
        tp_matches = 0
        delays: list[float] = []
        for pid in unique_pids:
            gt_evs = gt_events_by_patient.get(pid, [])
            pr_ivs = pred_by_pid[pid]
            cands: list[tuple[float, int, int]] = []
            for gi, ev in enumerate(gt_evs):
                gs, ge = ev.onset_abs_seconds, ev.offset_abs_seconds
                for pi, (ps, pe) in enumerate(pr_ivs):
                    inter = max(0.0, min(ge, pe) - max(gs, ps))
                    if inter <= 0.0:
                        continue
                    union = max(ge, pe) - min(gs, ps)
                    iou = inter / union if union > 0.0 else 0.0
                    if iou >= iou_thr - 1e-9:
                        cands.append((iou, gi, pi))
            cands.sort(key=lambda x: -x[0])
            ug, up = set(), set()
            for _, gi, pi in cands:
                if gi not in ug and pi not in up:
                    ug.add(gi)
                    up.add(pi)
                    tp_matches += 1
                    delays.append(pr_ivs[pi][0] - gt_evs[gi].onset_abs_seconds)

        fp = total_pred - tp_matches
        fn = total_gt - tp_matches
        sens = tp_matches / total_gt if total_gt > 0 else 0.0
        prec = tp_matches / total_pred if total_pred > 0 else 0.0
        f1 = (2 * prec * sens / (prec + sens)) if (prec + sens) > 0 else 0.0
        fa_hr = fp / total_hours if total_hours > 0 else 0.0
        by_iou[f"iou_{iou_thr:.1f}"] = {
            "gt_events": int(total_gt),
            "pred_events": int(total_pred),
            "matched_tp": int(tp_matches),
            "unmatched_fp": int(fp),
            "missed_fn": int(fn),
            "event_sensitivity": round(float(sens), 4),
            "event_precision": round(float(prec), 4),
            "event_f1": round(float(f1), 4),
            "false_alarms_per_hour": round(float(fa_hr), 3),
            "median_detection_delay_s": round(float(np.median(delays)), 2) if delays else None,
            "mean_detection_delay_s": round(float(np.mean(delays)), 2) if delays else None,
        }

    return {
        "total_psg_hours": round(float(total_hours), 3),
        "gt_event_any_overlap_recall": round(float(total_any_hit / total_gt), 4) if total_gt > 0 else 0.0,
        "fragmentation_ratio": round(frag_ratio, 4),
        "by_iou": by_iou,
        "stage_fp_seconds": dict(stage_fp_seconds),
        "stage_neg_seconds": dict(stage_total_neg_seconds),
    }


def tune_hysteresis_on_validation(
    *,
    patient_ids: Sequence[str],
    t_abs_by_patient: dict[str, np.ndarray],
    probs_by_patient: dict[str, np.ndarray],
    valid_mask_by_patient: dict[str, np.ndarray],
    gt_events_by_patient: dict[str, list[CanonicalEvent]],
    patient_hours: dict[str, float],
) -> tuple[HysteresisConfig, dict]:
    """Tune causal post-processing exclusively on inner-validation patients."""
    best_cfg = HysteresisConfig()
    best_score = -float("inf")
    best_res: dict = {}

    for smooth_s in (1, 5, 11, 15):
        for t_enter, t_exit in (
            (0.25, 0.15),
            (0.30, 0.20),
            (0.35, 0.20),
            (0.40, 0.25),
            (0.45, 0.30),
            (0.50, 0.35),
        ):
            for merge_gap_s in (0, 5, 10):
                cfg = HysteresisConfig(
                    smooth_s=smooth_s,
                    t_enter=t_enter,
                    t_exit=t_exit,
                    merge_gap_s=merge_gap_s,
                    min_dur_s=10.0,
                )
                res = evaluate_1hz_event_predictions(
                    patient_ids=patient_ids,
                    t_abs_by_patient=t_abs_by_patient,
                    probs_by_patient=probs_by_patient,
                    valid_mask_by_patient=valid_mask_by_patient,
                    gt_events_by_patient=gt_events_by_patient,
                    patient_hours=patient_hours,
                    cfg=cfg,
                    iou_thresholds=(0.3,),
                )
                ev = res["by_iou"]["iou_0.3"]
                # Prioritize Event F1 @ IoU >= 0.30 with small preference for lower FA/hr on ties
                score = ev["event_f1"] - 0.001 * ev["false_alarms_per_hour"]
                if score > best_score:
                    best_score = score
                    best_cfg = cfg
                    best_res = res

    return best_cfg, best_res
