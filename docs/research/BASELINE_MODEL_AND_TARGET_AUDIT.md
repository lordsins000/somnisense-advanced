# Baseline Model & Target Audit — SOMNISENSE Basic

**Audit Target:** Completed and Frozen SOMNISENSE Basic System  
**Reference Locations (Read-Only):**  
- `C:\Users\LORD\Downloads\Minor_Project\SomniSense\` (preprocessing Phases 4–7, validation & evaluation reports)  
- `C:\Users\LORD\Downloads\Minor_Project\SomniSense_Team\` (5-container production stack, `ai-service/artifacts/model_c/`, QA & handover docs)  
**Audit Date:** 1 December 2026  

---

## 1. Frozen SOMNISENSE Basic Architecture

Verified from [`TEAM_HANDOVER_GUIDE.md`](file:///C:/Users/LORD/Downloads/Minor_Project/SomniSense_Team/docs/team/TEAM_HANDOVER_GUIDE.md) and [`SOMNISENSE_PHASE_4_5_FINAL_ACCEPTANCE_REPORT.md`](file:///C:/Users/LORD/Downloads/Minor_Project/SomniSense_Team/docs/qa/phase4_5/SOMNISENSE_PHASE_4_5_FINAL_ACCEPTANCE_REPORT.md):

| Layer | Technology / Component | Verified Version / Contract |
|---|---|---|
| **Reverse Proxy / Static Host** | `nginxinc/nginx-unprivileged:1.28-alpine` | `nginx/1.28.2`, host port `127.0.0.1:8088 -> 8080`, blocks `/internal/` |
| **Frontend SPA** | React + Vite + Tailwind CSS + Recharts | React `^19.3.1`, Vite `^8.3.6`, Tailwind `^4.3.5`, Recharts `^3.11.0` |
| **Backend API** | Spring Boot + Java 21 + Flyway | Spring Boot `4.2.0`, OpenJDK `21.0.13.1+2`, Flyway `V1`–`V8` |
| **Database** | PostgreSQL Alpine | PostgreSQL `19.0` (`somnisense_postgres_data` Docker volume) |
| **AI Service** | FastAPI (`python:3.14-slim-trixie`) | FastAPI `0.163.1`, scikit-learn `1.9.1`, **Model C `phase7_model_c:1.0.0`**, **SQE `phase3b_sqe:1.0.1`** |
| **Virtual Simulator** | FastAPI + NumPy (`python:3.14-slim-trixie`) | Synthetic scenarios (`normal_sleep`, `severe_osa`, `cheyne_stokes_csa`, `moderate_hypopnea`) |

### Basic Preservation Boundaries
SOMNISENSE Basic is **frozen and isolated**. Phase 1+ work in SOMNISENSE ADVANCED **must never** modify Basic files, retrain Model C, alter SQE, edit Basic Flyway schemas or Docker configs, commit inside Basic, copy Basic source code into Advanced, or introduce runtime dependencies on Basic.

---

## 2. Frozen Model C (`phase7_model_c:1.0.0`) Contract & Artifact Integrity

### 2.1 Pipeline & Input Contract
Verified from [`PHASE7_GATE5_MODEL_C_TRAINING_REPORT.md`](file:///C:/Users/LORD/Downloads/Minor_Project/SomniSense/PHASE7_GATE5_MODEL_C_TRAINING_REPORT.md), [`model_metadata.json`](file:///C:/Users/LORD/Downloads/Minor_Project/SomniSense_Team/ai-service/artifacts/model_c/model_metadata.json), and [`SOMNISENSE_MODEL_C_LIMITATIONS_AND_ERROR_ANALYSIS.md`](file:///C:/Users/LORD/Downloads/Minor_Project/SomniSense_Team/docs/qa/phase4/SOMNISENSE_MODEL_C_LIMITATIONS_AND_ERROR_ANALYSIS.md):

- **Model ID / Version:** `phase7_model_c` / `1.0.0`
- **Pipeline:** `SimpleImputer(strategy="median") -> StandardScaler(with_mean=True, with_std=True) -> LogisticRegression(penalty="l2", C=1.0, solver="lbfgs", max_iter=1000, random_state=42)` (`n_iter = 81`, fitted intercept `+0.28772939`).
- **Input Contract:** Strictly causal **16 physiological predictors** (`8` $\text{SpO}_2$ + `8` $\text{HR}$) computed on **1 Hz** streams over a **60-second window**, **10-second stride**, **360-second historical context** (for causal 300 s rolling 90th-percentile baseline), evaluated at a **fixed 0.50 threshold**.
- **Excluded Predictors:** Deferred Model D cross-correlation lags (`lag0`, `lag10`, `lag20`, which required 20 s forward look-ahead) and `hr_spo2_coupling_ratio` are 100% absent.

**Canonical 16 Predictors:**
1. $\text{SpO}_2$ (8): `spo2_mean`, `spo2_min`, `spo2_max`, `spo2_std`, `spo2_rolling_baseline`, `spo2_max_desaturation_depth`, `spo2_time_below_90`, `spo2_time_below_95`
2. $\text{HR}$ (8): `hr_mean`, `hr_min`, `hr_max`, `hr_std`, `hr_range`, `hr_slope`, `hr_sampled_rmssd`, `hr_mean_absolute_diff`

### 2.2 Independent On-Disk SHA-256 Verification (1 December 2026)

Computed directly via `Get-FileHash -Algorithm SHA256` against `C:\Users\LORD\Downloads\Minor_Project\SomniSense_Team\ai-service\artifacts\model_c\` and compared against `model_manifest.json` and `model_c_and_sqe_integrity.json`:

| Artifact | Verified On-Disk SHA-256 | Size (B) | Documented Manifest / Baseline Match |
|---|---|---:|---|
| `model_c_pipeline.joblib` | `faef00b08c6406bb0277c6ca05f15239acfc8365561d9c9a07eba3554939a6ca` | 1,553 | **EXACT MATCH** |
| `feature_schema.json` | `c4d1b2e26a15569cef6328d8e4d06f5dc5677f0d8b74f709f30c104715d472f7` | 7,634 | **EXACT MATCH** |
| `model_manifest.json` | `14d63230374df51179bfd7694b70d4c9b19226311d7d57d7a2d006d9f2481418` | 1,667 | **EXACT MATCH** |
| `model_metadata.json` | `02304cc6c5fa958d818bf899ab067c74d01c7d1a97580c63baf2ab669cf5a714` | 5,190 | **EXACT MATCH** |
| `inference.py` | `1e121ebb564ff87e6cfe0e8073b8414d85cb4cbd9e05db9c597d9ef045a46c19` | 11,064 | **DIFFERS FROM MANIFEST** (`eeae1f80...`, 10,774 B in `model_manifest.json` & `model_c_and_sqe_integrity.json`; recorded read-only without touching Basic) |

---

## 3. Reconciled Historical Results (Phase 6 vs. Phase 7)

All metrics below are **historical retrospective out-of-fold (OOF) 5-fold patient-disjoint CV results** on the 50-patient ScienceDB `10.57760/sciencedb.19070` cohort (`is_full_sleep_window == True`, `combined_eligible_primary == True`, Formulation C overlap $\ge 10.0\text{ s}$):

| Metric | Phase 6 Baseline (60 s disjoint stride, $N=16,751$) | Phase 7 Model C (60 s / 10 s stride, $N=96,659$) | Phase 7 95% Patient-Clustered CI ($B=1,000$) |
|---|---:|---:|:---:|
| **Patients** | 50 (49 evaluable for ranking; Patient 24 has 1 negative window) | 50 (49 evaluable; Patient 24 has 12 negative windows) | — |
| **Positive Prevalence** | 51.44% (`8,616 / 16,751`) | 51.09% (`49,382 / 96,659`) | — |
| **AUROC (Pooled)** | `0.8446` | **`0.8500`** | `[0.8032, 0.8859]` |
| **AUPRC (Pooled)** | `0.8140` | **`0.8176`** | `[0.7337, 0.8846]` |
| **Sensitivity (@0.50)** | `0.7225` | **`0.7283`** | `[0.6543, 0.7911]` |
| **Specificity (@0.50)** | `0.8396` | **`0.8473`** | `[0.7609, 0.9049]` |
| **Precision (@0.50)** | `0.8267` | **`0.8328`** | `[0.7586, 0.8888]` |
| **F1-Score (@0.50)** | `0.7711` | **`0.7771`** | `[0.7182, 0.8229]` |
| **Balanced Accuracy** | `0.7810` | **`0.7878`** | `[0.7485, 0.8202]` |
| **Brier Score** | `0.1642` | **`0.1605`** | `[0.1408, 0.1852]` |
| **Log Loss** | `0.5296` | **`0.5233`** | `[0.4548, 0.6187]` |

> [!IMPORTANT]
> **Critical Deployment & Holdout Caveat:** The serialized `model_c_pipeline.joblib` artifact was subsequently **refitted on 100% of the 50-patient cohort (`96,659` windows)**. Consequently, its final serialized weights were **never tested on an untouched internal holdout cohort**. Furthermore, in Phase 6 (`PHASE6D_MODEL_C_EXECUTION_REPORT.md`), adding HR predictors to $\text{SpO}_2$ yielded $\Delta\text{AUROC} = +0.0002$ (95% CI `[-0.0111, +0.0116]`) while reducing specificity by `-0.0306` (`[-0.0496, -0.0127]`), proving linear additive HR features did not outperform $\text{SpO}_2$ alone.

---

## 4. Audited Limitations & Scientific Gaps Driving SOMNISENSE ADVANCED

Reconciled across `PHASE5B_FINAL_SPECIFICATION.md`, `PHASE5B_FINAL_CLOSURE_AUDIT.md`, `PHASE6C_SPECIFICATION_ERRATA.md`, `PHASE6D_MODEL_C_PREFLIGHT_READINESS_REPORT.md`, `PHASE6D_MODEL_C_EXECUTION_REPORT.md`, `PHASE7_GATE5_MODEL_C_TRAINING_REPORT.md`, `SOMNISENSE_MODEL_C_LIMITATIONS_AND_ERROR_ANALYSIS.md`, and `SOMNISENSE_PHASE_3D_B_UCDDB_EXPLORATORY_PILOT_REPORT.md`:

| Limitation Area | Verified Evidence in Basic Reports | Required Resolution in SOMNISENSE ADVANCED |
|---|---|---|
| **1. Probability Miscalibration** | Intercept `+0.2877` reflects `51.09%` referral prevalence; Step 2F in-cohort `ECE = 8.03%`; UCDDB `ECE = 0.2226` (Target A, `16.66%` prev), `0.1492` (Target B), `0.3120` (ECG-HR). | Fold-isolated post-hoc calibration (temperature/Platt scaling) + prior-odds awareness; report calibration slope/intercept, reliability diagrams, Brier, and ECE. |
| **2. Cross-Device Feature Instability** | UCDDB vs. ScienceDB `19070` feature shift: `hr_sampled_rmssd` `PSI = 2.6545`, `hr_mean_absolute_diff` `PSI = 2.1595`, `spo2_rolling_baseline` `PSI = 1.7363`, `spo2_time_below_95` `PSI = 1.5427`. ECG-derived HR agreed on only `83.394%` of predictions vs. pulse. | Replace fragile 1 Hz pulse-jitter metrics with device-robust spectral/desaturation/acoustic features and test cross-device normalization explicitly. |
| **3. SQE–Apnea Collision & Artefacts (`AUD-001`, `AUD-006`)** | Phase 3B SQE blocked `7.95%` (`948 / 11,918`) of true UCDDB A+H windows (`34.13%` `APNEA-M`; `41.40%` of `UCDDB-025`) because rapid post-apnea resaturation (`1.8–9.97%/s`) tripped noise/motion/drift rules. Also `spo2_time_below_*` is unscaled on partial `48/60` windows and `hr_slope` uses mismatched `ddof`. | Replace hard binary pre-blocking with **continuous non-destructive SQI vectors** that distinguish smooth physiological resaturation from stochastic sensor dropout/flatlines; fix partial-window scaling and `ddof` math. |
| **4. Sleep-Wake Gating Limitations (`AUD-008`)** | Trained strictly on `is_full_sleep_window == True`, yet Basic has no EEG/sleep detector at inference—leaving awake movement/breath-holding uncharacterized. | Separate PSG-sleep-restricted evaluation from **whole-night wake-unfiltered evaluation** (reporting false alarms/hour across wake+sleep) and investigate non-EEG cardiorespiratory/acoustic sleep-wake gating. |
| **5. Unconfirmed MESA Evaluation** | `MESA_ACCESS_NOT_GRANTED` in Basic; parser/dry-run unit tests passed (`6/6`) with zero real MESA recordings evaluated. | Keep MESA status `ACCESS_PENDING_UNVERIFIED` until human NSRR DUA approval; run pre-registered physiological evaluation once approved. |
| **6. Sleep-Restricted & Boundary-Excluded Targets** | `163,540` total Phase 7 windows filtered down to `96,659` (`59.10%`); partial overlaps (`0 < overlap < 10 s`) excluded from binary training. | Evaluate across **continuous full-night timelines** including borderline transitions, using **event-level IoU matching** rather than discarding ambiguous boundaries. |
| **7. Overlapping-Window Dependence** | `60 s / 10 s` stride produces `83.3%` overlap; naive window metrics/CIs would understate variance. | Retain strict **patient-clustered bootstrap** and supplement window metrics with **1-to-1 IoU-matched event-level metrics** and patient-macro summaries. |
| **8. Historical Feature/Target Selection Caveat (`AUD-016`)** | Phase 5B/6B predictor whitelist and `10.0 s` Formulation C target were selected over the full 50-patient `19070` cohort prior to Gate 5 5-fold CV; patient clinical demographics remain unverified in model metadata. | Enforce **nested CV** so feature selection, hyperparameter tuning, and calibration never touch outer test folds; preserve `19070` prior-exposure boundary. |
| **9. Lack of Clinical Validation & Event Subtyping** | Model C outputs a binary window screening flag (`@0.50`) without onset/offset boundaries, OSA/CSA/hypopnea distinction, or prospective clinical trial validation. | Formulate event-level localization + subtype classification in research mode; maintain strict non-diagnostic framing. |
