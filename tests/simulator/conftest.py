"""Make the isolated ``simulator/`` package importable without modifying root config."""

from __future__ import annotations

import sys
from pathlib import Path

_SIMULATOR_ROOT = Path(__file__).resolve().parents[2] / "simulator"
if str(_SIMULATOR_ROOT) not in sys.path:
    sys.path.insert(0, str(_SIMULATOR_ROOT))
