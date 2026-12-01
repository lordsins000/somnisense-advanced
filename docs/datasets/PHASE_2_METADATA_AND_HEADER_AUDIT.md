# Phase 2 Metadata & Header Audit — SOMNISENSE ADVANCED

**Date:** 1 December 2026  
**Output Artifact:** `I:\SOMNISENSE_ADVANCED_DATA\manifests\phase2_sanitized_header_metadata.json`  
**Privacy & Safety Posture:** All EDF header calendar dates/identities redacted; zero raw recording contents uploaded to external AI; zero `.pickle` deserialization; zero notebook/script execution.

---

## 1. UCDDB Pilot Local Header & Annotation Inspection (`pyedflib`)

Inspected locally under Python `3.12.16` (`pyedflib 0.1.42`) across two verified pilot subjects (`ADV_UCDDB_PILOT_01` and `ADV_UCDDB_PILOT_02`):

| Metric | `ADV_UCDDB_PILOT_01` | `ADV_UCDDB_PILOT_02` |
|---|---:|---:|
| **File Format** | EDF (`.rec`) | EDF (`.rec`) |
| **File Size** | `28,765,440` B | `33,895,680` B |
| **Signal Count** | `14` channels | `14` channels |
| **Duration** | `22,470.0 s` (`6.242 h`) | `26,478.0 s` (`7.355 h`) |
| **Data Record Cadence** | `22,470` records $\times$ `1.0 s` | `26,478` records $\times$ `1.0 s` |
| **Timestamp Convention** | EDF header startdate/starttime redacted; elapsed relative seconds | EDF header startdate/starttime redacted; elapsed relative seconds |

### 1.1 Per-Channel Signal & Sampling-Rate Audit

| Index | `PILOT_01` Label | `PILOT_02` Label | Sampling Rate (Hz) | Physical Dimension | Audit Finding |
|---:|---|---|---:|---|---|
| 0 | `Lefteye` | `Lefteye` | `64.0` | `NV` | EOG |
| 1 | `RightEye` | `RightEye` | `64.0` | `NV` | EOG |
| 2 | `EMG` | `EMG` | `64.0` | `NV` | Submental EMG |
| 3 | `C3A2` | `C3A2` | `128.0` | `NV` | EEG |
| 4 | `C4A1` | `C4A1` | `128.0` | `NV` | EEG |
| 5 | `ECG` | `ECG` | `128.0` | `NV` | Modified lead V2 |
| 6 | `SpO2` | `SpO2` | `8.0` | `%` | Pulse oximetry saturation |
| 7 | **`Sound`** | **`Soud`** | `8.0` | `""` | **Channel-label typo (`"Sound"` vs `"Soud"`)**; `8 Hz` low-rate telemetry, NOT broadband audio |
| 8 | `Flow` | `Flow` | `8.0` | `L/min` | Thermistor airflow |
| 9 | `Sum` | `Sum` | `8.0` | `""` | Effort sum |
| 10 | `ribcage` | `ribcage` | `8.0` | `""` | Thoracic effort |
| 11 | `abdo` | `abdo` | `8.0` | `""` | Abdominal effort |
| 12 | `BodyPos` | `BodyPos` | `8.0` | `""` | Body position |
| 13 | `Pulse` | `Pulse` | `8.0` | `1/min` | Oximeter pulse rate |

### 1.2 Respiratory Event & Sleep-Stage Schema (`*_respevt.txt` & `*_stage.txt`)
- **`ADV_UCDDB_PILOT_01`:** `124` respiratory events (`HYP-O: 62`, `HYP-C: 50`, `APNEA-O: 7`, `HYP-M: 3`, `APNEA-M: 2`; durations `10.0–34.0 s`); `748` 30-second sleep stage epochs (codes `0–5`).
- **`ADV_UCDDB_PILOT_02`:** `306` respiratory events (`HYP-O: 263`, `APNEA-O: 28`, `APNEA-M: 6`, `HYP-C: 4`, `APNEA-C: 3`, `HYP-M: 1`, **`POSSIBLE: 1`**; durations **`9.0–34.0 s`**); `882` 30-second sleep stage epochs (codes `0–5`).
- **Critical Ontology Finding:** Presence of **`POSSIBLE` tags** and **sub-10s (`9.0 s`) annotated events** confirms the Phase 3 harmonizer must explicitly filter/flag `< 10.0 s` and `POSSIBLE` entries, and handle `"Sound"`/`"Soud"` label variants defensively.

