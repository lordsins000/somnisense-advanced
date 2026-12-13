-- Register M1-B2 qualified non-clinical research prototype bundle (keeping PENDING placeholder inactive)
INSERT INTO model_versions (
    model_tag,
    architecture,
    calibration_kind,
    bundle_sha256,
    calibrator_sha256,
    manifest_uri,
    active_for_research
) VALUES (
    'P6B_Hardened6B_DualPath_PlattCal_v1',
    'CausalCNN1D+CausalAudioMelCNN1D+BoundedQualityGateFusion+DualPathBoundaryFusion',
    'platt',
    '8c4b01697e95153748f55a6fc8c93f3fb1b5f14b391fb24a76343fa11eda7358',
    '30c8c8a2d3e16862e33d9e3729097e08c47bf70242481c8e56aca9e29fa7fd34',
    'P6B_Hardened6B_DualPath_PlattCal_v1/bundle_manifest.json',
    true
)
ON CONFLICT (model_tag) DO UPDATE SET
    bundle_sha256 = EXCLUDED.bundle_sha256,
    calibrator_sha256 = EXCLUDED.calibrator_sha256,
    manifest_uri = EXCLUDED.manifest_uri,
    active_for_research = EXCLUDED.active_for_research;
