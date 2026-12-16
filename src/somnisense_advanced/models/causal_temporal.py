"""Strict causal 1D-CNN, TCN, and unidirectional GRU temporal models for Phase 4B."""

from __future__ import annotations

import hashlib
import json
import os
import tempfile
from dataclasses import asdict
from pathlib import Path
from typing import Optional, Sequence

import numpy as np
import torch
import torch.nn as nn
import torch.nn.functional as F

from somnisense_advanced.evaluation.postprocessing import HysteresisConfig
from somnisense_advanced.preprocessing.causal_sequence import CausalPatientSequence


class CausalConv1d(nn.Module):
    """1D convolution strictly left-padded so output at t depends solely on <= t."""

    def __init__(self, in_channels: int, out_channels: int, kernel_size: int, dilation: int = 1) -> None:
        super().__init__()
        self.pad = (kernel_size - 1) * dilation
        self.conv = nn.Conv1d(
            in_channels,
            out_channels,
            kernel_size=kernel_size,
            dilation=dilation,
            padding=0,
        )

    def forward(self, x: torch.Tensor) -> torch.Tensor:
        if self.pad > 0:
            x = F.pad(x, (self.pad, 0))
        return self.conv(x)


class ChannelLayerNorm(nn.Module):
    """Per-timestep normalization strictly across channels (zero temporal leakage across t)."""

    def __init__(self, channels: int) -> None:
        super().__init__()
        self.ln = nn.LayerNorm(channels)

    def forward(self, x: torch.Tensor) -> torch.Tensor:
        # x: [B, C, T] -> normalize solely along C at each timestep t independently
        return self.ln(x.transpose(1, 2)).transpose(1, 2)


class _CausalResidualBlock(nn.Module):
    """Residual dilated causal block using per-timestep ChannelLayerNorm."""

    def __init__(self, channels: int, kernel_size: int, dilation: int, dropout: float = 0.1) -> None:
        super().__init__()
        self.c1 = CausalConv1d(channels, channels, kernel_size=kernel_size, dilation=dilation)
        self.n1 = ChannelLayerNorm(channels)
        self.c2 = CausalConv1d(channels, channels, kernel_size=kernel_size, dilation=dilation)
        self.n2 = ChannelLayerNorm(channels)
        self.drop = nn.Dropout(dropout)

    def forward(self, x: torch.Tensor) -> torch.Tensor:
        h = self.drop(F.gelu(self.n1(self.c1(x))))
        h = self.drop(F.gelu(self.n2(self.c2(h))))
        return x + h


class CausalCNN1D(nn.Module):
    """Lightweight causal 1D-CNN (< 200k params) with ~121 s receptive field at 1 Hz."""

    def __init__(self, in_channels: int, hidden_channels: int = 64, dropout: float = 0.1) -> None:
        super().__init__()
        # RF = 1 + 6*(1 + 2 + 4 + 8 + 5) = 121 seconds
        self.stem = nn.Sequential(
            CausalConv1d(in_channels, hidden_channels, kernel_size=7, dilation=1),
            ChannelLayerNorm(hidden_channels),
            nn.GELU(),
        )
        self.layers = nn.ModuleList(
            [
                nn.Sequential(
                    CausalConv1d(hidden_channels, hidden_channels, kernel_size=7, dilation=d),
                    ChannelLayerNorm(hidden_channels),
                    nn.GELU(),
                    nn.Dropout(dropout),
                )
                for d in (2, 4, 8, 5)
            ]
        )
        self.head = nn.Conv1d(hidden_channels, 1, kernel_size=1)

    def forward(self, x: torch.Tensor) -> torch.Tensor:
        h = self.stem(x)
        for blk in self.layers:
            h = h + blk(h)
        return self.head(h).squeeze(1)


class CausalTCN(nn.Module):
    """Residual dilated causal TCN (< 500k params) with ~187 s receptive field at 1 Hz."""

    def __init__(self, in_channels: int, hidden_channels: int = 64, dropout: float = 0.1) -> None:
        super().__init__()
        # RF: stem(7) + 2*6*(1 + 2 + 4 + 8) = 7 + 180 = 187 seconds
        self.stem = nn.Sequential(
            CausalConv1d(in_channels, hidden_channels, kernel_size=7, dilation=1),
            ChannelLayerNorm(hidden_channels),
            nn.GELU(),
        )
        self.blocks = nn.Sequential(
            *[_CausalResidualBlock(hidden_channels, kernel_size=7, dilation=d, dropout=dropout) for d in (1, 2, 4, 8)]
        )
        self.head = nn.Conv1d(hidden_channels, 1, kernel_size=1)

    def forward(self, x: torch.Tensor) -> torch.Tensor:
        h = self.blocks(self.stem(x))
        return self.head(h).squeeze(1)


