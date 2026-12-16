export type CohortOrigin =
  | 'APSAA_V2'
  | 'SCIENCEDB_19070'
  | 'MESA'
  | 'UCDDB'
  | 'OSASUD'
  | 'SYNTHETIC_SIM';

export type SyncContract =
  | 'CONTRACT_A_RETROSPECTIVE'
  | 'CONTRACT_B_STREAMING'
  | 'UNSYNCHRONIZED';

export type SessionLifecycleStatus =
  | 'CREATED'
  | 'UPLOADING'
  | 'STREAM_VALIDATED'
  | 'SYNC_AUDITED'
  | 'READY'
  | 'FAILED'
  | 'ARCHIVED';

export type StreamKind =
  | 'RAW_AUDIO_WAV'
  | 'SPO2_1HZ_CSV'
  | 'HR_1HZ_CSV'
  | 'ANNOTATIONS_JSON';

export type CalibrationKind =
  | 'none'
  | 'temperature_only'
  | 'platt'
  | 'isotonic'
  | 'cubic_logit';

export type JobStatus =
  | 'QUEUED'
  | 'LOADING_CHECKPOINTS'
  | 'EXTRACTING_FEATURES'
  | 'INFERRING'
  | 'CALIBRATING'
  | 'POSTPROCESSING'
  | 'COMPLETED'
  | 'ABSTAINED_FULL'
  | 'FAILED';

export type OperatingRegime =
  | 'MAXF1'
  | 'FA_LE_10'
  | 'FA_LE_5'
  | 'FA_LE_5_CONSERVATIVE';

export type CalibrationStatus = 'CALIBRATED_TRAIN_ONLY' | 'UNCALIBRATED_RAW';

export type AuditOutcome = 'ALLOW' | 'DENY' | 'ERROR';

export const SOMNISENSE_ROLES = [
  'researcher_analyst',
  'clinician_reviewer',
  'ml_operator',
  'system_admin',
  'patient',
] as const;

export type SomnisenseRole = (typeof SOMNISENSE_ROLES)[number];

export interface LocalDevTokenRequest {
  subject: string;
  roles: readonly SomnisenseRole[];
}

export interface LocalDevTokenResponse {
  accessToken: string;
  tokenType: string;
  expiresInSeconds: number;
}

export type AuthMode = 'local-dev' | 'bff-oidc' | 'oidc-unconfigured';

export type AccountLifecycleStatus = 'PENDING_ACTIVATION' | 'ACTIVE' | 'SUSPENDED';

export type AuthStatus = 'loading' | 'authenticated' | 'unauthenticated' | 'error';

export type AuthTerminationReason =
  | 'SIGNED_OUT'
  | 'SESSION_EXPIRED'
  | 'UNAUTHORIZED_401';

export interface AuthSession {
  sessionId?: string;
  subject: string;
  displayName?: string;
  accountStatus?: AccountLifecycleStatus;
  roles: readonly SomnisenseRole[];
  issuer: string | null;
  issuedAtIso: string | null;
  expiresAtIso: string;
  authMode: AuthMode;
}

export interface TenantMembershipSummary {
  membershipId: string;
  tenantId: string;
  tenantSlug: string;
  userId: string;
  tenantRole: string;
  membershipStatus: 'ACTIVE' | 'REVOKED' | 'SUSPENDED';
  createdAt: string;
}

export interface CurrentAccountResponse {
  userId: string;
  oidcIssuer: string;
  oidcSubject: string;
  displayName: string | null;
  accountStatus: AccountLifecycleStatus;
  platformRoles: readonly string[];
  tenantMemberships: readonly TenantMembershipSummary[];
  activatedAt: string | null;
  suspendedAt: string | null;
  createdAt: string;
}

export interface AuthLogoutResponse {
  loggedOut: boolean;
  idpLogoutUrl: string | null;
}

export interface ProblemDetailPayload {
  title?: string;
  detail?: string;
  status?: number;
  instance?: string;
  errorCode?: string;
}

export interface ActuatorHealthResponse {
  status: string;
}

export interface StreamAssetResponse {
  assetId: string;
  sessionId: string;
  streamKind: StreamKind;
  sha256Hex: string;
  byteSize: number;
  sampleRateHz: number | null;
  createdAt: string;
  idempotentReplay: boolean;
  checksumVerified: boolean;
}

export type ProvenanceKind = 'SYNTHETIC_FIXTURE' | 'REAL_RECORDING';

