# Data Governance & AI-Tool Policy — SOMNISENSE ADVANCED

**Effective Date:** 1 December 2026  
**Compliance Scope:** All Phase 1–6 data handling, external AI/LLM tooling, storage boundaries, and reproducibility controls  

---

## 1. Dataset Licensing & Legal Access Matrix

Publication open-access licenses (e.g., *Scientific Data* `CC BY 4.0`) **do not** automatically override dataset-level repository licenses or Data Use Agreements (DUAs). Every dataset must obey its strictest governing terms:

| Dataset | Governing Dataset License / Terms | Permitted Use | Strictly Prohibited Actions |
|---|---|---|---|
| **PSG-Audio** (`10.11922/sciencedb.00345`) | **CC BY 4.0** (+ ScienceDB institutional ethics/FTP terms) | Research & derivative modeling with attribution | Missing attribution; bypassing ScienceDB FTP terms or redistributing incomplete mirrors as official |
| **ScienceDB `19070` (Tao et al.)** | **CC BY-NC-ND 4.0** *(Dataset)* vs. `CC BY 4.0` *(Paper)* | **Strictly non-commercial** evaluation & research with attribution | **Commercial use, redistribution of derived datasets/caches, or publishing adapted derivative assets** (`NC` + `ND`) |
| **MESA Sleep (NSRR)** | **NSRR DUA** (Human approval required) | Approved investigator research only; mandatory MESA+NSRR citation | **Any download/access prior to DUA approval**; sharing files across unauthorized machines/accounts; re-identification |
| **UCDDB v1.0.0** (`10.13026/C26C7D`) | **ODC-By v1.0** | Open research & benchmarks with PhysioNet/authors attribution | Omitting attribution |
| **OSASUD** (`10.6084/m9.figshare.19214289`) | **CC0** (Public Domain) | Unrestricted research evaluation with proper scientific citation | Treating stroke-unit outcomes as general-population clinical screening evidence |

---

## 2. Clinical Privacy & External AI-Tool Restrictions

1. **Zero Clinical Data Upload to External AI Services:** Raw or derived PSG recordings (`.edf`, `.rec`, `.wav`, `.mp3`, `.rml`, `.xml`, `.pickle`, patient CSVs, or spectrograms) from **any** dataset—especially DUA-governed MESA or clinical PSG cohorts—**must NEVER** be uploaded, pasted, or streamed to external LLMs, cloud web-search APIs (Tavily), or external code-review SaaS (CodeRabbit).
2. **No Patient-Identifiable Information (PII):** Never log, commit, or transmit subject names, dates of birth, raw clinical timestamps containing identifiable hospital dates, or unmasked site IDs. Use deterministic pseudonymized internal IDs (`ADV_PSGA_0001`, `ADV_SDB_0001`, etc.) mapped solely inside local `I:\SOMNISENSE_ADVANCED_DATA\manifests\`.
3. **Code & Secrets Hygiene:** `.env` secrets, ScienceDB FTP tokens, NSRR API tokens, and `.dua` documents must remain strictly untracked (`.gitignore`) and never printed to terminal logs or documentation.
4. **Safe Deserialization (`OSASUD`):** Because `OSASUD` distributes `dataset_OSAS.pickle`, Phase 2+ ingestion must inspect/convert it once in an isolated local script into schema-validated `.parquet`/`.npz` under `I:\` rather than loading raw `.pickle` repeatedly across training runs.

---

## 3. Storage, Immutability & Data-Tier Separation

### 3.1 Volume Boundaries
- **`C:\Users\LORD\Downloads\Advanced_Minor\SOMNISENSE_ADVANCED\`:** Code, docs, configurations, small YAML/JSON experiment definitions, Git repository. **Zero large datasets or checkpoints.**
- **`I:\SOMNISENSE_ADVANCED_DATA\` (Deferred to Phase 2+):** `I:` (`INVENTORY`, partition on Disk 0 NVMe SSD alongside `C:`) is the designated research-data partition for all raw downloads, interim alignments, spectrogram/feature caches, checkpoints, and experiment outputs. Keep 100% outside Git.
- **`F:\` (BlackBox):** **Explicitly prohibited.** Never inspect, mount, or store any SOMNISENSE ADVANCED data on `F:\`.
- **SOMNISENSE Basic (`Minor_Project/`):** Frozen and read-only. Never write into Basic or link runtime dependencies to Basic's database/containers.

### 3.2 Raw Immutability & Selective Acquisition
- **Selective Acquisition:** Because full PSG-Audio (~986 GB) and full MESA (~385 GB) exceed `I:\` free capacity (`245.18 GiB`), download only selected recordings/batches (or use remote/channel-selective access where supported).
- **Immutable Raw Preservation:** Every downloaded archive/file in `I:\SOMNISENSE_ADVANCED_DATA\raw\` is hashed (`SHA-256`) on arrival, recorded in `manifests/raw_checksum_ledger.json`, and preserved **read-only and immutable**. Never delete acquired raw source files as routine pipeline cleanup.
- **Derived-Data Isolation:** Preprocessing scripts write strictly to separate derived-data directories (`interim/`, `processed/`, `spectrogram_cache/`, or `feature_cache/`) accompanied by a JSON preprocessing manifest (`git_commit`, `script_sha256`, `input_sha256`, `params`).

### 3.3 Strict Separation of Real Clinical Data vs. Synthetic Simulator Data

| Data Tier | Source | Permitted Role | Absolute Prohibition |
|---|---|---|---|
| **Tier 1: Real Clinical PSG** | `PSG-Audio`, `MESA` (post-DUA), `ScienceDB 19070` (cross-device acoustic transfer only) | Model training (`PSG-Audio`), cross-device consumer audio testing (`19070`, disclosing prior Basic physiological exposure & `CC BY-NC-ND 4.0`), external physiological validation (`MESA`) | Never represent `19070` as an unexposed physiological cohort; never mix `19070` into `PSG-Audio` training; never pool unharmonized labels blindly |
| **Tier 2: Exploratory / Stress Clinical** | `UCDDB` ($N=25$), `OSASUD` (stroke unit, $N=30$) | Exploratory robustness & clinical-shift stress testing only | Never claim population generalization from $N=25$ or stroke-unit cohorts |
| **Tier 3: Synthetic Simulator Data** | Virtual waveform generators / Basic simulator | Software pipeline integration, unit tests, latency & API contract verification | **NEVER train, tune, calibrate, or validate clinical AI models using synthetic simulator data** |
