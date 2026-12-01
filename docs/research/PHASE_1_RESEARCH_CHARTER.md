# Phase 1 Research Charter — SOMNISENSE ADVANCED

**Working Title:** SOMNISENSE ADVANCED: A Quality-Aware Multimodal AI Framework for Sleep-Related Respiratory Event Detection Using Synchronized Audio and Physiological Signals  
**Document Status:** Phase 1 Foundation Deliverable  
**Reference Date:** 1 December 2026  

---

## 1. Background & Motivation

Sleep-disordered breathing (SDB)—encompassing obstructive sleep apnea (OSA), central sleep apnea (CSA), mixed apnea, and hypopnea—carries substantial cardiovascular, neurocognitive, and metabolic morbidity. Clinical diagnosis relies on attended Type-I polysomnography (PSG), which is expensive, obtrusive, and access-constrained.

**SOMNISENSE Basic** established an operational baseline (`phase7_model_c:1.0.0`, L2-regularized Logistic Regression over 16 causal 1 Hz $\text{SpO}_2$ and $\text{HR}$ features across 60 s windows with 10 s stride, guarded by `phase3b_sqe:1.0.1`). While Basic achieved an out-of-fold AUROC of `0.8500` on 50 clinical PSG patients (`96,659` sleep-restricted windows), forensic auditing exposed fundamental physiological and architectural ceilings:

1. **Modality Blindness & Delayed Desaturation:** $\text{SpO}_2$ desaturation lags airway obstruction by 10–30 s and fails to detect mild arousal-terminated hypopneas without deep hypoxemia (`Patient 4`: AUPRC `0.1829`, Sensitivity `20.12%`).
2. **SQE–Physiology Collision:** Rule-based quality gates (`EXCESSIVE_SIGNAL_NOISE` / `POSSIBLE_MOTION_ARTIFACT`) rejected `7.95%` of true positive apnea/hypopnea windows (`34.13%` of mixed apnea windows) during UCDDB exploratory scoring because steep post-apnea resaturation slopes mimicked sensor artifacts.
3. **Unimodal Linear Ceiling & Miscalibration:** Adding linear HR features to $\text{SpO}_2$ yielded no statistically significant AUROC gain ($\Delta = +0.0002$, 95% CI `[-0.0111, +0.0116]`) while introducing severe cross-device drift (`hr_sampled_rmssd` PSI `2.6545`) and miscalibration (`ECE = 0.2226` on UCDDB Target A).
4. **Lack of Event Localization & Sleep-Stage Independence:** Fixed 60 s completed-window classification cannot pinpoint sub-window event onset/offset or distinguish obstructive vs. central/mixed mechanisms, and training strictly on `is_full_sleep_window` leaves awake operation uncharacterized.

Synchronized **respiratory audio** (tracheal, ambient, or consumer smartphone microphones) directly captures airway turbulence, inspiratory effort, snoring periodicity, silent apneas, and post-event recovery gasps with sub-second temporal resolution. Conversely, **physiological signals** ($\text{SpO}_2$, ECG/PPG, respiratory effort) capture systemic hypoxemic burden and silent central apneas where acoustic energy drops. Combining both modalities—**explicitly conditioned on continuous per-modality signal quality**—directly addresses the failure modes of each unimodal stream.

---

## 2. Primary Research Question & Hypotheses

### 2.1 Primary Research Question

> *Can synchronized respiratory audio and physiological signals, combined through explicit signal-quality-aware multimodal AI, improve respiratory-event detection, subtype discrimination, probability calibration, and temporal localization while maintaining reliability across recording devices, patient populations, and degraded/missing-modality conditions?*

### 2.2 Testable Scientific Hypotheses & Pre-Specified Endpoints

Each hypothesis designates **one primary endpoint** (tested via paired patient-clustered bootstrap 95% CIs, $B \ge 1,000$), **explicit secondary endpoints**, and separates **discrimination** from **calibration** without inventing ungrounded numerical margins:

