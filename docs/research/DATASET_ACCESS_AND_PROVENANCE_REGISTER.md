# Dataset Access & Provenance Register — SOMNISENSE ADVANCED

**Reference Date:** 1 December 2026  
**Execution Status:** Phase 1 (Zero raw patient recordings downloaded or extracted)  

---

## 1. Executive Summary & Strategic Dataset Roles

Five candidate datasets were audited from authoritative publications, official repository documentation, and SOMNISENSE Basic QA ledgers. No single dataset simultaneously provides large-scale multi-center cohorts, broadband respiratory audio, full clinical PSG physiology, and unrestricted licensing. Therefore, SOMNISENSE ADVANCED assigns **strict, non-overlapping scientific roles** across the five candidates:

| Dataset | Assigned Role | Primary Modality Coverage | Prior Basic Exposure | Current Status |
|---|---|---|---|---|
| **PSG-Audio** | **Primary Audio & Acoustic–Physiological Development Cohort** | 48 kHz tracheal + ambient audio + Type-I PSG | **None** (unexplored) | `VERIFIED_FROM_PUBLICATION_ONLY` / `METADATA_INCOMPLETE` |
| **ScienceDB `19070` (Tao et al.)** | **Separately Reserved Cross-Device Acoustic Test Set** *(non-commercial only)* | 48 kHz smartphone + 16 kHz recorder audio + 1 Hz $\text{SpO}_2$/HR/Flow | **YES — Model C `v1.0.0` trained on its 1 Hz $\text{SpO}_2$/HR** | `VERIFIED_FROM_PUBLICATION_ONLY` / `METADATA_INCOMPLETE` |
| **MESA Sleep (NSRR)** | **Primary Large-Scale Physiological External Validation Cohort** | 1 Hz $\text{SpO}_2$/HR + 256 Hz ECG/PPG + 32 Hz RIP/Flow *(NO mic audio)* | **Pipeline ready, 0 recordings accessed** | `ACCESS_PENDING_UNVERIFIED` |
| **UCDDB (PhysioNet)** | **Exploratory Physiological-Only Benchmark** | 128 Hz ECG + 8 Hz $\text{SpO}_2$/Flow/Effort + 8 Hz snore *(NO raw audio)* | **YES — Phase 3D-B exploratory pilot ($N=25$)** | `VERIFIED_FROM_PUBLICATION_ONLY` / `EXPLORATORY_ONLY` |
| **OSASUD (Figshare)** | **Secondary Clinical-Shift Physiological Stress Test** *(stroke unit)* | 80 Hz ECG + 75 Hz PPG + 20 Hz Flow + 10 Hz effort/snore *(NO EEG/audio)* | **None** | `VERIFIED_FROM_PUBLICATION_ONLY` / `METADATA_INCOMPLETE` |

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
| **Key Risks** | Exceeds `I:` (245.18 GiB); mirror missing 41%; FTP friction; clinical-mic acoustics | **`CC BY-NC-ND 4.0`** bars derivative redistribution/commercial use; prior Basic exposure; $n=50$; 1 Hz physiology | Exceeds `I:` (245.18 GiB); no audio; DUA delay; home PSG artifacts | Tiny $n=25$; no broadband audio; 8 Hz resampling; thermistor-only legacy scoring | Acute **stroke-unit domain shift**; $n=30$; no EEG (arousal hypopneas missed); `pickle` deserialization risk |

---

## 3. Detailed Candidate Assessments & Governance Verdicts

