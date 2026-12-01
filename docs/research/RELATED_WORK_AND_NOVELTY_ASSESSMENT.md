# Related Work & Novelty Assessment — SOMNISENSE ADVANCED

**Literature Coverage Window:** 2021 – 1 December 2026  
**Assessment Standard:** Strictly evidence-based; publication dates distinguished from dataset release dates; zero fabricated citations or results.

---

## 1. Focused Scoping Literature Review (2021–2026)

> **Scope Note:** This section presents a **focused scoping review** of 13 verified peer-reviewed and preprint studies (2021–1 December 2026) directly relevant to SOMNISENSE ADVANCED's modalities and methodology. It is not a formal PRISMA systematic review and does not claim exhaustive database coverage.

### 1.1 Comparative Paper Matrix

| # | Authors & Date | DOI / URL | Dataset & $N$ | Modalities | Architecture | Validation Approach | Key Metrics | Key Limitations | Relevance to Advanced |
|---|---|---|---|---|---|---|---|---|---|
| 1 | **Romero, Ma, Brown & Hill** (2022) | `10.1109/JBHI.2022.3154719` | Proprietary home smartphone ($N=103$, 1–2 nights) | Smartphone audio | DNN on whole-night audio + AHI | Held-out home screening vs. HSAT | Mod OSA Sens 0.79 / Spec 0.80; Sev Sens 0.78 / Spec 0.93 | Unimodal audio; proprietary data; no sub-event localization | Establishes smartphone home acoustic screening baseline |
| 2 | **Song, Ding, Peng, Song & Zhang** (May 2025) | `10.1016/j.bspc.2024.107472` | PSG-Audio (205/50/50 + 50 held-out) | Breathing sound audio (9 s) | ConvNeXt–LSTM | Contrasted subject-dependent vs. **subject-independent** | Dep: Acc 88.32%, F1 86.28%; **Indep: Acc 68.55%, F1 60.29%** | **~20–26 pt collapse** on unseen patients; no physiology | Empirical proof against segment-level leakage & unimodal audio fragility |
| 3 | **Kim, Kim, Shin & Ko** (Oct 2025) | `10.2147/NSS.S553774` | PSG-Audio ($N=284$) | Audio (20 s clips) | Pretrained Whisper encoder + Transformer decoder (**ApneaWhisper**) | Clip- & frame-level temporal eval + AHI | Clip F1 **0.82**, Frame F1 **0.70** | Audio-only (vulnerable to noise/silent CSA); no SQI or calibration | Strongest published audio-only temporal segmentation baseline on PSG-Audio |
| 4 | **Han, Xia & Mascolo** (Apr 2026) | `10.1109/JBHI.2026.3685448` | PSG-Audio ($N=194$, >850 h) | Tracheal vs. ambient mic audio | Deep neural acoustic representation | Event/subtype + overnight screening | 90.8% apnea Acc, 83.3% apnea/hypopnea, 75.7% 3-subtype; Sev Sens 0.84 / Spec 0.97 | No smartphone cross-device eval; no physiological fusion | Quantifies tracheal vs. ambient microphone gap on PSG-Audio |
| 5 | **Levy, Álvarez, del Campo & Behar** (2023) | `10.1038/s41467-023-40604-3` | **12,923 PSGs** across 6 NSRR cohorts (incl. MESA, SHHS) | Single-channel $\text{SpO}_2$ | Deep CNN/residual (**OxiNet**) | External multi-cohort transfer | AHI ICC **0.96** (MESA/MrOS **0.94**, SHHS2 **0.95**); F1 0.75–0.84 | No event onset/offset localization; misses non-desaturating hypopneas | Sets external validation bar on MESA for $\text{SpO}_2$ |
| 6 | **Xie, Fonseca, van Dijk & Overeem** (Jun 2023) | `10.3390/diagnostics13132146` | Kempenhaeghe clinical PSG ($N=198$) | ECG + thoracic effort vs. EDR | Deep learning SDB event detector | Independent clinical test cohort | Event F1 **0.708**, AHI Spearman $r=0.922$, $\kappa=0.62$ | Requires chest belt; no audio; single center | Shows mechanical effort adds significant value beyond ECG alone |
| 7 | **Romero, Ma, Brown & Johnson** (2023) | `10.21437/Interspeech.2023-209` | Home monitoring ($N=103$, 157 nights) | Smartphone audio + abdominal effort | Early, latent, & late probability-sum DNN fusion | Participant-separated | Late fusion: AHI$\ge$15 AUC **0.91** (Sens 0.87, Spec 0.81); AHI$\ge$30 AUC **0.95** | **Static equal fusion**; no SQI gating; no event localization or calibration | Closest published audio + physiology fusion baseline |
| 8 | **Fayyaz, Strang, D'Souza & Beheshti** (2024) | `10.48550/arXiv.2402.17788` | NCH Sleep DataBank & CHAT (pediatric PSG) | Arbitrary subsets of PSG physiological signals | Missingness- & noise-robust multimodal deep model | Simulated missingness & low-SNR noise injection | CHAT F1 **83.1%**, AUROC **90.0%**; NCH F1 **81.7%**; AUROC > 0.90 under corruption | Pediatric cohorts; **no audio**; no explicit continuous SQI gating or event boundaries | Primary methodological precedent for missing/noisy modality robustness |
| 9 | **Zhang, Zhou et al.** (Jan 2025) | `10.2147/NSS.S492806` | Xi'an Hospital ($N=510$) + Apnea-ECG + UCDDB | ECG + $\text{SpO}_2$ | Multiscale cross-modal Transformer | Patient-level 60/20/20 + public benchmarks | Hospital Acc **91.38%**, AUROC **0.922**; UCDDB **90.56%** | Static ECG+$\text{SpO}_2$; no audio, no missing-modality adaptation, no localization | Strong physiological multimodal Transformer baseline |
| 10 | **Paul, Hassan, McCrae, Islam & Mosa** (Apr 2025) | `10.3390/bioengineering12040382` | PhysioNet Apnea-ECG & UCDDB | ECG + $\text{SpO}_2$ | Dual-branch CNN fusion + **Grad-CAM** | Cross-validation & held-out splits | Fusion Acc **~90–91.8%**, F1 **~0.90** | Small cohorts; no audio; post-hoc saliency only (no reliability weighting/calibration) | Illustrates XAI in physiological fusion |
| 11 | **Zhang et al.** (Apr 2025) | `10.3390/bioengineering12040399` | Synchronized PSG + radar ($N=35$) | FMCW radar (+ aux $\text{SpO}_2$) | Multitask U-Net + self-attention + SE | Event-level IoU matching | Event F1 **0.8019**; **77.75%** predictions at IoU $\in [0.8, 1.0]$ | Small cohort ($N=35$); specialized radar hardware | Validates IoU-based event-boundary localization protocol |
| 12 | **Elmi & Elmi** (Jul 2026) | `10.1088/1361-6579/ae8ca8` | SHHS & **MESA** | Reduced-channel EEG/EOG | Anchor-free state-space localization (**ApneaTime**) | Patient-disjoint in-cohort & SHHS$\rightarrow$MESA | Event F1 **78.5%** (in-cohort), **70.1%** (transfer); mIoU **0.56**; **ECE 5.3% $\rightarrow$ 2.1%** | EEG/EOG only (unusable without scalp electrodes); no audio/$\text{SpO}_2$/dropout | Direct precedent for IoU/mAP localization + temperature-scaled ECE on MESA |
| 13 | **Liu, Que, Bai & Yao** (Apr 2026) | `10.3389/fmed.2026.1775766` | Clinical screening cohort | Tabular clinical features | Gradient boosting | Calibration curve + Brier | **Brier score 0.079** | Static patient-level questionnaire/clinical screening; non-temporal | Demonstrates clinical calibration reporting standard |

