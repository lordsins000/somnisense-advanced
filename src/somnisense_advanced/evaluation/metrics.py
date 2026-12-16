"""Window-level, patient-clustered, and event-level evaluation metrics."""

from __future__ import annotations

from collections import defaultdict
from typing import Sequence

import numpy as np
from sklearn.metrics import (
    average_precision_score,
    balanced_accuracy_score,
    brier_score_loss,
    confusion_matrix,
    f1_score,
    log_loss,
    precision_score,
    recall_score,
    roc_auc_score,
)

from somnisense_advanced.data.readers.sciencedb19070 import CanonicalEvent
from somnisense_advanced.preprocessing.phys_pipeline import merge_intervals


def compute_binary_metrics(
    y_true: np.ndarray,
    y_prob: np.ndarray,
    threshold: float = 0.5,
) -> dict[str, float | int]:
    """Compute comprehensive binary classification and calibration metrics."""
    y_t = np.asarray(y_true, dtype=np.int64)
    y_prob_raw = np.asarray(y_prob, dtype=np.float64)
    y_p = np.clip(y_prob_raw, 1e-7, 1.0 - 1e-7)
    y_hat = (y_prob_raw >= threshold).astype(np.int64)

    tn, fp, fn, tp = confusion_matrix(y_t, y_hat, labels=[0, 1]).ravel()
    spec = float(tn / (tn + fp)) if (tn + fp) > 0 else float("nan")
    sens = float(tp / (tp + fn)) if (tp + fn) > 0 else float("nan")
    prec = float(precision_score(y_t, y_hat, zero_division=0))
    f1 = float(f1_score(y_t, y_hat, zero_division=0))
    bal_acc = float(balanced_accuracy_score(y_t, y_hat))

    has_both = len(np.unique(y_t)) == 2
    auroc = float(roc_auc_score(y_t, y_p)) if has_both else float("nan")
    auprc = float(average_precision_score(y_t, y_p)) if has_both else float("nan")
    brier = float(brier_score_loss(y_t, y_p))
    ll = float(log_loss(y_t, y_p, labels=[0, 1]))

    return {
        "n_windows": int(len(y_t)),
        "n_pos": int(np.sum(y_t == 1)),
        "n_neg": int(np.sum(y_t == 0)),
        "pos_rate": round(float(np.mean(y_t)), 6) if len(y_t) else 0.0,
        "auroc": round(auroc, 4) if not np.isnan(auroc) else float("nan"),
        "auprc": round(auprc, 4) if not np.isnan(auprc) else float("nan"),
        "sensitivity": round(sens, 4) if not np.isnan(sens) else float("nan"),
        "specificity": round(spec, 4) if not np.isnan(spec) else float("nan"),
        "precision": round(prec, 4),
        "recall": round(sens, 4) if not np.isnan(sens) else float("nan"),
        "f1": round(f1, 4),
        "balanced_accuracy": round(bal_acc, 4),
        "brier_score": round(brier, 4),
        "log_loss": round(ll, 4),
        "tp": int(tp),
        "fp": int(fp),
        "tn": int(tn),
        "fn": int(fn),
    }


def compute_patient_level_distributions(
    patient_ids: Sequence[str],
    y_true: np.ndarray,
    y_prob: np.ndarray,
    threshold: float = 0.5,
) -> dict:
    """Compute per-patient metric distributions (macro summary across patients)."""
    by_pid: dict[str, list[int]] = defaultdict(list)
    for idx, pid in enumerate(patient_ids):
        by_pid[str(pid)].append(idx)

    per_patient: dict[str, dict] = {}
    aurocs, auprcs, f1s, senss, specs = [], [], [], [], []
    for pid, idxs in sorted(by_pid.items()):
        m = compute_binary_metrics(y_true[idxs], y_prob[idxs], threshold=threshold)
        per_patient[pid] = m
        if not np.isnan(m["auroc"]):
            aurocs.append(float(m["auroc"]))
        if not np.isnan(m["auprc"]):
            auprcs.append(float(m["auprc"]))
        f1s.append(float(m["f1"]))
        if not np.isnan(m["sensitivity"]):
            senss.append(float(m["sensitivity"]))
        if not np.isnan(m["specificity"]):
            specs.append(float(m["specificity"]))

    def _dist(vals: list[float]) -> dict[str, float | int]:
        if not vals:
            return {"n": 0}
        arr = np.asarray(vals, dtype=np.float64)
        return {
            "n": int(len(arr)),
            "mean": round(float(np.mean(arr)), 4),
            "std": round(float(np.std(arr)), 4),
            "median": round(float(np.median(arr)), 4),
            "q25": round(float(np.percentile(arr, 25)), 4),
            "q75": round(float(np.percentile(arr, 75)), 4),
            "min": round(float(np.min(arr)), 4),
            "max": round(float(np.max(arr)), 4),
        }

    return {
        "n_patients": len(by_pid),
        "summary": {
            "auroc": _dist(aurocs),
            "auprc": _dist(auprcs),
            "f1": _dist(f1s),
            "sensitivity": _dist(senss),
            "specificity": _dist(specs),
        },
        "per_patient": per_patient,
    }


