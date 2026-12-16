"""Source provenance for simulator recordings.

Provenance is a closed enumeration. A recording's provenance is fixed at
construction and exposed read-only; there is no setter anywhere in the core.
"""

from __future__ import annotations

from enum import Enum


class SourceProvenance(str, Enum):
    REAL_RECORDING = "REAL_RECORDING"
    SYNTHETIC_FIXTURE = "SYNTHETIC_FIXTURE"

    @property
    def is_synthetic(self) -> bool:
        return self is SourceProvenance.SYNTHETIC_FIXTURE

    @property
    def display_label(self) -> str:
        return SYNTHETIC_DISPLAY_LABEL if self.is_synthetic else REAL_DISPLAY_LABEL


# Prefix required on identifiers of synthetic fixtures. Real recordings must not
# use it, so a synthetic fixture can never be mistaken for a patient recording.
SYNTHETIC_ID_PREFIX = "SYNTH-"

SYNTHETIC_DISPLAY_LABEL = "SYNTHETIC FIXTURE - NON-CLINICAL TEST DATA"
REAL_DISPLAY_LABEL = "REAL RECORDING - NON-CLINICAL RESEARCH PROTOTYPE"
