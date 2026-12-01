# Phase 2 Environment Setup Report — SOMNISENSE ADVANCED

**Date:** 1 December 2026  
**Workspace:** `C:\Users\LORD\Downloads\Advanced_Minor\SOMNISENSE_ADVANCED`  
**Toolchain:** `uv 0.13.9` (`6b2d39dcc 2026-11-17 x86_64-pc-windows-msvc`), `git 2.56.0.windows.4`  
**Environment Status:** **PASS** (Python `3.12.16` `.venv` initialized, locked, synced, and smoke-tested)  

---

## 1. Python Version Selection & Compatibility Rationale

- **System Python (`3.15.2`):** Explicitly avoided as mandated; scientific and future ML/DL wheels (`pyedflib`, PyTorch CUDA, CatBoost, TabPFN) are not reliably supported on 3.15.
- **Selected Version (`3.12.16`):** Verified pre-installed CPython `3.12.16` (`C:\Users\LORD\AppData\Roaming\uv\python\cpython-3.12-windows-x86_64-none\python.exe`), pinned via [`.python-version`](file:///C:/Users/LORD/Downloads/Advanced_Minor/SOMNISENSE_ADVANCED/.python-version) and constrained in [`pyproject.toml`](file:///C:/Users/LORD/Downloads/Advanced_Minor/SOMNISENSE_ADVANCED/pyproject.toml) (`requires-python = ">=3.12,<3.13"`). Fallback to Python `3.11` was unnecessary because all Phase 2 inspection dependencies resolved and passed cleanly on `3.12.16`.

---

## 2. Environment Artifacts & Dependency Scope

| Artifact | Purpose | Git Tracking Policy |
|---|---|---|
| [`.python-version`](file:///C:/Users/LORD/Downloads/Advanced_Minor/SOMNISENSE_ADVANCED/.python-version) | Pins Python `3.12` | Tracked in Phase 2+ |
| [`pyproject.toml`](file:///C:/Users/LORD/Downloads/Advanced_Minor/SOMNISENSE_ADVANCED/pyproject.toml) | Minimal Phase 2 dependency manifest | Tracked in Phase 2+ |
| [`uv.lock`](file:///C:/Users/LORD/Downloads/Advanced_Minor/SOMNISENSE_ADVANCED/uv.lock) | Reproducible dependency lockfile (`20` resolved packages) | Tracked in Phase 2+ |
| `.venv/` | Local virtual environment inside Advanced workspace | **Git-ignored** (`.gitignore`) |

### Installed Packages (`19` packages in `.venv`, `uv pip check`: 0 conflicts)

| Category | Package | Installed Version |
|---|---|---|
| Core Array & Scientific | `numpy` | `2.5.5` |
| Core Tabular & Alignment | `pandas` | `2.3.3` |
| Signal Processing / Stats | `scipy` | `1.18.1` |
| Clinical PSG / EDF Reader | `pyedflib` | `0.1.42` |
| Audio I/O | `soundfile` | `0.14.0` |
| XML / RML / Safe Parsing | `lxml`, `defusedxml` | `6.2.1`, `0.7.1` |
| Test Runner (`dev` group) | `pytest` | `9.2.0` |
| Transitive Support (`11`) | `cffi`, `colorama`, `iniconfig`, `packaging`, `pluggy`, `pycparser`, `pygments`, `python-dateutil`, `pytz`, `typing-extensions`, `tzdata` | Locked in `uv.lock` |

**Deferred Frameworks (Strictly Not Installed in Phase 2):** PyTorch, CUDA Torch wheels, TabPFN, CatBoost, InterpretML/EBM, and Transformer/audio modeling packages.

---

## 3. Smoke-Test Verification

Executed via `uv run python` and `uv pip check`:
- **Python Interpreter:** `3.12.16 (main, Oct 26 2026, 14:10:56) [MSC v.1944 64 bit (AMD64)]`
- **Imports & Compatibility:** `numpy` (`2.5.5`), `scipy` (`1.18.1`), `pandas` (`2.3.3`), `pyedflib` (`0.1.42`), `soundfile` (`0.14.0`), `lxml.etree` (`6.2.1`), `defusedxml.ElementTree`, and `pytest` (`9.2.0`) all imported cleanly; `numpy.linspace(0, 1, 100)` verified; `uv pip check` reported `Checked 19 packages in 3ms — All installed packages are compatible`.
- **GPU Tests:** None executed (prohibited in Phase 2).
