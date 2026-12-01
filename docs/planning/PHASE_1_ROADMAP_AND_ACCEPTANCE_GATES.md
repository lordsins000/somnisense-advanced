# Phase 1 Roadmap & Acceptance Gates — SOMNISENSE ADVANCED

**Reference Date:** 1 December 2026  
**Planning Horizon:** Phase 1 (Current) through Phase 6 (Future Application & Hardware Integration)  

---

## 1. Sequenced Research & Engineering Roadmap

```mermaid
flowchart LR
    P1["Phase 1 (Current)<br/>Research Foundation,<br/>Baseline Audit & Design"] --> P2["Phase 2<br/>uv Env, I:\ Data Init,<br/>Selective Acquisition & Inspection"]
    P2 --> P3["Phase 3<br/>Canonical Sync, SQI v2,<br/>Unimodal Baselines & Event Protocol Lock"]
    P3 --> P4["Phase 4<br/>SQI-Gated Multimodal Fusion,<br/>Dropout & Calibration"]
    P4 --> P5["Phase 5<br/>Cross-Device (19070),<br/>MESA (post-DUA), UCDDB & OSASUD Eval"]
    P5 --> P6["Phase 6<br/>Packaging, Decoupled App<br/>& Wearable Interface"]
```

### Phase Breakdown & Entry/Exit Criteria

| Phase | Scope & Key Activities | Mandatory Preconditions / Dependencies | Key Risks & Mitigations |
|---|---|---|---|
| **Phase 1 (Current)** | Workspace/storage audit, Basic audit, 5-dataset feasibility, 2021–2026 literature synthesis, architecture & validation design, governance policy | None (documentation-only; zero downloads, zero training, zero `.venv`) | Unverified dataset permissions (`MESA`) & raw headers -> explicitly flagged as conditional gates |
| **Phase 2 (Authorized Next)** | Initialize `uv` Python environment (pin Python `3.11`/`3.12`), create `I:\SOMNISENSE_ADVANCED_DATA\` tree, verify ScienceDB FTP access for PSG-Audio, submit NSRR MESA DUA, selectively acquire bounded PSG-Audio + ScienceDB `19070` + UCDDB + OSASUD batches, inspect raw EDF/RML/JSON schemas & confirm AASM 3%/4% rules | Explicit Project-Lead Phase 2 authorization | **`I:` capacity (`245.18 GiB` free) < full PSG-Audio (~986 GB):** Mitigate via selective recording/batch acquisition, immutable raw preservation, separate derived-data caching, and remote/selective access where supported (never routine raw deletion) |
| **Phase 3** | Lock `[UNRESOLVED-EVENT-1..3]` protocol decisions; build streaming EDF/WAV readers, canonical timeline sync, continuous SQI v2 (fixing `AUD-001` & `AUD-006`), and unimodal baselines (Phys: LR, CatBoost, EBM, conditional TabPFN; Audio: CNN, ResNet) under nested 5-fold patient-disjoint CV | Phase 2 verified raw manifests & inspected schemas | Audio overfitting (`Song et al.` ~20 pt drop) -> enforce strict `StratifiedGroupKFold` and per-recording gain normalization |
| **Phase 4** | Implement early, late, quality-weighted, and SQI-gated multimodal fusion + structured modality dropout + out-of-fold temperature/Platt calibration + event-level 1-to-1 IoU localization + paired patient-cluster bootstrap | Phase 3 unimodal OOF benchmarks locked | Fusion fails to beat best unimodal -> abort complexity increase & report honest negative/subtype findings |
| **Phase 5** | External & stress evaluation: PSG-Audio $\rightarrow$ ScienceDB `19070` (cross-device consumer audio, `CC BY-NC-ND 4.0` compliant), MESA physiological transfer (`3%` vs `4%` hypopnea, post-DUA), UCDDB exploratory parity, OSASUD stroke-unit shift, synthetic SNR/dropout curves | Phase 4 frozen checkpoints + NSRR MESA DUA approval (for MESA branch) | MESA DUA delayed -> complete `19070`/UCDDB/OSASUD/dropout evaluations without fabricating MESA numbers |
| **Phase 6** | Package validated research bundle (checksummed artifacts), build decoupled inference API and wearable sensor adapter contract (zero Basic coupling) | Phase 5 external validation sign-off | `CC BY-NC-ND 4.0` taint -> ensure zero `19070`-derived weights/caches enter redistributable or commercial packages |

---

## 2. Phase 1 Acceptance Gate Definitions (Gates A–Q)

| Gate | Requirement | Pass Criteria |
|---|---|---|
| **A** | Advanced workspace isolation verified | Exact path `C:\Users\LORD\Downloads\Advanced_Minor\SOMNISENSE_ADVANCED` confirmed; isolated from Basic and parent `.git` |
| **B** | Basic preservation boundaries documented | Exact Basic paths, frozen stack, and non-modification boundaries documented without altering Basic |
| **C** | Model C reference identity and historical metrics reconciled | Pipeline contract, Phase 6/7 metrics, and on-disk SHA-256 checksums verified and discrepancies reported honestly |
| **D** | Five dataset candidates investigated | PSG-Audio, ScienceDB `19070`, MESA, UCDDB, and OSASUD investigated with full register fields and explicit verification status labels |
| **E** | Dataset provenance and legal access distinguished | Publication licenses vs. dataset-level licenses/DUAs distinguished; unverified permissions flagged |
| **F** | Literature review completed with traceable sources | 2021–2026 studies documented with authors, dates, DOIs, datasets, metrics, and limitations |
| **G** | Research contribution critically assessed | Non-novel baselines disclaimed; defensible gap and research thesis formulated |
| **H** | Research tasks and annotation ontology proposed | Primary/secondary tasks, OSA/CSA/MSA/Hypopnea/Snoring separation, and AASM harmonization defined |
| **I** | Patient-disjoint validation strategy specified | Grouping before windowing, nested CV, fold-isolated preprocessing/calibration, clustered bootstrap, and external firewalls defined |
| **J** | Event-level and calibration evaluation specified | 1-to-1 IoU matching, onset/offset, FA/hr, Brier, LogLoss, calibration intercept/slope, ECE + caveats, and unresolved choices logged |
| **K** | Multimodal architecture documented | All 17 components, model candidates, fusion ablations, and diagrams documented |
| **L** | Missing/noisy modality handling designed | Continuous SQI v2, resaturation collision fix, gated fusion, and dropout training designed |
| **M** | Hardware feasibility assessed | 16 GB RAM / RTX 5050 8 GB VRAM streaming, caching, and mixed-precision design documented |
| **N** | C:/I: storage strategy documented and I: checked | C: and I: volumes/disks inspected read-only (`F:` untouched); capacity vs. dataset sizes reconciled |
| **O** | Data governance policy completed | DUA/licensing rules, clinical privacy, AI-tool restrictions, raw immutability, and synthetic separation defined |
| **P** | All required documents cross-checked | All 12 deliverables present, consistent, and free of contradictions |
| **Q** | No patient data, secrets or unintended Basic artifacts tracked | `.gitignore` active; zero raw data, secrets, `.venv`, or Basic code in Advanced repo |