def _fast_auroc_auprc(y_true: np.ndarray, y_prob: np.ndarray) -> tuple[float, float]:
    """Fast tie-exact AUROC and Average Precision matching sklearn.metrics."""
    y_t = np.asarray(y_true, dtype=np.int64)
    y_p = np.asarray(y_prob, dtype=np.float64)
    n_pos = int(np.sum(y_t))
    n_tot = len(y_t)
    n_neg = n_tot - n_pos
    if n_pos == 0 or n_neg == 0:
        return float("nan"), float("nan")

    # Sort descending by probability and collapse identical threshold ties
    order = np.argsort(-y_p, kind="mergesort")
    y_sorted = y_t[order]
    p_sorted = y_p[order]
    distinct_idx = np.flatnonzero(np.diff(p_sorted))
    threshold_idxs = np.r_[distinct_idx, n_tot - 1]

    tps = np.cumsum(y_sorted)[threshold_idxs]
    fps = (threshold_idxs + 1) - tps
    tpr = np.r_[0.0, tps / n_pos]
    fpr = np.r_[0.0, fps / n_neg]
    auroc = float(np.trapezoid(tpr, fpr))

    tps_prev = np.r_[0, tps[:-1]]
    recall_diff = (tps - tps_prev) / n_pos
    prec = tps / (tps + fps)
    auprc = float(np.sum(recall_diff * prec))
    return auroc, auprc


