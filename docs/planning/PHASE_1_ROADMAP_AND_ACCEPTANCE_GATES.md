# Phase 1 Roadmap & Acceptance Gates — SOMNISENSE ADVANCED

**Reference Date:** 16 December 2026 (Reconciled for Software-Only MCA Minor Project Phase 1 Baseline)  
**Planning Horizon:** Phase 1 (Software-Only Minor Project) -> Subsequent Major Project (Physical Sensors & Clinical Validation)  

> [!IMPORTANT]
> **Architecture & Scope Reconciliation:** This document preserves the historical Phase 1 Gate definitions alongside the 1 December 2026 Dataset Strategy Revision (**ScienceDB `19070` V5** primary, **APSAA v2.0** / **OSASUD** / **PSG-IPA** / **UCDDB** secondary, **MESA Sleep** and **PSG-Audio V3** deferred on hold). In the Software-Only MCA Minor Project, the decoupled backend, OIDC BFF, PostgreSQL 19 RLS (`V1`–`V14`), FastAPI inference/simulator services, and React SPA are implemented (`M1`–`M6`, `P1`–`P2`), while physical wearable sensors belong strictly to the future Major Project. See [`DATASET_STRATEGY_REVISION.md`](DATASET_STRATEGY_REVISION.md) and [`SOFTWARE_ONLY_MINOR_PROJECT_PHASE0_ARCHITECTURE_AND_CONTRACT_FREEZE_REPORT.md`](../quality_assurance/SOFTWARE_ONLY_MINOR_PROJECT_PHASE0_ARCHITECTURE_AND_CONTRACT_FREEZE_REPORT.md).

---

## 1. Sequenced Research & Engineering Roadmap (Revised Critical Path)

```mermaid
flowchart LR
    P1["Phase 1 (Historical Foundation)<br/>Audit, Architecture & Design"] --> P2["Phase 2<br/>uv Env, Data Init & UCDDB Pilot"]
    P2 --> P3["Phase 3<br/>19070 Integrity/Inventory +<br/>APSAA, PSG-IPA & OSASUD Ingestion"]
    P3 --> P4["Phase 4<br/>Canonical Pipelines, Fresh Unimodal<br/>& Quality-Aware Fusion"]
    P4 --> P5["Phase 5<br/>Patient-Grouped Eval & Multi-Cohort<br/>Robustness (APSAA/OSASUD/PSG-IPA/UCDDB)"]
    P5 --> P6["Minor Project Software Stack<br/>Backend/UI/Sim/Inference (V1-V14)"]
```

### Phase Breakdown & Entry/Exit Criteria

| Phase | Scope & Key Activities | Mandatory Preconditions / Dependencies | Key Risks & Mitigations |
|---|---|---|---|
| **Phase 1 (Complete)** | Workspace/storage audit, Basic audit, 5-dataset feasibility, scoping literature synthesis, architecture & validation design, governance policy | None (documentation-only; zero downloads, zero training, zero `.venv`) | Unverified dataset permissions & raw headers -> explicitly flagged as conditional gates |
| **Phase 2 (Complete with Conditions)** | Initialized `uv` Python `3.12` `.venv/`, external data tree, UCDDB 2-subject pilot (`SHA-256` verified), OSASUD companion metadata check | Explicit Project-Lead Phase 2 authorization | `19070` full download initiated separately by Project Lead; `MESA` & `PSG-Audio V3` deferred off critical path |
| **Phase 3 (Research Core)** | Steps 1–7 of revised sequence: `ScienceDB 19070 V5` integrity/archive/extraction, **APSAA v2.0**, **PSG-IPA** respiratory subset, **OSASUD** isolated ingestion | Project-Lead completion of `19070` download + explicit authorization | `CC BY-NC-ND 4.0` non-commercial/no-redistribution constraint on `19070`; prior Basic physiological exposure disclosed; external storage budget monitored |
| **Phase 4 (Research Pipelines)** | Steps 8–10: canonical signal-processing pipelines (zero Basic reuse), fresh individual-modality models (`CausalCNN`, `CatBoost`, etc.) and quality-aware fusion + calibration | Verified inventories & locked targets | Audio overfitting -> strict patient-disjoint `StratifiedGroupKFold` and per-recording gain normalization |
| **Phase 5 (Research Eval)** | Steps 11–12: patient-grouped evaluation + multi-cohort robustness (`APSAA v2.0`, `OSASUD` stroke-unit shift, `PSG-IPA`, `UCDDB`). *Optional MESA/PSG-Audio only if separately approved.* | Frozen checkpoints | Stroke-unit / scoring-rule domain shifts -> report stratified per-cohort metrics transparently |
| **Software Application (`M1`–`M6`, `P1`–`P2`)** | Verified `P6B` runtime bundle + decoupled Spring Boot (`V1`–`V14`), PostgreSQL 19 `FORCE RLS`, FastAPI Inference (`:8090`), Simulator (`:8091`), and React SPA (`:5173`) | Minor Project Software-Only freeze; physical sensors deferred to Major Project | External `<SOMNISENSE_RUNTIME_BUNDLES_ROOT>` dependency + `maxAttempts=1` retry gate + `MESA` runtime hold |

---

## 2. Phase 1 Acceptance Gate Definitions (Gates A–Q)

| Gate | Requirement | Pass Criteria |
|---|---|---|
| **A** | Advanced workspace isolation verified | Dedicated repository workspace isolated cleanly from separate legacy Basic project and nested `.git` trees |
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
| **M** | Hardware feasibility assessed | Streaming, caching, and mixed-precision resource limits documented for single-host workstation GPUs |
| **N** | External data-root storage policy documented | External data volume (`SOMNISENSE_STORAGE_ROOT`, `SOMNISENSE_RUNTIME_BUNDLES_ROOT`) separated cleanly from Git |
| **O** | Data governance policy completed | DUA/licensing rules, clinical privacy, AI-tool restrictions, raw immutability, and synthetic separation defined |
| **P** | All required documents cross-checked | All 12 deliverables present, consistent, and free of contradictions |
| **Q** | No patient data, secrets or unintended Basic artifacts tracked | `.gitignore` active; zero raw data, secrets, `.venv`, or Basic code in Advanced repo |