export interface CreateSessionRequest {
  patientPseudonym: string;
  cohortOrigin: CohortOrigin;
  syncContract: SyncContract;
  syncSlope?: number | null;
  syncInterceptS?: number | null;
  durationSeconds: number;
}

export interface SessionResponse {
  sessionId: string;
  patientId: string;
  patientPseudonym: string;
  cohortOrigin: CohortOrigin;
  ownerSubject: string;
  lifecycleStatus: SessionLifecycleStatus;
  syncContract: SyncContract;
  syncSlope: number | null;
  syncInterceptS: number | null;
  durationSeconds: number;
  ingestedAt: string;
  finalizedAt: string | null;
  researchDisclaimer: string;
  streams: readonly StreamAssetResponse[];
}

export interface SessionFinalizeResponse {
  sessionId: string;
  finalizedAt: string;
  lifecycleStatus: SessionLifecycleStatus;
  cohortOrigin: CohortOrigin;
  provenance: ProvenanceKind;
  provenanceLabel: string;
  syncContract: SyncContract;
  durationSeconds: number;
  idempotentReplay: boolean;
  researchDisclaimer: string;
  streams: readonly StreamAssetResponse[];
}

export interface ModelVersionResponse {
  modelVersionId: string;
  modelTag: string;
  architecture: string;
  calibrationKind: CalibrationKind;
  bundleSha256: string;
  calibratorSha256: string | null;
  activeForResearch: boolean;
  createdAt: string;
}

export interface AuditLogResponse {
  auditId: number;
  actorSubject: string;
  actorRole: string;
  actionType: string;
  targetResource: string;
  requestId: string;
  outcome: AuditOutcome;
  occurredAt: string;
}

export interface QualityAssessmentResponse {
  qcId: string;
  sessionId: string;
  provenance: string;
  provenanceLabel: string;
  syncContract: SyncContract;
  qcSchemaVersion: string;
  validAudioPct: number;
  validSpo2Pct: number;
  clippedMaskedPct: number;
  featureQuantiles: Record<string, unknown> | null;
  assessedAt: string;
  researchDisclaimer: string;
}

export interface PredictionRunResponse {
  runId: string;
  sessionId: string;
  provenance: string;
  provenanceLabel: string;
  modelTag: string;
  bundleSha256: string;
  qualityAssessmentId: string | null;
  jobStatus: JobStatus;
  calibrationStatus: CalibrationStatus;
  syncContractUsed: SyncContract;
  operatingRegime: OperatingRegime;
  qcRuleProfile: string;
  applyQualitySafetyRules: boolean;
  calibratorSha256: string | null;
  hysteresisConfig: Record<string, unknown> | null;
  hardQualityMaskedReasons: Record<string, unknown> | readonly string[] | null;
  outputNpzSha256: string | null;
  abstainPct: number | null;
  audioActivePct: number | null;
  spo2ActivePct: number | null;
  meanGatePhys: number | null;
  meanGateAudio: number | null;
  maxGateAudioObserved: number | null;
  eventRatePerValidHour: number | null;
  errorCode: string | null;
  createdAt: string;
  completedAt: string | null;
  researchDisclaimer: string;
}

export type SimulatorPlaybackState =
  | 'READY'
  | 'PLAYING'
  | 'PAUSED'
  | 'STOPPED'
  | 'FINALIZED';

export type SimulatorControlAction =
  | 'play'
  | 'pause'
  | 'resume'
  | 'seek'
  | 'set_speed'
  | 'stop'
  | 'finalize';

export interface InitPlaybackRequest {
  speed?: number | null;
}

export type ControlPlaybackRequest =
  | { action: 'play' | 'pause' | 'resume' | 'stop' | 'finalize' }
  | { action: 'seek'; targetS: number }
  | { action: 'set_speed'; speed: number };

export interface PlaybackWindowRequest {
  windowS: number;
  startS?: number | null;
  includeAudio?: boolean;
  includeSpo2?: boolean;
  maxFrames?: number;
  maxRows?: number;
}

export interface WavMetaPublicDto {
  sampleRateHz: number;
  channels: number;
  bitsPerSample: number;
  frameCount: number;
  durationS: number;
  sha256Hex: string;
}

export interface CsvMetaPublicDto {
  columnNames: readonly string[];
  columnCount: number;
  rowCount: number;
  validSpo2Count: number;
  missingSpo2Count: number;
  firstTimestampS: number;
  lastTimestampS: number;
  sha256Hex: string;
}