def patient_clustered_bootstrap_ci(
    patient_ids: Sequence[str],
    y_true: np.ndarray,
    y_prob: np.ndarray,
    *,
    n_boot: int = 1000,
    seed: int = 42,
    threshold: float = 0.5,
) -> dict[str, dict[str, float]]:
    """Nonparametric patient-clustered bootstrap (sampling patients with replacement)."""
    by_pid: dict[str, np.ndarray] = {}
    tmp: dict[str, list[int]] = defaultdict(list)
    for idx, pid in enumerate(patient_ids):
        tmp[str(pid)].append(idx)
    pids = sorted(tmp.keys())
    for pid in pids:
        by_pid[pid] = np.asarray(tmp[pid], dtype=np.int64)

    rng = np.random.default_rng(seed)
    n_p = len(pids)
    aurocs, auprcs, f1s, briers = [], [], [], []
    y_t_all = np.asarray(y_true, dtype=np.int64)
    y_p_all = np.asarray(y_prob, dtype=np.float64)
    if len(y_t_all) != len(y_p_all) or len(y_t_all) != len(patient_ids) or n_p == 0:
        raise ValueError("Bootstrap inputs must be non-empty with equal length.")
    if not np.all(np.isin(y_t_all, (0, 1))):
        raise ValueError("Bootstrap requires binary y_true in {0, 1} (filter -1 IGNORE first).")

    # For large 1 Hz sequences (> 250k samples), use 2000-bin per-patient histograms (~500x speedup)
    if len(y_t_all) > 250_000:
        n_bins = 2000
        # Bin descending from 1.0 -> 0.0 so cumsum gives threshold sweep directly
        bins_all = np.clip(((1.0 - y_p_all) * (n_bins - 1)).astype(np.int64), 0, n_bins - 1)
        pos_hist = np.zeros((n_p, n_bins), dtype=np.int64)
        neg_hist = np.zeros((n_p, n_bins), dtype=np.int64)
        p_tp = np.zeros(n_p, dtype=np.int64)
        p_fp = np.zeros(n_p, dtype=np.int64)
        p_fn = np.zeros(n_p, dtype=np.int64)
        p_brier_sum = np.zeros(n_p, dtype=np.float64)
        p_counts = np.zeros(n_p, dtype=np.int64)
        for i, pid in enumerate(pids):
            idxs = by_pid[pid]
            yt_i = y_t_all[idxs]
            yp_i = y_p_all[idxs]
            b_i = bins_all[idxs]
            pos_hist[i] = np.bincount(b_i[yt_i == 1], minlength=n_bins)
            neg_hist[i] = np.bincount(b_i[yt_i == 0], minlength=n_bins)
            yh_i = (yp_i >= threshold).astype(np.int64)
            p_tp[i] = int(np.sum((yt_i == 1) & (yh_i == 1)))
            p_fp[i] = int(np.sum((yt_i == 0) & (yh_i == 1)))
            p_fn[i] = int(np.sum((yt_i == 1) & (yh_i == 0)))
            p_brier_sum[i] = float(np.sum((yp_i - yt_i) ** 2))
            p_counts[i] = len(yt_i)

        for _ in range(n_boot):
            sampled = rng.integers(0, n_p, size=n_p)
            ph = np.sum(pos_hist[sampled], axis=0)
            nh = np.sum(neg_hist[sampled], axis=0)
            n_pos = int(np.sum(ph))
            n_neg = int(np.sum(nh))
            if n_pos > 0 and n_neg > 0:
                tps = np.cumsum(ph)
                fps = np.cumsum(nh)
                tpr = np.r_[0.0, tps / n_pos]
                fpr = np.r_[0.0, fps / n_neg]
                aurocs.append(float(np.trapezoid(tpr, fpr)))
                tps_prev = np.r_[0, tps[:-1]]
                rec_diff = (tps - tps_prev) / n_pos
                denom_bin = tps + fps
                prec = np.where(denom_bin > 0, tps / np.maximum(1, denom_bin), 1.0)
                auprcs.append(float(np.sum(rec_diff * prec)))
            tp = int(np.sum(p_tp[sampled]))
            fp = int(np.sum(p_fp[sampled]))
            fn = int(np.sum(p_fn[sampled]))
            denom = 2 * tp + fp + fn
            f1s.append((2.0 * tp / denom) if denom > 0 else 0.0)
            tot_n = int(np.sum(p_counts[sampled]))
            briers.append(float(np.sum(p_brier_sum[sampled]) / tot_n) if tot_n > 0 else 0.0)
    else:
        for _ in range(n_boot):
            sampled = rng.integers(0, n_p, size=n_p)
            idxs = np.concatenate([by_pid[pids[i]] for i in sampled])
            yt = y_t_all[idxs]
            yp = y_p_all[idxs]
            auroc, auprc = _fast_auroc_auprc(yt, yp)
            if not np.isnan(auroc):
                aurocs.append(auroc)
            if not np.isnan(auprc):
                auprcs.append(auprc)
            yhat = (yp >= threshold).astype(np.int64)
            tp = int(np.sum((yt == 1) & (yhat == 1)))
            fp = int(np.sum((yt == 0) & (yhat == 1)))
            fn = int(np.sum((yt == 1) & (yhat == 0)))
            denom = 2 * tp + fp + fn
            f1s.append((2.0 * tp / denom) if denom > 0 else 0.0)
            briers.append(float(np.mean((yp - yt) ** 2)))

    def _ci(vals: list[float]) -> dict[str, float]:
        if not vals:
            return {"mean": float("nan"), "ci95_low": float("nan"), "ci95_high": float("nan")}
        arr = np.asarray(vals, dtype=np.float64)
        return {
            "mean": round(float(np.mean(arr)), 4),
            "ci95_low": round(float(np.percentile(arr, 2.5)), 4),
            "ci95_high": round(float(np.percentile(arr, 97.5)), 4),
        }

    return {
        "n_boot": int(n_boot),
        "n_patients": int(n_p),
        "auroc": _ci(aurocs),
        "auprc": _ci(auprcs),
        "f1": _ci(f1s),
        "brier_score": _ci(briers),
    }


