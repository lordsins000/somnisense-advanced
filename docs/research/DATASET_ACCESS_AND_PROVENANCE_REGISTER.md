# Dataset Access & Provenance Register — SOMNISENSE ADVANCED

**Reference Date:** 16 December 2026 (Dataset Strategy Synchronized)  
**Execution Status:** Active Research Provenance Register (`ScienceDB 19070` / `APSAA v2.0` primary path; `UCDDB` pilot verified; `MESA` deferred on hold)  

---

## 1. Executive Summary & Revised Strategic Dataset Roles

> **Strategy Revision (1 December 2026):** Per Project-Lead decision ([`DATASET_STRATEGY_REVISION.md`](../planning/DATASET_STRATEGY_REVISION.md)), **MESA Sleep** and **PSG-Audio V3** are deferred off the critical path. **ScienceDB `19070` V5** is the **Primary Multimodal Development Cohort** (with complete model independence from SOMNISENSE Basic and mandatory disclosure of prior Basic physiological exposure).

| Priority | Dataset | Assigned Role | Primary Modality Coverage | Prior Basic Exposure | Current Status |
|---:|---|---|---|---|---|
| **1** | **ScienceDB `19070` V5** (Tao et al.) | **Primary Multimodal Development Cohort** *(non-commercial / no-redistribution policy)* | 48 kHz smartphone + 16 kHz recorder audio + 1 Hz $\text{SpO}_2$/HR/Flow | **YES — Model C `v1.0.0` trained on its 1 Hz $\text{SpO}_2$/HR** *(disclosed; zero Basic reuse)* | `DOWNLOAD_IN_PROGRESS_BY_PROJECT_LEAD` / `METADATA_INCOMPLETE` |
| **2** | **APSAA v2.0** (Zenodo) | **Secondary Multimodal Research Cohort** | Synchronized WAV audio + polygraphy signals (32 subjects) | **None** | `VERIFIED_FROM_PUBLICATION_ONLY` / `METADATA_INCOMPLETE` |
| **3** | **OSASUD** (Figshare) | **Physiological & Clinical-Population Robustness** *(stroke unit)* | 80-sample packed ECG/PPG + 20 Hz Flow + 10 Hz effort/snore *(NO EEG/audio)* | **None** | `METADATA_VERIFIED_PICKLE_DEFERRED` |
| **4** | **PSG-IPA** (PhysioNet `10.13026/esx0-nw71`) | **Respiratory Annotation Agreement & Event-Scoring Robustness** | Full PSG × 12 independent expert scorers (20 nights) | **None** | `VERIFIED_FROM_PUBLICATION_ONLY` / `METADATA_INCOMPLETE` |
| **5** | **UCDDB** (PhysioNet) | **Existing Exploratory Reader / Annotation Test Resource** | 128 Hz ECG + 8 Hz $\text{SpO}_2$/Flow/Effort + 8 Hz snore *(NO raw audio)* | **YES — Phase 3D-B exploratory pilot ($N=25$)** | `ACQUIRED_PILOT_VERIFIED` (`2` subjects) / `EXPLORATORY_ONLY` |
| **6** | **MESA Sleep** (NSRR) | **Deferred Optional Future External Physiological Validation** | 1 Hz $\text{SpO}_2$/HR + 256 Hz ECG/PPG + 32 Hz RIP/Flow *(NO mic audio)* | **Pipeline ready, 0 recordings accessed** | `ACCESS_PENDING_UNVERIFIED` / `DEFERRED_OPTIONAL` |
| **7** | **PSG-Audio V3** | **Deferred Optional High-Resolution PSG/Audio Resource** | 48 kHz tracheal + ambient audio + Type-I PSG | **None** | `ACCESS_REQUIRES_HUMAN_LOGIN` / `DEFERRED_OPTIONAL` |

---

## 2. Consolidated Comparison Register

