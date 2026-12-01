# Validation & Statistical Analysis Plan — SOMNISENSE ADVANCED

**Reference Date:** 1 December 2026  
**Scope:** Pre-registered statistical protocol for Phase 2–5 experimentation  

---

## 1. Mandatory Anti-Leakage & Partitioning Controls

1. **Patient-Level Grouping Before Segmentation:** Partitioning into `train`, `validation/calibration`, and `test` **must occur strictly on `patient_id`** before sliding-window segmentation, spectrogram tiling, or event extraction. Every recording and window from a patient remains in a single partition.
2. **Nested Patient-Disjoint Cross-Validation:**
   - **Outer Loop ($K_{\text{outer}} = 5$, `StratifiedGroupKFold` by patient event burden / AHI tier):** Strictly reserved for unbiased performance estimation. No hyperparameter search, architecture choice, feature selection, or threshold/calibration tuning may inspect outer-test folds.
   - **Inner Loop ($K_{\text{inner}} = 3$ or $4$ on outer-train patients):** Used for hyperparameter tuning, feature/model selection, fusion weight learning, and post-hoc calibrator fitting.
3. **Fold-Specific Preprocessing & Normalization:** Median/robust imputers, scalers, spectral noise profiles, and SQI thresholds must be fit **exclusively inside each training fold** and applied deterministically to validation/test folds.
4. **Fold-Specific Calibration & Threshold Locking:** Probability calibrators (Platt scaling / temperature scaling / isotonic regression) and any operating decision thresholds must be fit on **inner validation / OOF training-fold patients only**. Outer-test threshold tuning is **strictly prohibited**.
5. **External Evaluation Firewall:**
   - **PSG-Audio-trained acoustic models** may undergo **cross-device acoustic transfer evaluation** on **ScienceDB `19070`** (`48 kHz` smartphone and `16 kHz` digital voice-recorder audio, which were never used in Basic's Model C training). Any report using `19070` **must explicitly disclose prior investigator exposure** (Basic's Model C used its `1 Hz` $\text{SpO}_2$/HR recordings) and **must not** represent `19070` as an entirely independent, unexposed multimodal physiological validation cohort.
   - **External physiological validation** is reserved for **MESA** (upon NSRR DUA approval), **UCDDB** (exploratory $N=25$), and **OSASUD** (acute stroke-unit shift).
   - **Never evaluate Basic's Model C `v1.0.0` (or any model trained on `19070`) using `19070` as an external benchmark.**

---

## 2. Annotation Harmonization & Target Ontology

| Dataset | Native Annotations | Harmonized Binary Core (Tier 1) | Harmonized Subtype Tier (Tier 2) | Special Protocol Handling |
|---|---|---|---|---|
| **PSG-Audio** | `.rml` (`APNEA_RML_clean` + stages + arousals) | Any apnea/hypopnea $\ge 10\text{ s}$ | `OSA`, `CSA/MSA`, `Hypopnea` | Verify exact 3% vs. 4% hypopnea rule in `.rml` headers in Phase 2 |
| **ScienceDB `19070`** | JSON/CSV AASM OSA, CSA, MSA, hypopnea + sleep structure | Any apnea/hypopnea $\ge 10\text{ s}$ | `OSA`, `CSA/MSA`, `Hypopnea` | Confirm exact JSON schema & 3% vs. 4% rule in Phase 2 |
| **MESA (NSRR)** | XML Profusion (`_hp3u_` 3%+arousal & `_hp4u_` 4%) | Dual evaluation: AASM 3% and 4% | `OSA`, `CSA/MSA`, `Hypopnea` | **Mandatory dual reporting** under both 3% and 4% ground truths |
| **UCDDB** | `*_respevt.txt` + `*_stage.txt` | All A+H vs. Obstructive-only sensitivity | Exploratory subtype audit (`41.4%` CSA/MSA) | Flag thermistor-only legacy scoring; exploratory only ($N=25$) |
| **OSASUD** | Embla 1-s rows (OSA, CSA, MSA, hypopnea) | All A+H (Class-III) | `OSA`, `CSA/MSA`, `Hypopnea` (no EEG arousal) | Explicitly report **no-EEG Class-III hypopnea under-scoring** & stroke comorbidity |

**Snoring Rule:** Snoring is strictly excluded from binary apnea/hypopnea ground-truth labels and treated solely as an auxiliary acoustic cue or auxiliary classification head.

**Sleep vs. Whole-Night Evaluation Modes:** Report both **(a) PSG-Sleep-Restricted Metrics** (diagnostic comparability against Model C) and **(b) Whole-Night Unfiltered Metrics** (reflecting real wearable operation without EEG hypnograms, explicitly tracking awake false alarms/hour).

**Retrospective vs. Causal Online Evaluation Separation:**
- **Retrospective PSG Delay Analysis:** May use future context (`t' > t`) strictly in clearly labeled offline ablations to quantify circulatory $\text{SpO}_2$ lag against airflow/acoustic onset.
- **Causal Online / Wearable Evaluation:** Strictly restricted to `[t - W, t]`; zero future samples permitted, ensuring retrospective lag compensation never leaks into the wearable inference contract.

---

## 3. Comprehensive Evaluation Metric Suite