def paired_patient_clustered_bootstrap(
    patient_ids: Sequence[str],
    y_true: np.ndarray,
    y_prob_a: np.ndarray,
    y_prob_b: np.ndarray,
    *,
    n_boot: int = 1000,
    seed: int = 42,
) -> dict[str, dict[str, float]]:
    """Paired patient-clustered bootstrap 95% CIs for (Model A - Model B)."""
    tmp: dict[str, list[int]] = defaultdict(list)
    for idx, pid in enumerate(patient_ids):
        tmp[str(pid)].append(idx)
    pids = sorted(tmp.keys())
    by_pid = {pid: np.asarray(tmp[pid], dtype=np.int64) for pid in pids}
    n_p = len(pids)
    rng = np.random.default_rng(seed)
    yt_all = np.asarray(y_true, dtype=np.int64)
    pa_all = np.asarray(y_prob_a, dtype=np.float64)
    pb_all = np.asarray(y_prob_b, dtype=np.float64)
    if not (len(yt_all) == len(pa_all) == len(pb_all) == len(patient_ids)) or n_p == 0:
        raise ValueError("Paired bootstrap inputs must be non-empty with equal length.")
    if not np.all(np.isin(yt_all, (0, 1))):
        raise ValueError("Paired bootstrap requires binary y_true in {0, 1}.")

    def _hist_setup(yp_all: np.ndarray) -> tuple[np.ndarray, np.ndarray, np.ndarray, np.ndarray]:
        n_bins = 2000
        bins_all = np.clip(((1.0 - yp_all) * (n_bins - 1)).astype(np.int64), 0, n_bins - 1)
        pos_h = np.zeros((n_p, n_bins), dtype=np.int64)
        neg_h = np.zeros((n_p, n_bins), dtype=np.int64)
        bsum = np.zeros(n_p, dtype=np.float64)
        cnt = np.zeros(n_p, dtype=np.int64)
        for i, pid in enumerate(pids):
            idxs = by_pid[pid]
            yt_i, yp_i, b_i = yt_all[idxs], yp_all[idxs], bins_all[idxs]
            pos_h[i] = np.bincount(b_i[yt_i == 1], minlength=n_bins)
            neg_h[i] = np.bincount(b_i[yt_i == 0], minlength=n_bins)
            bsum[i] = float(np.sum((yp_i - yt_i) ** 2))
            cnt[i] = len(yt_i)
        return pos_h, neg_h, bsum, cnt

    def _auc_ap_from_hist(ph: np.ndarray, nh: np.ndarray) -> tuple[float, float]:
        n_pos, n_neg = int(np.sum(ph)), int(np.sum(nh))
        if n_pos == 0 or n_neg == 0:
            return float("nan"), float("nan")
        tps = np.cumsum(ph)
        fps = np.cumsum(nh)
        auroc = float(np.trapezoid(np.r_[0.0, tps / n_pos], np.r_[0.0, fps / n_neg]))
        rec_diff = (tps - np.r_[0, tps[:-1]]) / n_pos
        denom = tps + fps
        prec = np.where(denom > 0, tps / np.maximum(1, denom), 1.0)
        return auroc, float(np.sum(rec_diff * prec))

    d_auc, d_ap, d_br = [], [], []
    if len(yt_all) > 250_000:
        pha, nha, bsa, cnta = _hist_setup(pa_all)
        phb, nhb, bsb, _ = _hist_setup(pb_all)
        for _ in range(n_boot):
            samp = rng.integers(0, n_p, size=n_p)
            auca, apa = _auc_ap_from_hist(np.sum(pha[samp], axis=0), np.sum(nha[samp], axis=0))
            aucb, apb = _auc_ap_from_hist(np.sum(phb[samp], axis=0), np.sum(nhb[samp], axis=0))
            if not (np.isnan(auca) or np.isnan(aucb)):
                d_auc.append(auca - aucb)
            if not (np.isnan(apa) or np.isnan(apb)):
                d_ap.append(apa - apb)
            tot_n = int(np.sum(cnta[samp]))
            if tot_n > 0:
                d_br.append(float((np.sum(bsa[samp]) - np.sum(bsb[samp])) / tot_n))
    else:
        for _ in range(n_boot):
            samp = rng.integers(0, n_p, size=n_p)
            idxs = np.concatenate([by_pid[pids[i]] for i in samp])
            yt = yt_all[idxs]
            auca, apa = _fast_auroc_auprc(yt, pa_all[idxs])
            aucb, apb = _fast_auroc_auprc(yt, pb_all[idxs])
            if not (np.isnan(auca) or np.isnan(aucb)):
                d_auc.append(auca - aucb)
            if not (np.isnan(apa) or np.isnan(apb)):
                d_ap.append(apa - apb)
            d_br.append(float(np.mean((pa_all[idxs] - yt) ** 2) - np.mean((pb_all[idxs] - yt) ** 2)))

    def _ci_d(vals: list[float]) -> dict[str, float]:
        if not vals:
            return {"mean": float("nan"), "ci95_low": float("nan"), "ci95_high": float("nan")}
        arr = np.asarray(vals, dtype=np.float64)
        return {
            "mean": round(float(np.mean(arr)), 4),
            "ci95_low": round(float(np.percentile(arr, 2.5)), 4),
            "ci95_high": round(float(np.percentile(arr, 97.5)), 4),
        }

    return {
        "n_boot": int(n_boot),
        "n_patients": int(n_p),
        "delta_auroc": _ci_d(d_auc),
        "delta_auprc": _ci_d(d_ap),
        "delta_brier": _ci_d(d_br),
    }


