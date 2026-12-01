# Target System Architecture — SOMNISENSE ADVANCED

**Architecture Mode:** Research-First Modular Multimodal Pipeline (Phase 2–5) with Clean Deployment Boundary (Phase 6+)  
**Compute Target:** Windows 11, Intel Core i7-14650HX, 16 GB RAM, NVIDIA RTX 5050 Laptop GPU (`8,151 MiB` VRAM, 115W TGP), `I:\SOMNISENSE_ADVANCED_DATA\`  
**Reference Date:** 1 December 2026  

---

## 1. End-to-End Architecture Overview

```mermaid
flowchart TB
    subgraph S1["1-4. Ingestion, Provenance, Alignment & Ontology (Offline / Streaming)"]
        R["1. Dataset-Specific Readers<br/>(PSG-Audio EDF/WAV/RML, SciDB 19070, MESA, UCDDB, OSASUD)"]
        P["2. Data Provenance & SHA-256 Manifests<br/>(Immutable I:\raw\ + Pseudonymized IDs)"]
        T["3. Canonical Timeline & Sync<br/>(1 Hz Phys Grid + Acoustic-Lag Alignment)"]
        O["4. Event Ontology & Harmonizer<br/>(OSA / CSA / MSA / Hypopnea / Snore Aux)"]
        R --> P --> T --> O
    end

    subgraph S2["5-9. Signal Quality & Dual-Branch Preprocessing (Disk-Cached on I:\)"]
        SQI["5. Continuous Signal Quality Engine (SQI v2)<br/>(Non-destructive quality vectors + resaturation-safe logic)"]
        PP["6. Physiological Signal Processing<br/>(1 Hz SpO2/HR + ECG/PPG/Effort where present)"]
        FE["7. Physiological Feature Engineering<br/>(Causal window + multi-scale/lagged features)"]
        AP["8. Respiratory-Audio Processing<br/>(Chunked 16 kHz resampling, DC/bandpass, RMS/VAD)"]
        SPEC["9. STFT & Log-Mel Spectrogram Cache<br/>(Bounded chunks cached on I:\spectrogram_cache\)"]
        T --> SQI
        T --> PP --> FE
        T --> AP --> SPEC
    end

    subgraph S3["10-14. Modeling, SQI-Aware Fusion, Calibration & Event Localization"]
        PM["10a. Physiological Models<br/>(LR Baseline, CatBoost, EBM, TabPFN*, Compact Temporal DL*)"]
        AM["10b. Audio Models<br/>(Spectrogram CNN, Compact ResNet, CNN+Temporal*)"]
        FUS["11. Multimodal Fusion & Modality Dropout<br/>(Early / Late / Quality-Weighted / SQI-Gated)"]
        CAL["12. Out-of-Fold Calibration & Uncertainty<br/>(Temperature / Platt Scaling + Modality Entropy)"]
        XAI["13. Explainability<br/>(EBM/SHAP + Modality Gate Attribution + Saliency)"]
        EVT["14. Event-Level Inference & Evaluation<br/>(10 s Min Filter, 1-to-1 IoU Matching, Onset/Offset)"]
        FE --> PM
        SPEC --> AM
        SQI --> FUS
        PM --> FUS
        AM --> FUS
        FUS --> CAL --> EVT
        FUS --> XAI
    end

    subgraph S4["15-17. Packaging & Future Application/Wearable Interfaces (Phase 6+)"]
        PKG["15. Validated Research Model Packaging<br/>(Immutable Checksummed Artifacts + Schema Contracts)"]
        APP["16. Future Advanced Application Integration<br/>(Decoupled Inference Service — Zero Basic Runtime Deps)"]
        HW["17. Future Wearable / Hardware Interfaces<br/>(PPG/SpO2 + Bedside/Wearable Mic Adapter Contract)"]
        EVT --> PKG --> APP
        HW --> APP
    end
```

*\*Subject to experimental justification and hardware feasibility constraints documented in Sections 3–5.*

---

## 2. Seventeen Core Component Specifications

1. **Dataset-Specific Readers:** Streaming parsers per cohort (`PSG-Audio` EDF+WAV+RML, `ScienceDB 19070` WAV/MP3+CSV+JSON, `MESA` EDF+Profusion/NSRR XML, `UCDDB` `.rec` EDF+`.txt`, `OSASUD` isolated `.pickle` converter). Never load entire multi-channel overnight EDFs or 48 kHz stereo WAVs fully into 16 GB RAM at once.
2. **Data Provenance & Immutable Source Records:** SHA-256 verification at ingestion (`I:\SOMNISENSE_ADVANCED_DATA\manifests\`), pseudonymized subject keys, strict raw immutability inside `I:\...\raw\`.
3. **Canonical Timeline & Signal Synchronization:** Map all physiological streams to a canonical `1 Hz` (and optional `32–256 Hz` waveform) UTC/relative timeline alongside acoustic frame indices. Maintain a **hard architectural separation** between:
   - *Retrospective PSG Research Mode:* May inspect `[t - 60s, t + Δ_lag]` strictly in offline PSG studies to quantify circulatory $\text{SpO}_2$ lag (10–30 s post-onset) relative to acoustic/airflow onset.
   - *Causal Online / Wearable Mode:* Strictly restricted to `[t - 60s, t]`; **never accesses future physiological or acoustic samples (`t' > t`)**. Retrospective lag compensation is physically blocked from the online/wearable inference contract.