| Field | A. PSG-Audio | B. ScienceDB (`19070`) | C. MESA Sleep (NSRR) | D. UCDDB v1.0.0 | E. OSASUD |
|---|---|---|---|---|---|
| **Official Name** | PSG-Audio (V1–V3) | Multimodal Sleep Apnea Dataset (Tao et al.) | Multi-Ethnic Study of Atherosclerosis (MESA) Sleep | St. Vincent's / UCD Sleep Apnea Database | Obstructive Sleep Apnea Stroke Unit Dataset |
| **Publication / DOI** | Korompili et al., *Sci. Data* 8:197 (Aug 2021), `10.1038/s41597-021-00977-w`; Data: `10.11922/sciencedb.00345` | Tao et al., *Sci. Data* 12:1263 (Jul 2025), `10.1038/s41597-025-05583-8`; Data: `10.57760/sciencedb.19070` | `sleepdata.org/datasets/mesa` (Exam 5, 2010–2012) | PhysioNet `10.13026/C26C7D` (Chua et al. 2007) | Bernardini et al., *Sci. Data* (Apr 2022), `10.1038/s41597-022-01272-y`; Data: `10.6084/m9.figshare.19214289` |
| **Repository** | Science Data Bank (`scidb.cn`); partial Hugging Face mirror (`dust-systems/psg-audio`) | Science Data Bank (`scidb.cn`) | National Sleep Research Resource (`sleepdata.org`) | PhysioNet (`physionet.org`) | Figshare (`dataset_OSAS.pickle`) |
| **Population** | 212 scored Type-I PSGs in paper (~284–287 in V3 reported in 2025 studies); Greek sleep unit adults | 50 clinical sleep-lab patients (>400 h), China | 2,237 enrolled older adults; **2,056** with raw PSG EDF+XML | 25 adults (21M/4F, ages 28–68), suspected SDB | 30 acute/subacute **Stroke Unit** patients, Udine, Italy (961,357 1-s rows) |
| **Modalities** | Full Type-I PSG (EEG/EOG/EMG/ECG/Flow/Thor-Abd RIP/$\text{SpO}_2$/500 Hz Snore) + dual external mics | Smartphone audio + digital voice recorder + $\text{SpO}_2$ + HR + Flow DR (subset) + sleep structure | Type-II unattended home PSG: EEG, EOG, EMG, ECG, PPG/Pleth, $\text{SpO}_2$, HR, nasal/therm flow, Thor/Abd RIP, 32 Hz Snore | Full PSG (`.rec` EDF): EEG, EOG, EMG, ECG, thermistor airflow, rib/abd effort, $\text{SpO}_2$, 8 Hz snore + 3-ch Holter ECG | Class-III PSG (**no EEG**): 3-lead ECG, PPG, derived $\text{SpO}_2$/HR, nasal cannula flow, Thor/Abd effort, position, 10 Hz snore |
| **Sampling Rates** | Audio: **48 kHz** (24-bit); PSG Snore: 500 Hz; EEG: 200 Hz; resp/PSG channels ~100–200 Hz *(verify EDF headers)* | Phone: **48 kHz** stereo; Recorder: **16 kHz** mono; $\text{SpO}_2$, HR, Flow DR: **1 Hz** | **256 Hz** (EEG/EOG/EMG/ECG/PPG); **32 Hz** (Flow/RIP/Snore/Pos); **1 Hz** ($\text{SpO}_2$/HR/OxStatus) | **128 Hz** (EEG/EOG/ECG); **64 Hz** (EMG/select effort); **8 Hz** ($\text{SpO}_2$, thermistor flow, snore) | Packed per 1-s row: ECG **80 Hz**, PPG **75 Hz** *(verify 75 vs 80 Hz in pickle)*, Flow **20 Hz**, Effort/Snore/Pos **10 Hz**, $\text{SpO}_2$/HR **3 Hz / 1 Hz rows** |
| **Audio** | **Yes:** Tracheal (Clockaudio CTH100) + Ambient (Behringer ECM8000), 48 kHz 24-bit | **Yes:** Smartphone (48 kHz stereo) + Digital Voice Recorder (16 kHz mono) | **NO broadband mic audio** (only 32 Hz Compumedics Somte vibration snore channel) | **NO broadband mic audio** (only 8 Hz Jaeger-Toennies tracheal snore telemetry) | **NO broadband mic audio** (only 10 Hz Class-III transducer snore trace) |
| **Annotations** | `.rml` XML: sleep stages, apneas/hypopneas, arousals (`APNEA_RML_clean` filters FPs) | JSON + CSV: AASM OSA, CSA, MSA, hypopnea, sleep structure | NSRR XML (Profusion): sleep stages, arousals, **both 3% (`_hp3u_`) and 4% (`_hp4u_`) hypopneas** | `*_respevt.txt` (OSA, CSA, MSA, hypopnea, snore/arousal) + `*_stage.txt` (legacy R&K/thermistor rules) | Embla RemLogic physician-scored OSA, CSA, MSA, hypopnea aligned to 1-s rows (**no EEG arousal hypopneas**) |
| **Synchronization** | Audio downsampled to 500 Hz, Hilbert envelope cross-correlated vs 500 Hz PSG Snore; >2 s error rejected | Unified & calibrated to Beijing time with millisecond-precise timestamps | Single hardware-synchronized Compumedics Somte PSG | Single Jaeger-Toennies PSG unit (`.rec`); separate Holter ECG requires alignment check | Pre-aligned into unified 1-s rows in `dataset_OSAS.pickle` |
| **Licence** | **CC BY 4.0** (paper & ScienceDB `10.11922/sciencedb.00345` metadata) | **Dataset: CC BY-NC-ND 4.0** *(Paper: CC BY 4.0 — critical mismatch!)* | **NSRR Data Use Agreement (DUA)** (research-only, no redistribution) | **ODC-By v1.0** (Open Data Commons Attribution) | **Dataset: CC0** on Figshare (`10.6084/m9.figshare.19214289`); Paper: CC BY 4.0 |
| **Access** | ScienceDB time-limited FTP credentials; partial Hugging Face mirror open | Open download on ScienceDB (account/rate limits apply) | **Restricted:** Requires NSRR registration + human DUA approval | Public open download on PhysioNet | Public open download on Figshare |
| **Completeness** | **Risk:** Full ScienceDB V1–V3 = 2,851 files; Hugging Face mirror missing **~41%** (1,171 files in `V3/APNEA_EDF` & `RML_clean`) | Audio, HR, $\text{SpO}_2$ in **50/50** patients; `Flow DR` in **36/50** patients only | Raw EDF+XML in **2,056 / 2,237** participants; home PSG dislodgement/artifacts expected | **25 / 25** non-Holter EDFs verified complete in Basic; 84% male | **30 / 30** patients; acute stroke-unit artifacts & high central/CSB prevalence |
| **Prior Basic Exposure** | **None** | **HIGH:** Model C `v1.0.0` trained on its 1 Hz $\text{SpO}_2$/HR (`Sleep_Apnea_Dataset`) | **Zero data accessed** (`MESA_ACCESS_NOT_GRANTED`; dry-run parser built only) | **YES:** Phase 3D-B exploratory pilot (`77/77` files, `62,276` windows) | **None** |
| **Storage Estimate** | **~986 GB** (full V1–V3) | **52.87 GB** (381 files) | **~385 GB** (2,056 raw EDFs) | **~757.4 MB** ZIP (~768.86 MB non-Holter; ~1.3 GB unzipped) | **~3.05 GB** (`dataset_OSAS.pickle`) |
| **Key Risks** | Exceeds local external volume; mirror missing 41%; FTP friction; clinical-mic acoustics | **`CC BY-NC-ND 4.0`** bars derivative redistribution/commercial use; prior Basic exposure; $n=50$; 1 Hz physiology | Exceeds local external volume; no audio; DUA delay; home PSG artifacts | Tiny $n=25$; no broadband audio; 8 Hz resampling; thermistor-only legacy scoring | Acute **stroke-unit domain shift**; $n=30$; no EEG (arousal hypopneas missed); `pickle` deserialization risk |

