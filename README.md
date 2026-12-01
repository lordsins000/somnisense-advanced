# SOMNISENSE ADVANCED

**Working Title:** *SOMNISENSE ADVANCED: A Quality-Aware Multimodal AI Framework for Sleep-Related Respiratory Event Detection Using Synchronized Audio and Physiological Signals*  
**Current Phase:** Phase 1 — Research Foundation, Baseline Audit, Dataset Feasibility & Architecture Design  
**Classification:** T3 — Scientific Research & Architecture  
**Reference Date:** 1 December 2026  

---

## 1. Project Purpose & Research Direction

SOMNISENSE ADVANCED is an independent, research-first successor to the completed and frozen **SOMNISENSE Basic** system. Whereas SOMNISENSE Basic delivers a 5-container clinical monitoring stack powered by a 16-feature logistic regression pipeline (`phase7_model_c:1.0.0`) operating exclusively on 1 Hz pulse oximetry ($\text{SpO}_2$) and heart rate ($\text{HR}$), SOMNISENSE ADVANCED investigates whether **temporally aligned respiratory audio and physiological signals**, fused through **explicit signal-quality-aware and missing-modality-adaptive mechanisms**, improve:

1. **Event-level respiratory detection and temporal localization** (onset/offset boundaries, IoU-matched Event F1, subtype discrimination across obstructive apnea, central/mixed apnea, and hypopnea).
2. **Probability calibration and uncertainty estimation** (Brier score, Log Loss, calibration intercept/slope, ECE).
3. **Cross-device and cross-cohort generalization** across tracheal/ambient PSG microphones, consumer smartphone/voice-recorder microphones, and heterogeneous oximetry/ECG hardware.
4. **Graceful degradation under noisy, corrupted, or missing modalities**, without relying on black-box complexity where calibrated tabular or compact architectures suffice.

All clinical/research claims in Phase 1 are framed as testable scientific hypotheses grounded in verified baseline audits and peer-reviewed literature (2021–2026).

---

## 2. Authoritative Workspace & Isolation Boundaries