4. **Respiratory-Event Ontology & Annotation Alignment:** Canonical schema (`subject_id`, `onset_s`, `offset_s`, `event_type ∈ {OSA, CSA, MSA, HYPOPNEA}`, `scoring_rule ∈ {AASM_3PCT, AASM_4PCT, LEGACY_THERMISTOR, CLASS_III_NO_EEG}`, `sleep_stage`, `snore_aux`).
5. **Signal-Quality Assessment (SQI v2):** Replaces Basic's hard binary SQE gate (which rejected `7.95%` of true apneas due to resaturation slopes) with **continuous, non-destructive quality vectors** $\mathbf{q}_t = [q_t^{\text{spo2}}, q_t^{\text{hr}}, q_t^{\text{effort}}, q_t^{\text{audio}}]$:
   - *Physiological SQI:* Missingness fraction, flatline run length, out-of-range fraction, high-frequency jitter, **resaturation-aware slope differentiation** (distinguishing smooth monotonic post-nadir recovery from erratic sensor disconnects).
   - *Acoustic SQI:* Signal-to-noise ratio (SNR) estimate, clipping saturation fraction, broadband impulse/transient bursts, microphone silence/disconnect detection.
6. **Physiological Signal Processing:** Causal artifact flagging (no silent interpolation of raw missing samples), device-neutral 1 Hz aggregation, optional PPG/ECG/respiratory-effort envelope extraction on cohorts that provide raw waveforms (`PSG-Audio`, `MESA`, `UCDDB`, `OSASUD`).
7. **Physiological Feature Engineering:**
   - Re-implement Model C's 16 features with audited bug fixes (`AUD-006`: normalize `spo2_time_below_*` by valid sample fraction; consistent `ddof=1` OLS slope; retain unfixed Model C parity branch solely for reference comparison).
   - Add multi-scale causal desaturation slopes, recovery-area hypoxic burden, lagged HR–$\text{SpO}_2$ cross-correlation (deferred Model D hypotheses), and device-robust HRV/pulse-rate dispersion features.