---

## 3. Detailed Candidate Assessments & Governance Verdicts

### A. PSG-Audio (`10.1038/s41597-021-00977-w` / `10.11922/sciencedb.00345`)
- **Status:** `ACCESS_REQUIRES_HUMAN_LOGIN` / `DEFERRED_OPTIONAL`
- **Assessment:** PSG-Audio pairs full clinical PSG with synchronized **48 kHz 24-bit** tracheal and ambient microphone recordings (`CC BY 4.0`). Under the December 2026 Dataset Strategy Revision, it is **deferred as an optional high-resolution resource** (off the critical path) due to ~986 GB size exceeding external local storage capacity (`~245.12 GiB` noted at baseline) and ScienceDB FTP gating.

### B. ScienceDB Multimodal Dataset (`10.57760/sciencedb.19070` / `10.1038/s41597-025-05583-8`)
- **Status:** `DOWNLOAD_IN_PROGRESS_BY_PROJECT_LEAD` / `METADATA_INCOMPLETE`
- **Prior Exposure & Model Independence:** `PHASE5B_FINAL_CLOSURE_AUDIT.md` and `SOMNISENSE_PHASE_3D_B_UCDDB_EXPLORATORY_PILOT_REPORT.md` confirm that SOMNISENSE Basic trained Model C `v1.0.0` on `19070`'s `1 Hz` $\text{SpO}_2$/HR streams (while its `48 kHz` smartphone and `16 kHz` voice-recorder audio were unused). SOMNISENSE ADVANCED **must reuse zero Basic models, weights, scalers, imputers, caches, or thresholds**, building fresh pipelines from original source data while **explicitly disclosing prior Basic physiological exposure** in all publications.
- **Authorized Role:** **#1 Primary Multimodal Development Cohort.** Project Lead has initiated the ~52.87 GiB (`56,765,563,368` B, V5) download; post-completion integrity check, archive inspection, storage assessment, and staged extraction proceed under separate authorization.
- **Licence Constraint (`CC BY-NC-ND 4.0`):** While V5 JSON-LD reports `CC BY 4.0`, conservative **`CC BY-NC-ND 4.0`** (non-commercial, no redistribution of derivatives) remains enforced until governing terms are conclusively established.

