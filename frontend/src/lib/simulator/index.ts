export {
  evaluateSimulatorEligibility,
  type EligibilityCheckItem,
  type SimulatorEligibilityResult,
} from './eligibility';
export {
  buildEnvelopeSvgPath,
  decodePcm16Envelope,
  type DecodedChannelEnvelope,
  type EnvelopeBucket,
  type Pcm16EnvelopeResult,
} from './pcm16';
export {
  analyzeSpo2Window,
  resolveCsvHeaders,
  type ResolvedCsvHeaders,
  type Spo2SamplePoint,
  type Spo2WindowAnalysis,
} from './spo2Series';
export {
  DEFAULT_PLAYBACK_SPEED,
  DEFAULT_WINDOW_SECONDS,
  formatPlaybackTimestamp,
  getAllowedActionsForState,
  isActionAllowedInState,
  isEndOfRecordingReached,
  isPlaybackSlotGoneError,
  MAX_PLAYBACK_SPEED,
  MAX_WINDOW_AUDIO_FRAMES,
  MAX_WINDOW_CSV_ROWS,
  MAX_WINDOW_SECONDS,
  MIN_PLAYBACK_SPEED,
  PLAYBACK_POLL_INTERVAL_MS,
  PLAYBACK_SPEED_PRESETS,
  TRANSITION_TABLE,
  validatePlaybackSpeed,
  validateSeekTarget,
  validateWindowDuration,
  WINDOW_DURATION_PRESETS,
  type NumericValidationResult,
} from './validation';