class CausalGRU(nn.Module):
    """Unidirectional causal stem + GRU (zero bidirectional lookahead)."""

    def __init__(self, in_channels: int, hidden_channels: int = 64, dropout: float = 0.1) -> None:
        super().__init__()
        self.stem = nn.Sequential(
            CausalConv1d(in_channels, hidden_channels, kernel_size=7, dilation=1),
            ChannelLayerNorm(hidden_channels),
            nn.GELU(),
        )
        self.gru = nn.GRU(
            input_size=hidden_channels,
            hidden_size=hidden_channels,
            num_layers=2,
            batch_first=True,
            dropout=dropout,
            bidirectional=False,
        )
        self.head = nn.Linear(hidden_channels, 1)

    def forward(self, x: torch.Tensor) -> torch.Tensor:
        # x: [B, C, T] -> [B, T, H]
        h = self.stem(x).transpose(1, 2)
        out, _ = self.gru(h)
        return self.head(out).squeeze(-1)


def count_trainable_parameters(model: nn.Module) -> int:
    return sum(p.numel() for p in model.parameters() if p.requires_grad)


def fit_train_channel_stats(
    train_seqs: Sequence[CausalPatientSequence],
    modality_mode: str,
) -> dict[str, tuple[float, float]]:
    """Compute normalization mean/std strictly across valid samples of training patients only."""
    if modality_mode not in ("spo2_only", "spo2_hr", "spo2_hr_flow"):
        raise ValueError(f"Unsupported modality_mode: {modality_mode!r}")
    def _accum(arrays: list[np.ndarray], masks: list[np.ndarray]) -> tuple[float, float]:
        tot_sum = 0.0
        tot_sq = 0.0
        tot_n = 0
        for a, m in zip(arrays, masks):
            v = a[m > 0.5].astype(np.float64)
            if len(v) > 0:
                tot_sum += float(np.sum(v))
                tot_sq += float(np.sum(v * v))
                tot_n += len(v)
        if tot_n == 0:
            return 0.0, 1.0
        mean = tot_sum / tot_n
        var = max(1e-6, (tot_sq / tot_n) - (mean * mean))
        return float(mean), float(np.sqrt(var))

    stats: dict[str, tuple[float, float]] = {}
    stats["spo2"] = _accum([s.spo2_raw for s in train_seqs], [s.spo2_mask for s in train_seqs])
    if modality_mode in ("spo2_hr", "spo2_hr_flow"):
        stats["hr"] = _accum([s.hr_raw for s in train_seqs], [s.hr_mask for s in train_seqs])
    if modality_mode == "spo2_hr_flow":
        stats["flow_mean"] = _accum(
            [s.flow_mean_raw for s in train_seqs if s.flow_mean_raw is not None],
            [s.flow_mask for s in train_seqs if s.flow_mask is not None],
        )
        stats["flow_rms"] = _accum(
            [s.flow_rms_raw for s in train_seqs if s.flow_rms_raw is not None],
            [s.flow_mask for s in train_seqs if s.flow_mask is not None],
        )
    return stats


def build_standardized_channels(
    seq: CausalPatientSequence,
    stats: dict[str, tuple[float, float]],
    modality_mode: str,
) -> np.ndarray:
    """Build [C, T] standardized channels with explicit validity masks (missing -> 0.0 post-std)."""
    if modality_mode not in ("spo2_only", "spo2_hr", "spo2_hr_flow"):
        raise ValueError(f"Unsupported modality_mode: {modality_mode!r}")
    def _std(raw: np.ndarray, mask: np.ndarray, key: str) -> np.ndarray:
        mu, sd = stats[key]
        out = np.zeros_like(raw, dtype=np.float32)
        ok = mask > 0.5
        out[ok] = ((raw[ok] - mu) / sd).astype(np.float32)
        return out

    chans = [_std(seq.spo2_raw, seq.spo2_mask, "spo2"), seq.spo2_mask]
    if modality_mode in ("spo2_hr", "spo2_hr_flow"):
        chans.extend([_std(seq.hr_raw, seq.hr_mask, "hr"), seq.hr_mask])
    if modality_mode == "spo2_hr_flow":
        if seq.flow_mean_raw is None or seq.flow_rms_raw is None or seq.flow_mask is None:
            raise ValueError(f"Flow_DR missing for patient {seq.patient_id} in modality_mode='spo2_hr_flow'")
        chans.extend(
            [
                _std(seq.flow_mean_raw, seq.flow_mask, "flow_mean"),
                _std(seq.flow_rms_raw, seq.flow_mask, "flow_rms"),
                seq.flow_mask,
            ]
        )
    return np.stack(chans, axis=0)