| ID | Hypothesis | Primary Endpoint & Statistical Criterion | Explicit Secondary Endpoints |
|---|---|---|---|
| **H1 (Acoustic–Physiological Complementarity)** | Synchronized acoustic representations and causal physiological features improve respiratory-event localization over the strongest unimodal baseline under patient-disjoint 5-fold CV. | **Primary (Discrimination / Localization):** Paired patient-clustered 95% CI of $\Delta\text{Event-F1}$ ($\text{IoU} \ge 0.50$) vs. best unimodal baseline strictly $> 0$. | Window/frame `AUPRC`, `AUROC`, subtype macro-F1 (`OSA` vs. `CSA/MSA` vs. `Hypopnea`), `mIoU`, and onset/offset error (s). |
| **H2 (Quality-Aware Graceful Degradation)** | Conditioning multimodal fusion on continuous per-channel Signal Quality Indices (SQI) with structured modality dropout improves event localization under degraded/missing modalities vs. unweighted static fusion. | **Primary (Stress Discrimination):** Paired patient-clustered 95% CI of $\Delta\text{Event-F1}$ ($\text{IoU} \ge 0.50$) under controlled SNR/dropout stress tests vs. unweighted early/late fusion strictly $> 0$. | **Calibration:** `Brier score`, `Log Loss`, calibration slope/intercept, `ECE` (reported separately from discrimination); unimodal fallback retention. |
| **H3 (Cross-Device Acoustic Transfer)** | Domain-invariant acoustic preprocessing enables a PSG-Audio-trained acoustic model to retain meaningful cross-device discrimination on consumer smartphone (`48 kHz`) and digital voice-recorder (`16 kHz`) recordings (`ScienceDB 19070`, disclosing prior physiological exposure in Basic). | **Primary (Cross-Device Discrimination):** Cross-device `AUROC` lower 95% patient-clustered CI bound strictly $> 0.50$ AND bounded drop relative to in-domain PSG-Audio patient-disjoint `AUROC` (**exact non-inferiority retention margin $\delta_{\text{transfer}}$ is an unresolved protocol decision `[UNRESOLVED-ENDPOINT-1]`** pending Phase 2 baseline variance inspection). | Cross-device `Event-F1` ($\text{IoU} \ge 0.50$), `AUPRC`, and post-calibration `Brier score` / `ECE` (disclosing `19070` non-commercial `CC BY-NC-ND 4.0` scope). |
| **H4 (Calibration & Sleep/Wake Robustness)** | Out-of-fold temperature/Platt recalibration combined with non-EEG cardiorespiratory sleep/wake context reduces probability miscalibration relative to uncalibrated sleep-restricted models. | **Primary (Calibration):** Paired patient-clustered 95% CI of $\Delta\text{Brier Score}$ vs. uncalibrated baseline strictly $< 0$ on held-out/external cohorts. | **Calibration:** `Log Loss`, calibration intercept/slope, `ECE`; **Whole-Night Burden:** awake false alarms/hour (**exact acceptable false-alarm ceiling is an unresolved clinical-utility decision `[UNRESOLVED-ENDPOINT-2]`**). |

---

## 3. Scientific Problem Formulation

### 3.1 Primary Task: Event-Level Respiratory Detection & Temporal Localization

Given synchronized continuous streams up to time $t$ (or complete overnight/chunked recordings in retrospective PSG analysis), predict:
- **Dense frame/stride-level event probabilities** $p(y_t = 1 \mid \mathbf{x}_{\le t}^{\text{phys}}, \mathbf{x}_{\le t}^{\text{audio}}, \mathbf{q}_t)$ at fine temporal resolution (e.g., 1 s–5 s resolution inside 30–60 s causal/aligned context windows).
- **Predicted respiratory event intervals** $\{[\hat{s}_m, \hat{e}_m)\}$ with minimum clinical duration $\ge 10\text{ s}$ per AASM rules, evaluated via 1-to-1 IoU matching against PSG-annotated respiratory events.

### 3.2 Secondary Tasks