### 1.2 Publication Date vs. Dataset Release Date Audit

- **PSG-Audio:** Initial ScienceDB release **Dec 2020** (V3 updated **Mar 2022**); *Scientific Data* paper published **3 Aug 2021**. Recent 2025–2026 works (`Song et al. 2025`, `Kim et al. 2025`, `Han et al. 2026`) rely on V1–V3 updates (~194–284 recordings).
- **ScienceDB `19070`:** Dataset released **Jan 2025** (updated mid-2025); *Scientific Data* paper published **1 Jul 2025**. No peer-reviewed external benchmark using `19070` as a cross-device target for PSG-Audio-trained models was identified up to 1 Dec 2026.

---

## 2. Critical Synthesis & Research Gaps

1. **Patient-Disjoint Generalization Gap in Audio Models:** Song et al. (2025) demonstrated an alarming drop from `88.32%` accuracy (`86.28%` F1) under subject-dependent splits down to `68.55%` accuracy (`60.29%` F1) under patient-disjoint splits on PSG-Audio. Unimodal acoustic models overfit room/microphone/patient acoustics.
2. **Absence of Quality-Conditioned Acoustic–Physiological Fusion:** Romero et al. (2023) fused smartphone audio and effort via static late probability summation without signal-quality gating. Conversely, Fayyaz et al. (2024) modeled missing/noisy physiological modalities in pediatric PSG without respiratory audio, continuous SQI conditioning, or event-boundary localization.
3. **Resaturation-Artifact & Desaturation-Lag Mismatch:** SOMNISENSE Basic's Phase 3D-B audit proved empirically that naive physiological SQE thresholds misclassify genuine steep post-apnea resaturation recoveries (`7.95%` of all true events; `34.13%` of mixed apneas), while physiological $\text{SpO}_2$ lags airway obstruction by 10–30 s relative to acoustic cues.
4. **Uncalibrated Event Localization:** While `ApneaTime` (Elmi & Elmi 2026) introduced IoU localization and post-hoc ECE calibration (`5.3% -> 2.1%`) on EEG/EOG, **no reviewed 2021–2026 study combines calibrated event-level localization, explicit SQI-conditioned audio+physiology fusion, missing-modality stress robustness, and clinical-to-smartphone cross-device evaluation.**

