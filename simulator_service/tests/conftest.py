"""Make simulator_service and M1-C1/C2 simulator packages importable for pytest."""

from __future__ import annotations

import sys
from pathlib import Path

_REPO_ROOT = Path(__file__).resolve().parents[2]
for p in (_REPO_ROOT / "simulator_service", _REPO_ROOT / "simulator"):
    sp = str(p)
    if sp not in sys.path:
        sys.path.insert(0, sp)