def split_contiguous_segments(seq: CausalPatientSequence) -> list[slice]:
    """Return contiguous slices bounded by long (> 60s) SpO2 gaps (for causal state reset)."""
    segs: list[slice] = []
    seg_ids = seq.segment_id_1hz
    if len(seg_ids) == 0:
        return segs
    start = 0
    cur = int(seg_ids[0])
    for i in range(1, len(seg_ids)):
        if int(seg_ids[i]) != cur:
            segs.append(slice(start, i))
            start = i
            cur = int(seg_ids[i])
    segs.append(slice(start, len(seg_ids)))
    return segs


def sample_causal_training_chunks(
    seqs: Sequence[CausalPatientSequence],
    stats: dict[str, tuple[float, float]],
    modality_mode: str,
    *,
    chunk_len: int = 360,
    warmup_len: int = 120,
    stride: int = 180,
) -> tuple[np.ndarray, np.ndarray]:
    """Generate fixed-length training chunks within single patient segments (never across patients)."""
    X_chunks: list[np.ndarray] = []
    y_chunks: list[np.ndarray] = []

    for seq in seqs:
        X_full = build_standardized_channels(seq, stats, modality_mode)
        y_full = seq.y_1hz
        for sl in split_contiguous_segments(seq):
            seg_len = sl.stop - sl.start
            if seg_len < chunk_len:
                continue
            starts = list(range(sl.start, sl.stop - chunk_len + 1, stride))
            tail = sl.stop - chunk_len
            if starts[-1] < tail:
                starts.append(tail)
            for pos in starts:
                y_sub = y_full[pos : pos + chunk_len].copy()
                # Mask warmup region so loss supervises only full-RF outputs [warmup_len:]
                y_sub[:warmup_len] = -1
                if np.any(y_sub >= 0):
                    X_chunks.append(X_full[:, pos : pos + chunk_len])
                    y_chunks.append(y_sub)

    if not X_chunks:
        raise ValueError("No valid training chunks generated from provided sequences.")
    return np.stack(X_chunks, axis=0), np.stack(y_chunks, axis=0)


@torch.no_grad()
def predict_patient_sequence_causal(
    model: nn.Module,
    seq: CausalPatientSequence,
    stats: dict[str, tuple[float, float]],
    modality_mode: str,
    device: torch.device,
) -> np.ndarray:
    """Run strictly causal per-segment inference over one patient's 1 Hz recording."""
    model.eval()
    X_full = build_standardized_channels(seq, stats, modality_mode)
    probs = np.zeros(len(seq.t_abs_1hz), dtype=np.float32)
    for sl in split_contiguous_segments(seq):
        if sl.stop <= sl.start:
            continue
        xt = torch.from_numpy(X_full[:, sl][None, :, :]).to(device)
        logits = model(xt)
        probs[sl] = torch.sigmoid(logits).squeeze(0).detach().cpu().numpy().astype(np.float32)
    return probs


def build_temporal_model(arch: str, in_channels: int, hidden_channels: int = 64) -> nn.Module:
    if arch == "causal_cnn":
        return CausalCNN1D(in_channels=in_channels, hidden_channels=hidden_channels)
    if arch == "causal_tcn":
        return CausalTCN(in_channels=in_channels, hidden_channels=hidden_channels)
    if arch == "causal_gru":
        return CausalGRU(in_channels=in_channels, hidden_channels=hidden_channels)
    raise ValueError(f"Unsupported architecture: {arch!r}")