### A. PSG-Audio (`10.1038/s41597-021-00977-w` / `10.11922/sciencedb.00345`)
- **Status:** `VERIFIED_FROM_PUBLICATION_ONLY` / `METADATA_INCOMPLETE`
- **Assessment:** PSG-Audio is the **only large-scale open dataset** pairing full clinical PSG (ECG, $\text{SpO}_2$, airflow, thoracic/abdominal effort, sleep stages) with synchronized **48 kHz 24-bit** tracheal and ambient microphone recordings (`CC BY 4.0`). It is the essential primary development cohort for SOMNISENSE ADVANCED.
- **Unresolved Issues:**
  1. **Mirror Completeness:** The public Hugging Face mirror (`dust-systems/psg-audio`) lacks ~41% (1,171 files) of V3 data. Phase 2 must verify official ScienceDB V3 FTP access rather than assuming mirror completeness.
  2. **Storage Capacity:** Full ~986 GB exceeds `I:\` (`245.18 GiB` free). Phase 2 requires **selective acquisition** (downloading only selected V1–V3 recordings/batches or remote/selective retrieval where supported), **immutable preservation** of all acquired raw files in `I:\SOMNISENSE_ADVANCED_DATA\raw\`, and processing into separate derived-data directories (`interim/`, `spectrogram_cache/`) without deleting acquired raw source files as routine cleanup.
  3. **Exact EDF/RML Schema:** Exact AASM hypopnea threshold (3% vs. 4%) and per-channel physiological sampling rates across V1–V3 must be verified directly from downloaded headers before freezing preprocessing.

### B. ScienceDB Multimodal Dataset (`10.57760/sciencedb.19070` / `10.1038/s41597-025-05583-8`)
- **Status:** `VERIFIED_FROM_PUBLICATION_ONLY` / `METADATA_INCOMPLETE`
- **Prior Exposure Reconciliation:** `PHASE5B_FINAL_CLOSURE_AUDIT.md` and `SOMNISENSE_PHASE_3D_B_UCDDB_EXPLORATORY_PILOT_REPORT.md` confirm that **SOMNISENSE Basic trained Model C `v1.0.0` on the 50-patient `Sleep_Apnea_Dataset` from `10.57760/sciencedb.19070`** (1 Hz $\text{SpO}_2$ and HR). Its smartphone (48 kHz stereo) and digital voice-recorder (16 kHz mono) audio files were **never** used in Basic.
- **Assessment:**
  - **Do NOT describe `19070` as an unexplored cohort.** Because Basic's 16-feature whitelist, Formulation C `10 s` target, and Model C weights were derived from its 50 patients, `19070` **cannot** serve as an independent external test set for physiological Model C or models trained on it.
  - **Authorized Role:** Reserve `19070` strictly as a **cross-device acoustic transfer evaluation set** for **PSG-Audio-trained** acoustic models (evaluating transfer from clinical tracheal/ambient microphones to consumer smartphone and voice-recorder audio). Any evaluation on `19070` **must disclose prior investigator exposure** (physiological channels used in Basic) and **must not** be represented as an entirely independent, unexposed multimodal physiological validation cohort.
  - **Licence Constraint (`CC BY-NC-ND 4.0`):** While the *Scientific Data* article is `CC BY 4.0`, the dataset on ScienceDB carries **CC BY-NC-ND 4.0** (NonCommercial-NoDerivatives). **Derivative feature caches, transformed audio, or adapted weights derived from `19070` MUST NOT be redistributed or used commercially.**

### C. MESA Sleep / NSRR (`sleepdata.org/datasets/mesa`)
- **Status:** `ACCESS_PENDING_UNVERIFIED`
- **Assessment:** MESA provides **2,056 raw overnight PSGs** with 1 Hz Nonin $\text{SpO}_2$/HR, 256 Hz ECG/PPG, 32 Hz RIP effort/flow, and dual **3% (`_hp3u_`) vs. 4% (`_hp4u_`)** hypopnea scoring. Official NSRR documentation confirms **no respiratory microphone audio** exists (only a 32 Hz Compumedics Somte vibration snore channel).
- **Authorized Role:** Primary large-scale **external physiological validation & missing-audio stress-test cohort** (testing physiological-branch generalization, 3% vs. 4% hypopnea sensitivity, Nonin-vs-Embla device shift, and audio-absent fallback).
- **Operational Constraints:** Do not download during Phase 1; requires human NSRR DUA approval; full ~385 GB exceeds `I:\` (`245.18 GiB` free), requiring selective stratified subsetting or streaming channel extraction (omitting unused 256 Hz EEG/EOG/EMG storage) in Phase 2+.

### D. UCDDB v1.0.0 (`physionet.org/content/ucddb/1.0.0/`)
- **Status:** `VERIFIED_FROM_PUBLICATION_ONLY` / `EXPLORATORY_ONLY`
- **Prior Exposure:** Already used extensively in SOMNISENSE Basic Phase 3D-B (`77/77` non-Holter files verified, `62,276` overlapping windows), revealing `41.4%` central/mixed events, `8 Hz` resampling mismatch, and `7.95%` SQE rejections on positive windows.
- **Assessment:** Retains **zero broadband audio** (exported tracheal snore channel is `8 Hz`). Suitable solely as a **small ($N=25$) exploratory physiological-only sanity check** (`ODC-By v1.0`), never for acoustic claims or primary generalization claims.

### E. OSASUD (`10.1038/s41597-022-01272-y` / `10.6084/m9.figshare.19214289`)
- **Status:** `VERIFIED_FROM_PUBLICATION_ONLY` / `METADATA_INCOMPLETE`
- **Assessment:** `dataset_OSAS.pickle` (~3.05 GB, CC0) contains 30 acute/subacute **stroke-unit inpatients** monitored with Class-III PSG (**no EEG**, **no broadband audio**, 10 Hz snore). Stroke-unit pathophysiology (central/Cheyne-Stokes breathing, acute autonomic instability) and missing EEG-arousal hypopneas introduce profound clinical domain shift.
- **Authorized Role:** Strictly **secondary physiological robustness stress test** (evaluating graceful degradation under neurological comorbidity and Class-III scoring mismatch). Must inspect/convert `.pickle` safely inside an isolated loader in Phase 2+ rather than trusting untrusted pickle execution blindly.