export interface PlaybackStateResponse {
  playbackId: string;
  sessionId: string;
  provenance: string;
  provenanceLabel: string;
  syncContract: SyncContract;
  state: SimulatorPlaybackState;
  positionS: number;
  durationS: number;
  speed: number;
  hasAudio: boolean;
  hasSpo2: boolean;
  wav: WavMetaPublicDto | null;
  csv: CsvMetaPublicDto | null;
  volatileInstanceNotice: string;
  researchDisclaimer: string;
}

export interface AudioWindowPublicDto {
  startS: number;
  endS: number;
  startFrame: number;
  frameCount: number;
  sampleRateHz: number;
  channels: number;
  sourceSha256: string;
  pcm16Base64: string;
}

export interface Spo2RowPublicDto {
  timestampS: number;
  spo2: number | null;
  extraValues: readonly (number | null)[];
}

export interface Spo2WindowPublicDto {
  startS: number;
  endS: number;
  rows: readonly Spo2RowPublicDto[];
  sourceSha256: string;
}

export interface PlaybackWindowResponse {
  playbackId: string;
  sessionId: string;
  provenanceLabel: string;
  positionS: number;
  state: SimulatorPlaybackState;
  audio: AudioWindowPublicDto | null;
  spo2: Spo2WindowPublicDto | null;
  researchDisclaimer: string;
}

export type QcRuleProfile =
  | 'R6_Composite_Hardened6B'
  | 'R7_Composite_Plus_FloorJump120s'
  | 'R0_Phase6A_Rail01';

export interface FeatureQuantileSummaryDto {
  support_s: number;
  p0: number;
  p50: number;
  p95: number;
  p99: number;
  p100: number;
}

export interface QualityCheckRequest {
  qcRuleProfile?: QcRuleProfile | null;
}

export interface CreateRunRequest {
  modelTag?: string | null;
  operatingRegime?: OperatingRegime | null;
  calibrationMode?: CalibrationStatus | null;
  qcRuleProfile?: QcRuleProfile | null;
  applyQualitySafetyRules?: boolean | null;
}

export interface HysteresisConfigDto {
  smooth_s?: number;
  t_enter?: number;
  t_exit?: number;
  merge_gap_s?: number;
  min_dur_s?: number;
}

export interface PredictedEventResponse {
  intervalId: string;
  runId: string;
  onsetRelS: number;
  offsetRelS: number;
  durationS: number;
  peakProb: number;
  meanProb: number;
  usedAudioBranch: boolean;
}

export interface TimelineSliceParams {
  startS?: number;
  endS?: number | null;
  downsampleFactor?: number;
}

export interface TimelineSliceResponse {
  runId: string;
  sessionId: string;
  provenance: string;
  provenanceLabel: string;
  modelTag: string;
  bundleSha256: string;
  qualityAssessmentId: string | null;
  syncContractUsed: SyncContract;
  outputNpzSha256: string;
  nPoints: number;
  startS: number;
  endS: number;
  downsampleFactor: number;
  tRelS: readonly number[];
  spo21hz: readonly (number | null)[];
  prob1hz: readonly (number | null)[];
  abstainMask: readonly boolean[];
  gatePhys: readonly (number | null)[];
  gateAudio: readonly (number | null)[];
  physMaskEffective: readonly boolean[];
  audioMaskEffective: readonly boolean[];
  researchDisclaimer: string;
}

export const ACTIVE_NON_TERMINAL_JOB_STATUSES: readonly JobStatus[] = [
  'QUEUED',
  'LOADING_CHECKPOINTS',
  'EXTRACTING_FEATURES',
  'INFERRING',
  'CALIBRATING',
  'POSTPROCESSING',
] as const;

export const TERMINAL_JOB_STATUSES: readonly JobStatus[] = [
  'COMPLETED',
  'ABSTAINED_FULL',
  'FAILED',
] as const;

export interface AssignReviewerRequest {
  reviewerSubject: string;
}

export interface ReviewerAssignmentResponse {
  assignmentId: string;
  sessionId: string;
  reviewerSubject: string;
  assignedAt: string;
}

export type TenantStatus = 'ACTIVE' | 'SUSPENDED';

export type TenantRole =
  | 'researcher_analyst'
  | 'clinician_reviewer'
  | 'ml_operator'
  | 'patient';

export type PlatformRoleName = 'system_admin';

export interface TenantResponse {
  tenantId: string;
  tenantSlug: string;
  displayName: string;
  tenantStatus: TenantStatus;
  createdAt: string;
}

export interface CreateTenantRequest {
  tenantSlug: string;
  displayName: string;
}