### 3.1 Window / Frame Classification Metrics
*(Computed on both pooled OOF predictions and per-patient macro summaries across evaluable patients, explicitly documenting any single-class patients like Basic's Patient 24)*:
- **Ranking:** `AUROC`, `AUPRC` (with cohort prevalence baseline reported alongside).
- **Thresholded (fixed fold-locked operating point + `0.50` calibrated):** `Sensitivity` (Recall), `Specificity`, `Precision` (PPV), `F1-Score`, `Balanced Accuracy`.

### 3.2 Event-Level Detection & Localization Metrics
To convert dense frame/window probabilities $p_t$ into discrete predicted respiratory events $\{[\hat{s}_m, \hat{e}_m)\}$:
1. Apply fold-locked probability threshold $\tau$ (or hysteresis dual-threshold).
2. Filter minimum predicted duration $\ge 10.0\text{ s}$ (AASM standard).
3. Perform **1-to-1 optimal bipartite matching** (Hungarian / maximum-weight matching) against ground-truth events $\{[s_j, e_j)\}$ so a single long prediction cannot match multiple events (and vice versa).
4. **Metrics:**
   - **Event Sensitivity**, **Event Precision**, **Event F1** at primary $\text{IoU} \ge 0.50$, plus **IoU sweep** at $\text{IoU} \in \{0.10, 0.30, 0.50\}$ to separate missed events from boundary shifts.
   - **Mean IoU (mIoU)** across matched pairs.
   - **False Alarms per Hour** ($\text{FP events} / \text{evaluated hours}$).
   - **Onset Error** ($\hat{s}_m - s_j$, signed median/IQR and MAE in seconds) and **Offset Error** ($\hat{e}_m - e_j$).
5. **Overnight Burden:** Patient-level predicted event rate / estimated **AHI MAE**, **Spearman $r$**, and **ICC(2,1)** (only where sleep-time vs. recording-time denominator is verified).

#### Explicitly Unresolved Event-Matching Protocol Decisions (To Lock Before Phase 3 Modeling)
Because acoustic onset leads $\text{SpO}_2$ desaturation by 10–30 s, three protocol parameters cannot be arbitrarily hardcoded in Phase 1 without inspecting PSG-Audio event durations and inter-event gaps:
- **[UNRESOLVED-EVENT-1] Gap-Merging Tolerance:** Maximum brief dip below threshold (e.g., `2 s` vs. `3 s` vs. `0 s`) allowed when merging fragmented positive frames into one event.
- **[UNRESOLVED-EVENT-2] Lagged-Physiology Boundary Rule:** Whether $\text{SpO}_2$-only / physiological-fallback predictions are matched via pure IoU against airflow events or via an asymmetric physiological-delay tolerance window (e.g., $+10$ to $+30\text{ s}$ offset allowance) in secondary ablation reporting.
- **[UNRESOLVED-EVENT-3] Hysteresis Thresholding:** Single fixed threshold $\tau$ vs. onset/continuation hysteresis $(\tau_{\text{high}}, \tau_{\text{low}})$ tuned strictly inside inner validation folds.

### 3.3 Probability Calibration & Uncertainty Metrics
- **Brier Score** and **Log Loss (Cross-Entropy)**.
- **Logistic Calibration Intercept ($\alpha$) and Calibration Slope ($\beta$)** (ideal: $\alpha = 0$, $\beta = 1$).
- **Reliability Diagrams** (10 quantile/equal-mass bins + uniform bins).
- **Expected Calibration Error (ECE):** Reported with explicit **methodological caveats**—specifically that ECE is sensitive to bin count/binning scheme, masks signed under/over-confidence cancellations, and is distorted by base-rate prevalence shifts across cohorts (hence always paired with Brier, Log Loss, and calibration intercept/slope).

### 3.4 Robustness & Stratification Breakdowns
Every primary model must report stratified metrics by:
1. **Dataset** (PSG-Audio, ScienceDB `19070`, MESA 3%/4%, UCDDB, OSASUD).
2. **Device / Channel** (Tracheal mic vs. Ambient mic vs. Smartphone 48 kHz vs. Voice recorder 16 kHz; Embla vs. Nonin vs. Jaeger oximetry).
3. **Signal Quality Stratum** (Clean SQI, Mild Noise/Resaturation, Severe Artifact/Dropout).
4. **Modality Availability** (`Audio + Phys`, `Phys-Only`, `Audio-Only`, controlled synthetic SNR degradation & burst dropout curves).
5. **Patient-Level Distribution** (Macro Mean $\pm$ SD, Median, IQR, 10th/90th percentiles across patients).

---

## 4. Statistical Uncertainty & Hypothesis Testing

- **No i.i.d. Window Assumption:** Adjacent sliding windows share overlapping samples and intra-subject correlation; window-level parametric standard errors are **prohibited**.
- **Patient-Clustered Nonparametric Bootstrap:** Resample $N$ **patient clusters** with replacement ($B \ge 1,000$ replicates, fixed deterministic seed), aggregating all predictions per sampled patient to compute empirical 95% percentile CIs for all pooled, event-level, and calibration metrics.
- **Paired Model Comparisons:** Use identical patient-cluster bootstrap draws to compute paired $\Delta$ metrics (`Multimodal SQI-Gated` vs. `Best Unimodal`, `SQI-Gated` vs. `Static Fusion`, `Advanced` vs. `Basic Model C v1.0.0`), declaring superiority only if the 95% CI excludes zero in the hypothesized direction.
- **Patient-Macro Reporting:** Report patient-level distributions alongside pooled metrics so long recordings do not mask failure on mild/low-prevalence patients.
