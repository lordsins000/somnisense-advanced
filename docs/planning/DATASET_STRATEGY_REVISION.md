# Dataset Strategy Revision — SOMNISENSE ADVANCED

**Date:** 1 December 2026  
**Authority:** Project Lead Decision (Mentor Timeline Guidance)  
**Status:** Active Critical-Path Specification (Supersedes Phase 1/2 MESA & PSG-Audio Critical-Path Ordering)  

---

## 1. Rationale for Revision

Following mentor guidance that **MESA Sleep (NSRR)** Data Access and Use Agreement (DAUA) review and approval may take too long relative to the project timeline, the Project Lead has **removed MESA from the critical path**. **PSG-Audio V3** (~986 GB, FTP-gated) is likewise deferred as an optional high-resolution resource. **ScienceDB `19070` V5** (~52.87 GiB), whose full dataset download has already been initiated by the Project Lead, is promoted to the **Primary Multimodal Development Cohort**, supplemented by **APSAA v2.0**, **OSASUD**, **PSG-IPA**, and **UCDDB**.

---

## 2. Revised Dataset Priorities (1–7)

| Priority | Dataset | Revised Role | Status / Policy |
|---:|---|---|---|
| **1** | **ScienceDB `19070` V5** (`10.57760/sciencedb.19070`) | **Primary Multimodal Development Cohort** | Project Lead download (~52.87 GiB) in progress; **do not touch**. Post-completion: integrity check, archive inspection, storage assessment, staged extraction under separate authorization. Conservative **`CC BY-NC-ND 4.0`** (non-commercial, no redistribution of derivatives) retained until terms conclusively verified. |
| **2** | **APSAA v2.0** (Zenodo; 32 subjects) | **Secondary Multimodal Research Cohort** | Synchronized WAV audio + polygraphy signals (`VERIFIED_FROM_PUBLICATION_ONLY` / `METADATA_INCOMPLETE`; academic/non-commercial). |
| **3** | **OSASUD** (`10.6084/m9.figshare.19214289`, `CC0`) | **Physiological & Clinical-Population Robustness** | 30 stroke-unit inpatients; isolated `.pickle` ingestion deferred to authorized task. |
| **4** | **PSG-IPA** (PhysioNet `10.13026/esx0-nw71`) | **Respiratory Annotation Agreement & Event-Scoring Robustness** | 20 full-night PSGs scored by 12 independent expert technologists (`VERIFIED_FROM_PUBLICATION_ONLY` / `METADATA_INCOMPLETE`). |
| **5** | **UCDDB** (`10.13026/C26C7D`, `ODC-By v1.0`) | **Existing Exploratory Reader / Annotation Test Resource** | 2-subject pilot already acquired & SHA-256 verified in Phase 2. |
| **6** | **MESA Sleep (NSRR)** | **Deferred Optional Future External Physiological Validation** | Removed from critical path; `mesa_reserved/` stays empty; zero downloads; no repeated NSRR follow-ups; revisit only if approval arrives and Project Lead explicitly authorizes. |
| **7** | **PSG-Audio V3** (`10.11922/sciencedb.00345`) | **Deferred Optional High-Resolution PSG/Audio Resource** | Removed from critical path; no current dependency. |

---

## 3. Complete Model Independence & Exposure Disclosure

- **Zero Reuse from SOMNISENSE Basic:** No Basic models, weights, checkpoints, fitted preprocessing objects, scalers, imputers, feature caches, predictions, or thresholds may be reused. All Advanced pipelines and models must be implemented and trained freshly from original source data.
- **Mandatory Disclosure:** Prior SOMNISENSE Basic exposure to the physiological (`1 Hz` $\text{SpO}_2$/HR) data of the `ScienceDB 19070` cohort must remain explicitly disclosed in all scientific documentation.

---

## 4. Updated Development Sequence (New Critical Path)

1. Complete `ScienceDB 19070` download and integrity verification.
2. Inspect its archive structure and dataset metadata.
3. Prepare controlled, incremental extraction.
4. Establish the complete primary-cohort inventory.
5. Acquire **APSAA**.
6. Acquire the selected **PSG-IPA** respiratory subset.
7. Prepare **OSASUD** isolated ingestion.
8. Implement canonical signal-processing pipelines.
9. Develop fresh individual-modality models.
10. Develop conventional and quality-aware fusion.
11. Perform patient-grouped evaluation.
12. Conduct additional cohort robustness experiments (`APSAA`, `OSASUD`, `PSG-IPA`, `UCDDB`).