export interface UserAccountResponse {
  userId: string;
  oidcIssuer: string;
  oidcSubject: string;
  displayName: string | null;
  accountStatus: AccountLifecycleStatus;
  activatedAt: string | null;
  suspendedAt: string | null;
  createdAt: string;
}

export interface UserAccountDetailResponse {
  userId: string;
  oidcIssuer: string;
  oidcSubject: string;
  displayName: string | null;
  accountStatus: AccountLifecycleStatus;
  platformRoles: readonly PlatformRoleName[];
  tenantMemberships: readonly TenantMembershipSummary[];
  activatedAt: string | null;
  suspendedAt: string | null;
  createdAt: string;
}

export interface ProvisionUserRequest {
  oidcIssuer: string;
  oidcSubject: string;
  displayName?: string | null;
}

export interface AccountStatusUpdateRequest {
  accountStatus: AccountLifecycleStatus;
}

export interface GrantTenantMembershipRequest {
  userId: string;
  tenantRole: TenantRole;
}

export interface AdminReviewerAssignmentResponse {
  assignmentId: string;
  sessionId: string;
  patientPseudonym: string;
  ownerSubject: string;
  reviewerSubject: string;
  assignedAt: string;
}

export interface AuditLogFilterParams {
  limit?: number;
  outcome?: AuditOutcome;
  actionType?: string;
  actorSubject?: string;
}

export type LinkStatus = 'ACTIVE' | 'REVOKED';

export type ConsentScope = 'PORTAL_SUMMARY_READ';

export type ConsentEventType = 'GRANTED' | 'WITHDRAWN';

export interface CreatePatientRequest {
  patientPseudonym: string;
  cohortOrigin: CohortOrigin;
}

export interface PatientRecordResponse {
  patientId: string;
  tenantId: string | null;
  patientPseudonym: string;
  cohortOrigin: CohortOrigin;
  provenance: string;
  portalEligible: boolean;
  createdAt: string;
  researchDisclaimer: string;
}

export interface PatientUserLinkResponse {
  linkId: string;
  patientId: string;
  userId: string;
  linkStatus: LinkStatus;
  createdAt: string;
}

export interface AdminPatientUserLinkDetailResponse {
  linkId: string;
  patientId: string;
  patientPseudonym: string;
  cohortOrigin: CohortOrigin;
  userId: string;
  oidcIssuer: string;
  oidcSubject: string;
  displayName: string | null;
  linkStatus: LinkStatus;
  createdAt: string;
  updatedAt: string;
}

export interface RecordPatientConsentRequest {
  eventType: ConsentEventType;
  policyVersion: string;
  userId?: string | null;
}

export interface WithdrawPatientConsentRequest {
  policyVersion?: string | null;
}

export interface PatientConsentEventResponse {
  consentEventId: string;
  tenantId: string;
  patientId: string;
  userId: string;
  consentScope: ConsentScope;
  eventType: ConsentEventType;
  policyVersion: string;
  actorSubject: string;
  requestId: string;
  occurredAt: string;
}

export interface PatientConsentStatusResponse {
  tenantId: string | null;
  patientId: string | null;
  userId: string | null;
  linked: boolean;
  consentScope: ConsentScope;
  effectiveStatus: string;
  latestPolicyVersion: string | null;
  lastUpdatedAt: string | null;
  history: readonly PatientConsentEventResponse[];
  nonClinicalDisclaimer: string;
}

export interface PatientRunSummaryResponse {
  runId: string;
  jobStatus: JobStatus;
  operatingRegime: OperatingRegime;
  calibrationStatus: CalibrationStatus;
  syncContractUsed: SyncContract;
  abstainPct: number | null;
  eventRatePerValidHour: number | null;
  createdAt: string;
  completedAt: string | null;
  nonClinicalNotice: string;
}

export interface PatientSessionSummaryResponse {
  sessionId: string;
  lifecycleStatus: SessionLifecycleStatus;
  syncContract: SyncContract;
  durationSeconds: number;
  ingestedAt: string;
  finalizedAt: string | null;
  runs: readonly PatientRunSummaryResponse[];
  nonClinicalNotice: string;
}

export interface PatientPortalSummaryResponse {
  tenantId: string;
  patientId: string;
  patientPseudonym: string;
  consentScope: ConsentScope;
  consentPolicyVersion: string;
  consentGrantedAt: string;
  sessionCount: number;
  sessions: readonly PatientSessionSummaryResponse[];
  nonClinicalDisclaimer: string;
  prototypeNotice: string;
}