def save_oof_predictions_atomic(
    out_path: Path,
    *,
    patient_pseudonyms: np.ndarray,
    timestamps_abs_s: np.ndarray,
    y_true: np.ndarray,
    y_prob: np.ndarray,
    outer_fold: np.ndarray,
    spo2_valid_mask: np.ndarray,
    hr_valid_mask: np.ndarray,
    experiment_id: str,
    model_id: str,
    causality_mode: str = "strict_causal_0s_lookahead",
) -> None:
    """Atomically write compressed OOF predictions and verify readability prior to swap."""
    n = len(y_prob)
    arrays = {
        "patient_pseudonym": np.asarray(patient_pseudonyms, dtype=str),
        "timestamp_abs_s": np.asarray(timestamps_abs_s, dtype=np.float64),
        "y_true": np.asarray(y_true, dtype=np.int8),
        "y_prob": np.asarray(y_prob, dtype=np.float32),
        "outer_fold": np.asarray(outer_fold, dtype=np.int8),
        "spo2_valid_mask": np.asarray(spo2_valid_mask, dtype=np.uint8),
        "hr_valid_mask": np.asarray(hr_valid_mask, dtype=np.uint8),
    }
    for name, arr in arrays.items():
        if len(arr) != n:
            raise ValueError(f"OOF array {name!r} length {len(arr)} != expected {n}")

    out_path.parent.mkdir(parents=True, exist_ok=True)
    fd, tmp_name = tempfile.mkstemp(prefix=".oof_", suffix=".npz", dir=str(out_path.parent))
    os.close(fd)
    tmp_path = Path(tmp_name)
    try:
        np.savez_compressed(
            tmp_path,
            **arrays,
            experiment_id=np.array([experiment_id], dtype=str),
            model_id=np.array([model_id], dtype=str),
            causality_mode=np.array([causality_mode], dtype=str),
        )
        with np.load(tmp_path, allow_pickle=False) as loaded:
            if int(len(loaded["y_prob"])) != int(n):
                raise IOError(f"Saved OOF verification mismatch: {len(loaded['y_prob'])} != {n}")
        os.replace(tmp_path, out_path)
    finally:
        if tmp_path.exists():
            tmp_path.unlink(missing_ok=True)


def save_frozen_causal_artifact(
    out_dir: Path,
    *,
    model: nn.Module,
    arch: str,
    modality_mode: str,
    in_channels: int,
    hidden_channels: int,
    stats: dict[str, tuple[float, float]],
    hysteresis: HysteresisConfig,
    training_metadata: dict,
) -> Path:
    """Freeze a source model as pure tensor weights + JSON metadata (no arbitrary pickle)."""
    out_dir.mkdir(parents=True, exist_ok=True)
    weights_path = out_dir / "model_weights.pt"
    tensor_state = {k: v.detach().cpu().contiguous() for k, v in model.state_dict().items()}
    torch.save(tensor_state, weights_path)

    # Verify strict weights_only=True reload immediately
    reloaded = torch.load(weights_path, map_location="cpu", weights_only=True)
    if set(reloaded.keys()) != set(tensor_state.keys()):
        raise IOError("Frozen weights reload key mismatch.")
    weights_sha256 = hashlib.sha256(weights_path.read_bytes()).hexdigest()

    meta = {
        "arch": arch,
        "modality_mode": modality_mode,
        "in_channels": int(in_channels),
        "hidden_channels": int(hidden_channels),
        "n_params": int(count_trainable_parameters(model)),
        "scaler_stats": {k: [float(v[0]), float(v[1])] for k, v in stats.items()},
        "hysteresis": asdict(hysteresis),
        "weights_filename": weights_path.name,
        "weights_sha256": weights_sha256,
        "training_metadata": training_metadata,
    }
    meta_path = out_dir / "frozen_model_manifest.json"
    meta_path.write_text(json.dumps(meta, indent=2), encoding="utf-8")
    return meta_path


def load_frozen_causal_artifact(
    artifact_dir: Path,
    device: torch.device,
) -> tuple[nn.Module, dict[str, tuple[float, float]], HysteresisConfig, dict]:
    """Load frozen source model safely via weights_only=True and verify SHA-256 checksum."""
    meta_path = artifact_dir / "frozen_model_manifest.json"
    meta = json.loads(meta_path.read_text(encoding="utf-8"))
    weights_path = artifact_dir / meta["weights_filename"]
    actual_sha256 = hashlib.sha256(weights_path.read_bytes()).hexdigest()
    if actual_sha256 != meta["weights_sha256"]:
        raise ValueError(f"Checksum mismatch for {weights_path}: {actual_sha256} != {meta['weights_sha256']}")

    model = build_temporal_model(
        meta["arch"],
        in_channels=int(meta["in_channels"]),
        hidden_channels=int(meta["hidden_channels"]),
    )
    state_dict = torch.load(weights_path, map_location=device, weights_only=True)
    model.load_state_dict(state_dict)
    model.to(device)
    model.eval()

    stats = {k: (float(v[0]), float(v[1])) for k, v in meta["scaler_stats"].items()}
    h_raw = meta["hysteresis"]
    hyst = HysteresisConfig(
        smooth_s=int(h_raw["smooth_s"]),
        t_enter=float(h_raw["t_enter"]),
        t_exit=float(h_raw["t_exit"]),
        merge_gap_s=int(h_raw["merge_gap_s"]),
        min_dur_s=float(h_raw["min_dur_s"]),
    )
    return model, stats, hyst, meta