8. **Respiratory-Audio Processing:** Streamed decoding (`soundfile` / `torchaudio` chunked), deterministic resampling to canonical `16 kHz` mono for cross-device comparability (matching ScienceDB voice recorder and standard speech/acoustic models, while keeping 48 kHz spectral ablation optional on `PSG-Audio`), DC removal, pre-emphasis/bandpass filtering (`50 Hz – 7.5 kHz`), per-recording robust RMS/median gain normalization to mitigate mic-gain/distance shifts.
9. **STFT & Log-Mel Spectrogram Generation:** Extract compact float16/float32 Log-Mel spectrograms (e.g., 64 Mel bins, 25 ms window, 10 ms hop -> 100 frames/s) in fixed chunks, cached on `I:\SOMNISENSE_ADVANCED_DATA\spectrogram_cache\` with manifest checksums so 48 kHz raw WAVs do not stay resident in RAM/VRAM.
10. **Independent Physiological & Audio Models (Unimodal Baselines):**
    - *Physiological Candidates:*
      1. **L2 Logistic Regression** (Model C parity & bug-fixed reference).
      2. **CatBoost** (CPU/GPU tabular baseline handling `NaN` missingness natively without median-imputation artifacts).
      3. **Explainable Boosting Machine (EBM)** (glass-box additive + pairwise interaction baseline for transparent clinical feature inspection).
      4. **TabPFN** *(strictly conditional)*: Subject to version feasibility, sample-count caps (subsampling or per-fold prototype distillation since standard TabPFN targets smaller tabular regimes $\le 10\text{k}$–$50\text{k}$ rows depending on v2 release), and pinned Python compatibility (`uv` Python 3.11/3.12 rather than system Python 3.15.2).
      5. **Compact Temporal DL (1D CNN / TCN / BiGRU)** *(only if justified)*: Evaluated against CatBoost/EBM on multi-resolution 1 Hz–32 Hz sequences to test whether end-to-end temporal modeling outperforms engineered features.
    - *Audio Candidates:*
      1. **Spectrogram 2D CNN** (compact depthwise-separable / lightweight conv blocks).
      2. **Compact ResNet** (e.g., ResNet-18 / lightweight channel-scaled ResNet on Log-Mel patches).
      3. **CNN + Temporal Model (TCN / GRU / lightweight Transformer)** *(only if experimental evidence shows frame-level event boundary gains over pure 2D CNN)*.
11. **Multimodal Fusion & Missing-Modality Strategies:** Compare systematically under identical outer folds:
    - **Early Fusion:** Concatenated acoustic embeddings + physiological features/embeddings.
    - **Late Fusion:** Weighted/meta-learned combination of unimodal calibrated logits.
    - **Quality-Aware Weighted Fusion:** Dynamic reliability weighting $w_m(\mathbf{q}_t) \in [0, 1]$ modulated by continuous SQI $\mathbf{q}_t$.
    - **Gated Fusion (Cross-Modal + SQI Gate):** Learned gating network taking unimodal representations + explicit SQI vector $\mathbf{q}_t$ + availability mask $\mathbf{m}_t$, enforcing fallback to intact modalities when $\mathbf{q}_t^{(m)} \to 0$.
    - **Missing-Modality Training:** Structured modality dropout (randomly masking audio, $\text{SpO}_2$, or HR during training) and synthetic SNR/burst corruption so the fusion head learns graceful degradation rather than co-adaptation.
12. **Calibration & Uncertainty Estimation:** Fold-isolated temperature scaling / Platt scaling / isotonic calibration + predictive entropy / modality-disagreement score (`|p_audio - p_phys|`) surfaced as an abstention/review indicator.
13. **Explainability:** Global & local feature contributions (EBM shape functions, CatBoost TreeSHAP), explicit **SQI gate weight trajectories** ($\alpha_{\text{audio}}(t), \alpha_{\text{phys}}(t)$) showing *which modality drove each second's prediction*, and spectrogram Grad-CAM / temporal saliency on representative events.
14. **Event-Level Inference & Evaluation:** Post-processing pipeline converting calibrated dense frame scores into discrete events ($\ge 10\text{ s}$ duration filter, bipartite 1-to-1 IoU matching, subtype decoding, patient AHI summary).
15. **Validated Research Model Packaging:** Versioned, SHA-256-sealed model bundles (`weights`, `feature_schema.json`, `sqi_config.json`, `calibrator`, `card.md`) strictly verified against outer-test leakage.
16. **Future Advanced Application Integration:** Clean Python/ONNX inference interface decoupled from Basic's Docker stack (zero runtime coupling to Basic).
17. **Future Wearable / Hardware Interfaces:** Abstract **strictly causal** streaming sensor contract (`1 Hz` PPG/$\text{SpO}_2$/HR + optional `16 kHz` audio frame buffer + channel SQI flags, using `<= t` history only) supporting future wearable ring/watch + bedside phone integration in Phase 6+.

---

## 3. Quality-Aware Fusion Formulation (Design Principle)

At each temporal step $t$, given unimodal logits $z_t^{\text{phys}}$, $z_t^{\text{audio}}$ (or latent embeddings $\mathbf{h}_t^{\text{phys}}, \mathbf{h}_t^{\text{audio}}$) and continuous quality vectors $\mathbf{q}_t^{\text{phys}}, \mathbf{q}_t^{\text{audio}}$ with availability masks $m_t^{\text{phys}}, m_t^{\text{audio}} \in \{0, 1\}$:

- If a modality is absent ($m_t^{(k)} = 0$) or critically corrupted ($q_t^{(k)} < \epsilon_{\text{hard}}$), its gate weight is clamped to $0$ and the active surviving modality branch carries inference cleanly without `NaN` propagation or Basic-style total-window rejection (`AUD-001` fix).
- When both modalities are reliable, the gate learns complementarity (e.g., weighting acoustic features higher for onset localization and snoring/flow-limitation hypopneas, while weighting physiological $\text{SpO}_2$/effort features higher for silent central apneas or ambient-noise bursts).

---

## 4. Hardware & Memory Feasibility Constraints

Designed explicitly around verified local workstation limits (**16 GB RAM**, **RTX 5050 8 GB VRAM**):
- **VRAM Budget (`8,151 MiB`):** Audio CNN/ResNet/CNN+Temporal models must keep parameter counts compact ($\le 5\text{M}$–$15\text{M}$ params), use PyTorch AMP (`bf16`/`fp16` mixed precision), gradient accumulation if needed, and chunk durations of `30–60 s` (never full-night 8-hour spectrograms in GPU memory).
- **RAM Budget (`16 GB`):** Use memory-mapped/chunked EDF/WAV readers (`float32`/`float16` caches), stream one patient recording at a time during feature/spectrogram extraction, and run CPU-friendly tabular baselines (`CatBoost`, `EBM`) without keeping raw 48 kHz audio arrays in RAM.
- **Python Compatibility:** Verified system Python is `3.15.2`; Phase 2+ `uv` environment setup must pin a wheel-supported version (e.g., Python `3.11` or `3.12`) so PyTorch CUDA (Blackwell/RTX 50-series support), CatBoost, InterpretML (EBM), and TabPFN install cleanly without source builds.