1. **Event Subtype Classification:** Discriminate `Obstructive Apnea (OSA)`, `Central/Mixed Apnea (CSA/MSA)`, `Hypopnea`, and `Normal Breathing` (where reference annotations support subtypes).
2. **Signal-Quality Assessment (SQI):** Continuous per-modality quality estimation (clean, mild artifact/noise, severe dropout/flatline, resaturation-safe physiology gating).
3. **Missing-Modality & Noise Stress Robustness:** Evaluate operation under `Audio + Phys`, `Phys-Only` (audio unavailable/noisy), and `Audio-Only` ($\text{SpO}_2$/HR dropout).
4. **Cross-Device Generalization:** Clinical tracheal/ambient microphones $\rightarrow$ smartphone & voice-recorder microphones; clinical Embla oximetry $\rightarrow$ Compumedics/Nonin/Jaeger oximetry.
5. **Night-Level Burden & AHI Estimation:** Predict overnight event burden / estimated AHI where full-night sleep-time definitions (PSG total sleep time vs. recording-time proxy) are explicitly documented.

### 3.3 Respiratory-Event Ontology & Snoring Separation

- **Obstructive Apnea:** $\ge 90\%$ airflow drop for $\ge 10\text{ s}$ with continued/increasing respiratory effort.
- **Central Apnea:** $\ge 90\%$ airflow drop for $\ge 10\text{ s}$ with absent inspiratory effort.
- **Mixed Apnea:** Absent inspiratory effort initially, followed by resumption of effort in the second half.
- **Hypopnea:** $\ge 30\%$ airflow reduction for $\ge 10\text{ s}$ accompanied by $\ge 3\%$ desaturation/arousal (AASM recommended) or $\ge 4\%$ desaturation (AASM acceptable).
- **Snoring:** Acoustic/vibratory airway phenomenon **strictly distinct from apnea/hypopnea**; modeled only as an auxiliary acoustic cue or separate auxiliary label, never merged into apnea ground truth.

### 3.4 Retrospective PSG Analysis vs. Causal Online / Wearable Inference

| Dimension | Retrospective PSG Research Mode | Causal Online / Wearable Inference Mode |
|---|---|---|
| **Temporal Causality** | **Full-recording access permitted** solely to investigate circulatory $\text{SpO}_2$ delay (`[t - W, t + Δ_lag]`) relative to airflow/acoustic onset | **Strictly causal (`<= t` only).** Must NEVER access future physiological or acoustic samples; retrospective lag compensation must NEVER leak into the wearable inference contract |
| **Sleep Staging** | Gold-standard EEG/EOG/EMG hypnogram available for post-hoc stratified error analysis | **Unavailable.** Must operate without EEG labels using whole-night cardiorespiratory/acoustic sleep-wake proxy or explicitly report false alarms/hour across wake+sleep |
| **Audio Capture** | Tracheal contact / bedside condenser mic (`PSG-Audio`) or phone/recorder (`ScienceDB 19070`) | Consumer smartphone bedside mic or wearable acoustic patch |
| **Physiology** | Clinical $\text{SpO}_2$, ECG, RIP effort belts | Consumer PPG/pulse oximetry ($\text{SpO}_2$, PR/HRV) $\pm$ minimal effort sensor |

---

## 4. Scope, Novelty Posture & Expected Academic Outcomes

- **Scope Boundary:** Phase 1 establishes the research foundation, dataset register, baseline audit, statistical protocol, and target architecture. No datasets are downloaded and no models are trained in Phase 1.
- **Novelty Posture:** Neither using CNNs, CatBoost, Explainable Boosting Machines, TabPFN, nor multimodal fusion is claimed as novel in isolation. The defensible contribution lies in **bridging acoustic and physiological signals with explicit continuous SQI-gated reliability adaptation, calibrated event-level temporal localization, and rigorous patient-disjoint + cross-device validation**.
- **Expected Academic Outcomes:**
  1. A reproducible, leakage-free multimodal benchmark pipeline respecting dataset licensing boundaries.
  2. Quantitative causal analysis of acoustic vs. physiological complementarity across apnea/hypopnea subtypes.
  3. Open-methodology evaluation of SQI-conditioned fusion vs. unweighted fusion and unimodal baselines under controlled degradation.
  4. Technical foundation for future Phase 6+ application and wearable hardware integration without altering frozen SOMNISENSE Basic.