def evaluate_event_level_predictions(
    *,
    patient_ids: Sequence[str],
    window_starts_s: np.ndarray,
    window_ends_s: np.ndarray,
    y_prob: np.ndarray,
    valid_gt_events_by_patient: dict[str, list[CanonicalEvent]],
    patient_psg_hours: dict[str, float],
    threshold: float = 0.5,
    min_pred_duration_s: float = 10.0,
    iou_thresholds: Sequence[float] = (0.1, 0.3, 0.5),
    core_stride_s: float | None = 10.0,
) -> dict:
    """Reconstruct predicted events from positive window cores and match 1-to-1 via IoU.

    When ``core_stride_s`` is set (default ``10.0 s`` matching the sliding-window stride),
    each positive window contributes its central ``[mid - stride/2, mid + stride/2)`` slice
    so overlapping ``30 s`` windows do not artificially bridge distinct events separated by
    ``10–20 s`` of normal breathing.
    """
    by_pid: dict[str, list[int]] = defaultdict(list)
    for idx, pid in enumerate(patient_ids):
        by_pid[str(pid)].append(idx)

    total_gt = 0
    total_pred = 0
    total_gt_any_hit = 0
    total_hours = sum(patient_psg_hours.get(pid, 0.0) for pid in by_pid.keys())
    results: dict[str, dict] = {}

    # Reconstruct predicted intervals once per patient
    pred_by_pid: dict[str, list[tuple[float, float]]] = {}
    for pid, idxs in sorted(by_pid.items()):
        pos_ivs = []
        for i in idxs:
            if float(y_prob[i]) >= threshold:
                ws, we = float(window_starts_s[i]), float(window_ends_s[i])
                if core_stride_s is not None and (we - ws) > core_stride_s:
                    mid = 0.5 * (ws + we)
                    pos_ivs.append((mid - 0.5 * core_stride_s, mid + 0.5 * core_stride_s))
                else:
                    pos_ivs.append((ws, we))
        merged_preds = [
            (s, e) for s, e in merge_intervals(pos_ivs) if (e - s) >= min_pred_duration_s - 1e-6
        ]
        pred_by_pid[pid] = merged_preds
        total_pred += len(merged_preds)
        gt_list = valid_gt_events_by_patient.get(pid, [])
        total_gt += len(gt_list)
        for ev in gt_list:
            if any(min(ev.offset_abs_seconds, pe) > max(ev.onset_abs_seconds, ps) for ps, pe in merged_preds):
                total_gt_any_hit += 1

    for iou_thr in iou_thresholds:
        tp_matches = 0
        for pid in sorted(by_pid.keys()):
            gt_ivs = [
                (ev.onset_abs_seconds, ev.offset_abs_seconds)
                for ev in valid_gt_events_by_patient.get(pid, [])
            ]
            pr_ivs = pred_by_pid.get(pid, [])
            # Greedy 1-to-1 matching sorted by descending IoU
            candidates: list[tuple[float, int, int]] = []
            for gi, (gs, ge) in enumerate(gt_ivs):
                for pi, (ps, pe) in enumerate(pr_ivs):
                    inter = max(0.0, min(ge, pe) - max(gs, ps))
                    if inter <= 0.0:
                        continue
                    union = max(ge, pe) - min(gs, ps)
                    iou = inter / union if union > 0.0 else 0.0
                    if iou >= iou_thr - 1e-9:
                        candidates.append((iou, gi, pi))
            candidates.sort(key=lambda x: -x[0])
            used_g, used_p = set(), set()
            for _, gi, pi in candidates:
                if gi not in used_g and pi not in used_p:
                    used_g.add(gi)
                    used_p.add(pi)
                    tp_matches += 1

        fp = total_pred - tp_matches
        fn = total_gt - tp_matches
        sens = tp_matches / total_gt if total_gt > 0 else 0.0
        prec = tp_matches / total_pred if total_pred > 0 else 0.0
        f1 = (2 * prec * sens / (prec + sens)) if (prec + sens) > 0 else 0.0
        fa_hr = fp / total_hours if total_hours > 0 else 0.0
        results[f"iou_{iou_thr:.1f}"] = {
            "gt_events": int(total_gt),
            "pred_events": int(total_pred),
            "matched_tp": int(tp_matches),
            "unmatched_fp": int(fp),
            "missed_fn": int(fn),
            "event_sensitivity": round(float(sens), 4),
            "event_precision": round(float(prec), 4),
            "event_f1": round(float(f1), 4),
            "false_alarms_per_hour": round(float(fa_hr), 3),
        }

    return {
        "threshold": float(threshold),
        "total_psg_hours": round(float(total_hours), 3),
        "gt_event_any_overlap_recall": round(float(total_gt_any_hit / total_gt), 4) if total_gt > 0 else 0.0,
        "by_iou": results,
    }