| Boundary | Verified Path / Status | Policy |
|---|---|---|
| **Advanced Project Root** | `C:\Users\LORD\Downloads\Advanced_Minor\SOMNISENSE_ADVANCED` | Sole authorized development workspace for code, docs, configs, and Git |
| **Research Data Root (Proposed)** | `I:\SOMNISENSE_ADVANCED_DATA\` | Proposed external data root for raw/cached data in Phase 2+ (**not created in Phase 1**) |
| **SOMNISENSE Basic Reference** | `C:\Users\LORD\Downloads\Minor_Project\SomniSense` & `SomniSense_Team` | **Completed & frozen.** Strictly read-only reference; zero runtime dependencies or code copying |
| **Excluded Volume (`F:`)** | `F:\` (BlackBox) | **Explicitly excluded.** Never accessed, inspected, or allocated |

---

## 3. Verified Workstation Hardware & Storage Allocation

### 3.1 Compute Environment (Verified 1 December 2026)

| Component | Verified Specification |
|---|---|
| **OS** | Windows 11 |
| **CPU** | Intel Core i7-14650HX |
| **GPU** | NVIDIA GeForce RTX 5050 Laptop GPU (`8,151 MiB` VRAM reported via `nvidia-smi`, 115W TGP, Driver `621.24`) |
| **System RAM** | 16 GB |
| **Toolchain** | `git 2.56.0.windows.4`, `uv 0.13.9`, system `Python 3.15.2` (Phase 2+ `.venv` should pin a PyTorch/TabPFN-compatible Python minor release via `uv`) |

### 3.2 Storage Verification (`C:` and `I:` Only)

Verified via PowerShell `Get-Volume`, `Get-Partition`, `Get-PhysicalDisk`, and `Get-Disk` on 1 December 2026:

| Drive | Label | Filesystem | Type | Physical Disk | Total Capacity | Verified Free Space | Health |
|---|---|---|---|---|---:|---:|---|
| `C:\` | `Windows` | NTFS | Fixed | Disk 0 (`MTFDKBA1T0QGN-1BN1AABHA`, NVMe SSD, GPT) | 300.66 GiB (322.84 GB) | **123.02 GiB** (132.09 GB) | Healthy / OK |
| `I:\` | `INVENTORY` | NTFS | Fixed | Disk 0 (`MTFDKBA1T0QGN-1BN1AABHA`, NVMe SSD, GPT) | 252.00 GiB (270.58 GB) | **245.18 GiB** (263.26 GB) | Healthy / OK |

> [!WARNING]
> **Critical Storage Finding:** Both `C:` and `I:` are partitions on the same physical 1 TB NVMe SSD (Disk 0, `MTFDKBA1T0QGN-1BN1AABHA`). `I:\` is the designated research-data partition (`245.18 GiB` / `263.26 GB` free), while `F:` is strictly prohibited. Because full raw **PSG-Audio V1–V3 (~986 GB)** and full raw **MESA Sleep EDFs (~385 GB)** individually exceed `I:\` capacity, Phase 2+ ingestion MUST use **selective acquisition** (downloading only selected recordings/batches or remote/channel-selective access where supported), **preserve all acquired raw files immutably** in `I:\SOMNISENSE_ADVANCED_DATA\raw\`, and write processed outputs/spectrograms into separate derived-data directories—never deleting acquired raw source files as routine cleanup.

### 3.3 Proposed `I:\SOMNISENSE_ADVANCED_DATA\` Layout (Deferred to Phase 2+)

Not created during Phase 1:
- `raw/` — immutable, checksum-verified source downloads (outside Git)
- `interim/` — canonical timeline-aligned intermediate streams
- `processed/` — patient-disjoint feature & window/event manifests
- `spectrogram_cache/` — compact Log-Mel / STFT caches
- `feature_cache/` — fold-isolated tabular feature matrices
- `experiment_outputs/` — predictions, bootstrap & calibration diagnostics
- `model_checkpoints/` — fold checkpoints and packaged candidate artifacts
- `manifests/` — SHA-256 source ledgers and preprocessing provenance manifests

---

## 4. Documentation Index (Phase 1 Deliverables)

| Document | Purpose |
|---|---|
| [`PHASE_1_RESEARCH_CHARTER.md`](docs/research/PHASE_1_RESEARCH_CHARTER.md) | Research title, hypotheses, problem formulation, scope, and academic goals |
| [`DATASET_ACCESS_AND_PROVENANCE_REGISTER.md`](docs/research/DATASET_ACCESS_AND_PROVENANCE_REGISTER.md) | 5-dataset register, licenses, access, modalities, prior Basic exposure, and storage feasibility |
| [`RELATED_WORK_AND_NOVELTY_ASSESSMENT.md`](docs/research/RELATED_WORK_AND_NOVELTY_ASSESSMENT.md) | 2021–2026 literature synthesis, research gaps, and defensible novelty assessment |
| [`BASELINE_MODEL_AND_TARGET_AUDIT.md`](docs/research/BASELINE_MODEL_AND_TARGET_AUDIT.md) | Frozen Basic architecture, Model C `v1.0.0` hashes, historical results, and limitations |
| [`VALIDATION_AND_STATISTICAL_ANALYSIS_PLAN.md`](docs/research/VALIDATION_AND_STATISTICAL_ANALYSIS_PLAN.md) | Patient-disjoint nested CV, clustered bootstrap, event-level IoU, and calibration plan |
| [`ADVANCED_TARGET_ARCHITECTURE.md`](docs/architecture/ADVANCED_TARGET_ARCHITECTURE.md) | End-to-end multimodal research architecture, SQI gating, fusion, and hardware interfaces |
| [`DATA_GOVERNANCE_AND_AI_TOOL_POLICY.md`](docs/ethics/DATA_GOVERNANCE_AND_AI_TOOL_POLICY.md) | DUA/licensing compliance, clinical privacy, AI-tool limits, and synthetic-data separation |
| [`PHASE_1_ROADMAP_AND_ACCEPTANCE_GATES.md`](docs/planning/PHASE_1_ROADMAP_AND_ACCEPTANCE_GATES.md) | Phased roadmap, dependency graph, risks, and Phase 1–5 gate criteria |
| [`PHASE_1_CLOSEOUT_REPORT.md`](docs/planning/PHASE_1_CLOSEOUT_REPORT.md) | Consolidated Phase 1 findings, unresolved blockers, and Gates A–Q evaluation |
| [`ANTIGRAVITY_EXECUTION_HANDOFF.md`](docs/planning/ANTIGRAVITY_EXECUTION_HANDOFF.md) | Operational handoff across Google accounts and next authorized Phase 2 action |

---

## 5. Current Phase Status

- **Phase 1 Status:** Completed (documentation, audit, feasibility, and architecture design only).
- **Prohibitions Verified:** Zero datasets downloaded, zero models trained, zero virtual environments or packages installed, zero modifications to SOMNISENSE Basic.
- **Next Gate:** Project-lead review of Phase 1 deliverables and explicit authorization before initializing Phase 2 (environment setup, NSRR DUA submission, and selective dataset acquisition).