---

## 2. OSASUD Metadata & `75 Hz` vs. `80`-Sample Packed PPG Inspection

Read strictly as pure JSON text from Figshare companion `preprocess_dataset.ipynb` (`326,685` B, `CC0`, zero code execution, zero `.pickle` deserialization):
- **Dataset Dimensions:** `961,357` 1-second rows $\times$ `18` columns across `30` stroke-unit patients.
- **Columns Verified:**
  - Metadata/Labels: `patient`, `timestamp_datetime`, `event`, `anomaly` (`NONE`, `HYPOPNEA`, `APNEA-CENTRAL`, `APNEA-MIXED`, `APNEA-OBSTRUCTIVE`).
  - 1 Hz Derived Vitals: `HR(bpm)`, `SpO2(%)`, `PI(%)`, `RR(rpm)`, `PVCs(/min)`.
  - Class-III PSG Arrays: `PSG_Abdomen`, `PSG_Flow`, `PSG_Position`, `PSG_Snore`, `PSG_Thorax`.
  - Packed Waveforms (`signal_*`): `signal_pleth`, `signal_ecg_i`, `signal_ecg_ii`, `signal_ecg_iii`.
- **`75 Hz` vs. `80`-Sample Packed Representation Status:** The inspected notebook outputs (`waveform_data.shape = (16008, 60, 80, 4)` and `max_values * 80` reshape) establish an 80-sample packed waveform representation per segment/row. The relationship between the reported native 75 Hz acquisition rate and the 80-sample packed representation, including any resampling, padding, or other preprocessing, remains subject to verification against the original binary dataset and its authoritative preprocessing implementation.

---

## 3. Unresolved Metadata & Access Items (`[UNRESOLVED-*]`)

| ID | Dataset / Scope | Unresolved Question |
|---|---|---|
| `[UNRESOLVED-ACCESS-1]` | MESA Sleep | Human NSRR DAUA submission & approval (`ACCESS_PENDING_UNVERIFIED`). |
| `[UNRESOLVED-ACCESS-2]` | PSG-Audio V3 & `19070` V5 | Logged-in ScienceDB session/FTP access (`Port 2121`) required to inspect full V3/V5 file trees and acquire pilot audio/EDF/RML samples. |
| `[UNRESOLVED-META-1]` | PSG-Audio & `19070` | Exact AASM 3% vs. 4% hypopnea rule variants, `.rml` / JSON schema fields, and PSG-Audio EDF/WAV sync offset distributions (pending sample acquisition). |
| `[UNRESOLVED-META-2]` | ScienceDB `19070` V5 | Confirm V5 ScienceDB web UI license badge (`CC BY 4.0` in JSON-LD vs. `CC BY-NC-ND 4.0` documented restriction) before lifting non-commercial/no-derivatives guards. |
| `[UNRESOLVED-META-3]` | OSASUD | Relationship between the reported native 75 Hz PPG acquisition rate and the 80-sample packed waveform representation in `dataset_OSAS.pickle` (resampling, padding, or other preprocessing). |
| `[UNRESOLVED-EVENT-1..3]` | Cross-Cohort Event Protocol | Gap-merging tolerance, lagged-$\text{SpO}_2$ boundary alignment rule, and hysteresis thresholds (to lock after PSG-Audio inspection). |
| `[UNRESOLVED-ENDPOINT-1..2]` | Cross-Device / Whole-Night | Non-inferiority retention margin $\delta_{\text{transfer}}$ and acceptable awake false-alarm ceiling. |