### C. MESA Sleep / NSRR (`sleepdata.org/datasets/mesa`)
- **Status:** `ACCESS_PENDING_UNVERIFIED` / `DEFERRED_OPTIONAL`
- **Assessment:** Removed from the critical path per Project-Lead & mentor timeline guidance. Keep `mesa_reserved/` empty, do not download MESA, and do not initiate repeated NSRR follow-ups. Revisit only if approval arrives and the Project Lead explicitly authorizes its use.

### F. APSAA v2.0 & PSG-IPA (Added Under Strategy Revision)
- **APSAA v2.0 (Audio-Polygraphy Dataset for Sleep Apnea Analysis, Zenodo):** **#2 Secondary Multimodal Research Cohort** (`VERIFIED_FROM_PUBLICATION_ONLY` / `METADATA_INCOMPLETE`). 32 subjects with synchronized WAV audio and polygraphy signals (`Abdomen_EG`, `Flow_EG`, `Pulse_EG`, `Snore_EG`, `SpO2_EG`, `Thermistor_EG`, `Thorax_EG`); academic/non-commercial terms. Full file sizes, sampling rates, and license text to be verified upon acquisition.
- **PSG-IPA (PolySomnoGraphic Inter-scorer Performance Assessment, PhysioNet `10.13026/esx0-nw71`):** **#4 Respiratory Annotation Agreement & Event-Scoring Robustness** (`VERIFIED_FROM_PUBLICATION_ONLY` / `METADATA_INCOMPLETE`). 20 full-night PSGs scored by 12 independent expert technologists (manual & computer-assisted). Selected respiratory subset to be verified upon acquisition.

### D. UCDDB v1.0.0 (`physionet.org/content/ucddb/1.0.0/`)
- **Status:** `ACQUIRED_PILOT_VERIFIED` (`2` subjects) / `EXPLORATORY_ONLY`
- **Prior Exposure:** Already used extensively in SOMNISENSE Basic Phase 3D-B (`77/77` non-Holter files verified, `62,276` overlapping windows), revealing `41.4%` central/mixed events, `8 Hz` resampling mismatch, and `7.95%` SQE rejections on positive windows.
- **Assessment:** Retains **zero broadband audio** (exported tracheal snore channel is `8 Hz`). Suitable solely as a **small ($N=25$) exploratory physiological-only sanity check** (`ODC-By v1.0`), never for acoustic claims or primary generalization claims.

### E. OSASUD (`10.1038/s41597-022-01272-y` / `10.6084/m9.figshare.19214289`)
- **Status:** `METADATA_VERIFIED_PICKLE_DEFERRED`
- **Assessment:** `dataset_OSAS.pickle` (~3.05 GB, CC0) contains 30 acute/subacute **stroke-unit inpatients** monitored with Class-III PSG (**no EEG**, **no broadband audio**, 10 Hz snore). Stroke-unit pathophysiology (central/Cheyne-Stokes breathing, acute autonomic instability) and missing EEG-arousal hypopneas introduce profound clinical domain shift.
- **Authorized Role:** Strictly **secondary physiological robustness stress test** (evaluating graceful degradation under neurological comorbidity and Class-III scoring mismatch). Must inspect/convert `.pickle` safely inside an isolated loader in Phase 2+ rather than trusting untrusted pickle execution blindly.