---

## 3. Defensible Novelty Assessment

### 3.1 Non-Novel Elements (Explicitly Disclaimed)
- Applying CNNs, ResNets, ConvNeXt, Transformers, CatBoost, EBMs, or TabPFN to sleep apnea signals is **not novel**.
- Concatenating or late-summing audio and physiological probabilities without quality/latency/missingness modeling is **already covered** by Romero et al. (2023).
- Generic missing-modality training on physiological PSG channels is **already covered** by Fayyaz et al. (2024).

### 3.2 Strongest Defensible Research Contribution

> **Defensible Thesis:** *A causal/latency-aligned, continuous-SQI-conditioned multimodal framework that quantifies acoustic–physiological complementarity across respiratory event subtypes, adapts fusion weights to real-time modality quality and availability (graceful degradation under noise/dropout), and delivers calibrated event-level temporal localization validated strictly under patient-disjoint and cross-device protocols.*

**Recommendation on Working Title:** The working title (*"SOMNISENSE ADVANCED: A Quality-Aware Multimodal AI Framework for Sleep-Related Respiratory Event Detection Using Synchronized Audio and Physiological Signals"*) remains scientifically valid and well targeted, **provided** the contribution claims focus squarely on:
1. **Explicit SQI-gated reliability adaptation** (replacing both naive static fusion and Basic's resaturation-colliding SQE rejections),
2. **Physiological-lag / acoustic-onset temporal alignment**, and
3. **Calibrated event-level localization + cross-device & missing-modality validation** (rather than raw architecture novelty).
