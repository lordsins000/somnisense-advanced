# Phase 2 Data Acquisition Report — SOMNISENSE ADVANCED

**Date:** 1 December 2026  
**Research Data Root:** `I:\SOMNISENSE_ADVANCED_DATA\`  
**Phase 2 Download Budget:** Max `10.00 GiB` | **Actual Acquired:** `0.0587 GiB` (`63,036,510` bytes across `9` files)  
**Remaining Storage:** `I:\` = **`245.12 GiB` free** (`>= 220 GiB` limit met); `C:\` = **`122.41 GiB` free** (`>= 100 GiB` limit met)  

---

## 1. Per-Dataset Acquisition & Access Summary

| Dataset | Official Source / DOI | Access & License Verification | Phase 2 Acquisition Action | Status |
|---|---|---|---|---|
| **PSG-Audio (V3)** | `10.11922/sciencedb.00345` (`scidb.cn/en/detail?dataSetId=778740145531650048`) | Official JSON-LD verified: `V3` (`3.0.0`), `CC BY 4.0`, `PUBLIC`, `985,783,423,194` B (~918.08 GiB / 985.78 GB); file tree & FTP (`Port 2121`, passive mode) require logged-in ScienceDB account. Rejected partial Hugging Face mirror (`dust-systems/psg-audio`). | **0 bytes acquired** (`raw/psg_audio/` empty). Stopped rather than using incomplete mirror or unattended auth. | `ACCESS_REQUIRES_HUMAN_LOGIN` |
| **ScienceDB `19070` (V5)** | `10.57760/sciencedb.19070` (`scidb.cn/en/detail?dataSetId=7b5f1df9c3d4435baa0ff2dbecf487d9`) | Official JSON-LD verified: `V5` (`5.0.0`), `56,765,563,368` B (~52.87 GiB / 56.77 GB). JSON-LD reports `CC BY 4.0`, whereas `__NUXT__` metadata also references `by-nc-nd`; **conservative `CC BY-NC-ND 4.0` non-commercial / no-derivatives policy preserved**. File downloads require logged-in ScienceDB session. Prior Basic exposure on `1 Hz` $\text{SpO}_2$/HR preserved. | **0 bytes acquired** (`raw/sciencedb_19070/` empty). Stopped pending logged-in ScienceDB sample retrieval. | `ACCESS_REQUIRES_HUMAN_LOGIN` |
| **MESA Sleep (NSRR)** | `sleepdata.org/datasets/mesa` | Verified DAUA requirements (active `sleepdata.org` account, 1–2 paragraph research proposal, compliance screening, 1–3 week review). Zero credentials or signatures submitted on user's behalf. | **0 bytes acquired** (`raw/mesa_reserved/` verified empty). | `ACCESS_PENDING_UNVERIFIED` |
| **UCDDB v1.0.0** | `physionet.org/content/ucddb/1.0.0/` (`10.13026/C26C7D`) | Open PhysioNet (`ODC-By v1.0`). Prior Basic Phase 3D-B exploratory use (`N=25`) documented; **never** claimed as untouched confirmatory cohort. | **Acquired 2-subject pilot bundle** (`8` files, `62,709,825` B): `RECORDS`, `SHA256SUMS.txt`, `ADV_UCDDB_PILOT_01` & `ADV_UCDDB_PILOT_02` (`.rec`, `_respevt.txt`, `_stage.txt`). `100%` SHA-256 verified against `SHA256SUMS.txt`. | `ACQUIRED_PILOT_VERIFIED` |
| **OSASUD** | `10.6084/m9.figshare.19214289` (Collection `5630890`) | Figshare REST API verified `CC0` license on both `dataset_OSAS.pickle` (`3,280,142,234` B, `md5: b9ed560f4abf6100ce02cfc7cb0c121f`) and companion `preprocess_dataset.ipynb` (`326,685` B, `md5: 31d94a02efcdd89e6e95997050a1ea85`). | **Acquired companion notebook (`326,685` B)** and inspected JSON text without execution. Aborted `3.055 GiB` `.pickle` transfer at ~1 MB/s CDN rate and removed incomplete partial bytes; binary `.pickle` deferred to Phase 3 isolated conversion. | `METADATA_VERIFIED_PICKLE_DEFERRED` |

---

## 2. Cryptographic Checksum Ledger (Sanitized Identifiers)

Recorded in `I:\SOMNISENSE_ADVANCED_DATA\manifests\raw_checksum_ledger.json` (`9` files, `63,036,510` bytes, immutable raw storage):

| Dataset | Pseudonymized File | Size (Bytes) | Verified SHA-256 | Source Verification |
|---|---|---:|---|---|
| `ucddb` | `RECORDS` | 875 | `1f74753cc5af759b42d4bb6fff518e9c9ea773bccf93c27179aad60755afde1e` | Matches PhysioNet `SHA256SUMS.txt` |
| `ucddb` | `SHA256SUMS.txt` | 8,532 | `c844fb0eb8bc35936d7a5b07cecab895e29d9a2c93dac3a23465e799e00385a1` | Authoritative PhysioNet index |
| `ucddb` | `ADV_UCDDB_PILOT_01.rec` | 28,765,440 | `4c0d875242cbf7a9053384e711f7997b1053991e49925cfda1bc70ac37015d36` | Matches PhysioNet `SHA256SUMS.txt` |
| `ucddb` | `ADV_UCDDB_PILOT_01_respevt.txt` | 9,960 | `b09fc54b1af57ba5eff3fc647fd25f6b9c5029b269477a2de877fde3659f82a4` | Matches PhysioNet `SHA256SUMS.txt` |
| `ucddb` | `ADV_UCDDB_PILOT_01_stage.txt` | 2,244 | `9b05084ffce64a2f406df42ca9b2ccb0766bdecdd20771ece2a1e4ba686d5b6c` | Matches PhysioNet `SHA256SUMS.txt` |
| `ucddb` | `ADV_UCDDB_PILOT_02.rec` | 33,895,680 | `0a71fc60275c78d3917730cc23c2b87d81b44373945121530bd866b00542c406` | Matches PhysioNet `SHA256SUMS.txt` |
| `ucddb` | `ADV_UCDDB_PILOT_02_respevt.txt` | 24,448 | `82c214b736bb51b4207ec59e9abf2e2f2daeb19f54d905ba5a949981f2b8f689` | Matches PhysioNet `SHA256SUMS.txt` |
| `ucddb` | `ADV_UCDDB_PILOT_02_stage.txt` | 2,646 | `b4d88653c8c4729ed900a6932604cd52fd93b672c9134dc47a506eb7fb98f972` | Matches PhysioNet `SHA256SUMS.txt` |
| `osasud` | `preprocess_dataset.ipynb` | 326,685 | `b24e85e8c1691e2f190643ebc74e14bd43c320a5935f840242b16185664c6dae` | Figshare API `19214292` (`CC0`) |

---

## 3. Project-Lead Action Checklist (MESA DAUA & ScienceDB Retrieval)

### 3.1 MESA Sleep NSRR DAUA Checklist (Human Submission Only)
- [ ] Register / sign in to Project Lead account on `https://sleepdata.org`.
- [ ] Start DAUA request for **MESA Sleep** (`https://sleepdata.org/datasets/mesa`).
- [ ] Prepare 1–2 paragraph research description specifying: (a) target channels (`SpO2`, `HR`, `OxStatus`, `ECG`, `Pleth`, thoracic/abdominal RIP, airflow, Profusion/NSRR XML events including `_hp3u_` and `_hp4u_`), (b) statistical/ML plan (patient-disjoint validation of physiological branch, 3% vs. 4% hypopnea sensitivity, calibration), and (c) non-commercial academic research goal.
- [ ] Review compliance terms (including 28 CFR Part 202 / NSRR data-sharing restrictions) and personally accept/submit the agreement.
- [ ] Record approval confirmation before any download into `I:\SOMNISENSE_ADVANCED_DATA\raw\mesa_reserved\`.

### 3.2 ScienceDB Manual Pilot Retrieval (PSG-Audio V3 & `19070` V5)
- [ ] Sign in to Science Data Bank (`scidb.cn`) using Project Lead credentials.
- [ ] For **PSG-Audio V3 (`10.11922/sciencedb.00345`)**: retrieve official ScienceDB passive FTP (`Port 2121`) credentials or web file listing, verify V3 completeness (`APNEA_EDF`, `APNEA_RML`, `APNEA_RML_clean`, `48 kHz` audio), and download `2–3` complete representative patient bundles (`<= 5 GiB`) into `I:\SOMNISENSE_ADVANCED_DATA\raw\psg_audio\`.
- [ ] For **ScienceDB `19070` V5 (`10.57760/sciencedb.19070`)**: confirm the displayed V5 dataset license badge vs. `CC BY-NC-ND 4.0`, and download `2–3` consumer audio + JSON/CSV sample bundles (`<= 2 GiB`) into `I:\SOMNISENSE_ADVANCED_DATA\raw\sciencedb_19070\`.
