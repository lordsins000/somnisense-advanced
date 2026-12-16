import type {
  CohortOrigin,
  PredictedEventResponse,
  PredictionRunResponse,
  SessionResponse,
  TimelineSliceResponse,
} from '@/types/api';

export const MIN_ZOOM_SPAN_S = 10;
export const FULL_RES_WINDOW_THRESHOLD_S = 600;
export const MAX_SVG_POINTS_BEFORE_BUCKET = 720;
export const MAX_SVG_BUCKETS = 360;
export const DEFAULT_EVENT_JUMP_SPAN_S = 120;

export interface QuantizedTimelineWindow {
  startS: number;
  endS: number;
  downsampleFactor: number;
}

export interface TimelineCohortCaveat {
  cohortOrigin: CohortOrigin;
  headline: string;
  details: readonly string[];
  requiresSyncRestriction: boolean;
}

export interface TimelineSyncEvaluation {
  isSyncVerified: boolean;
  reason: string;
  unalignedTracksNotice: string | null;
  cohortCaveat: TimelineCohortCaveat | null;
  hasAudioAsset: boolean;
  hasSpo2Asset: boolean;
  hasHrAsset: boolean;
  hasAnnotationsAsset: boolean;
}

export interface TimelinePoint2D {
  tRelS: number;
  value: number;
}

export interface TimelineIntervalSpan {
  startS: number;
  endS: number;
}

export interface TimelineSamplePoint {
  tRelS: number;
  spo2: number | null;
  prob: number | null;
  abstained: boolean;
  gatePhys: number | null;
  gateAudio: number | null;
  physEffective: boolean;
  audioEffective: boolean;
}

export interface NormalizedTimelineSlice {
  nPoints: number;
  startS: number;
  endS: number;
  downsampleFactor: number;
  samples: readonly TimelineSamplePoint[];
  spo2Segments: readonly (readonly TimelinePoint2D[])[];
  probSegments: readonly (readonly TimelinePoint2D[])[];
  gatePhysSegments: readonly (readonly TimelinePoint2D[])[];
  gateAudioSegments: readonly (readonly TimelinePoint2D[])[];
  abstainIntervals: readonly TimelineIntervalSpan[];
  audioActiveIntervals: readonly TimelineIntervalSpan[];
  physActiveIntervals: readonly TimelineIntervalSpan[];
  spo2MissingIntervals: readonly TimelineIntervalSpan[];
  validSpo2Count: number;
  validProbCount: number;
  abstainedCount: number;
  minSpo2: number | null;
  maxSpo2: number | null;
  observedMaxGate: number;
}

export function computeDownsampleFactor(startS: number, endS: number): number {
  if (!Number.isFinite(startS) || !Number.isFinite(endS)) {
    return 1;
  }
  const span = Math.max(1, endS - startS);
  const raw = Math.ceil(span / FULL_RES_WINDOW_THRESHOLD_S);
  return Math.min(60, Math.max(1, raw));
}

export function quantizeTimelineWindow(
  rawStartS: number,
  rawEndS: number,
  maxDurationS: number,
): QuantizedTimelineWindow {
  const safeMax = Number.isFinite(maxDurationS) && maxDurationS > 0 ? maxDurationS : 1;
  const effectiveMinSpan = Math.min(MIN_ZOOM_SPAN_S, safeMax);

  let start = Number.isFinite(rawStartS) ? Math.max(0, Math.floor(rawStartS)) : 0;
  let end = Number.isFinite(rawEndS) ? Math.min(safeMax, Math.ceil(rawEndS)) : safeMax;

  if (end - start < effectiveMinSpan) {
    const center = (start + end) / 2;
    start = Math.max(0, Math.floor(center - effectiveMinSpan / 2));
    end = Math.min(safeMax, Math.ceil(start + effectiveMinSpan));
    if (end - start < effectiveMinSpan) {
      start = Math.max(0, Math.floor(safeMax - effectiveMinSpan));
      end = safeMax;
    }
  }

  const targetSpan = Math.max(effectiveMinSpan, end - start);
  let df = computeDownsampleFactor(start, end);
  if (df > 1) {
    start = Math.floor(start / df) * df;
    end = Math.min(safeMax, start + targetSpan);
    if (end - start < targetSpan) {
      start = Math.max(0, Math.floor((safeMax - targetSpan) / df) * df);
      end = safeMax;
    }
    df = computeDownsampleFactor(start, end);
  }

  if (end <= start) {
    end = Math.min(safeMax, start + 1);
  }

  return {
    startS: Math.max(0, start),
    endS: end,
    downsampleFactor: df,
  };
}

export function computeEventJumpWindow(
  event: Pick<PredictedEventResponse, 'onsetRelS' | 'offsetRelS'>,
  maxDurationS: number,
): QuantizedTimelineWindow {
  const safeMax = Number.isFinite(maxDurationS) && maxDurationS > 0 ? maxDurationS : 600;
  const evSpan = Math.max(1, event.offsetRelS - event.onsetRelS);
  const targetSpan = Math.min(
    safeMax,
    Math.max(DEFAULT_EVENT_JUMP_SPAN_S, Math.ceil(evSpan * 2)),
  );
  const mid = (event.onsetRelS + event.offsetRelS) / 2;
  let start = Math.max(0, Math.floor(mid - targetSpan / 2));
  const end = Math.min(safeMax, Math.ceil(start + targetSpan));
  if (end - start < targetSpan) {
    start = Math.max(0, Math.floor(end - targetSpan));
  }
  return quantizeTimelineWindow(start, end, safeMax);
}

export function getCohortCaveat(cohortOrigin: CohortOrigin): TimelineCohortCaveat {
  switch (cohortOrigin) {
    case 'SCIENCEDB_19070':
      return {
        cohortOrigin,
        headline: 'ScienceDB 19070 V5 Synchronization Restriction (LABEL_INDEPENDENT_ONLY)',
        details: [
          '0/50 nights have sub-second verified audio-to-PSG synchronization; audio tracks must never be plotted as sub-second synchronized with SpO2/PSG.',
          'Prior SOMNISENSE Basic Model C exposure exists on 1 Hz SpO2/HR channels.',
          'Dataset governance retains conservative CC BY-NC-ND 4.0 non-commercial, no-derivatives constraints.',
        ],
        requiresSyncRestriction: true,
      };
    case 'APSAA_V2':
      return {
        cohortOrigin,
        headline: 'APSAA v2.0 Research Cohort Caveats',
        details: [
          'Trained on obstructive apnea and hypopnea labels only (CSA and Mixed Apnea were masked/ignored during training).',
          'Enrolled ADV_APSAA_* subjects execute strictly on their single held-out outer CV fold; external IDs execute 4-fold mean.',
          'Sub-second alignment assumes verified affine parameters (syncSlope / syncInterceptS) matching retrospective calibration.',
        ],
        requiresSyncRestriction: false,
      };
    case 'MESA':
      return {
        cohortOrigin,
        headline: 'MESA Cohort Transfer Caveats',
        details: [
          'Source MESA cohort contains 32 Hz vibration snore channels rather than broadband microphone audio; authentic sessions are physiological-only.',
          'Type-II unattended home PSG scoring includes hypopnea desaturation rule variants (3% vs 4%).',
        ],
        requiresSyncRestriction: false,
      };
    case 'UCDDB':
      return {
        cohortOrigin,
        headline: 'UCDDB Exploratory Cohort Caveats',
        details: [
          'Tiny N=25 exploratory cohort containing 8 Hz sound telemetry (no broadband microphone audio) and high CSA/MSA prevalence (~41.4%).',
          'Legacy thermistor/hypopnea scoring conventions differ from APSAA obstructive training targets.',
        ],
        requiresSyncRestriction: false,
      };
    case 'OSASUD':
      return {
        cohortOrigin,
        headline: 'OSASUD Stroke-Unit Inpatient Caveats',
        details: [
          'Small N=30 acute stroke-unit inpatient cohort with elevated central/Cheyne-Stokes respiratory prevalence; not generalizable to screening.',
          'Class-III PSG lacks EEG arousals and contains 10 Hz pressure transducer snore rather than broadband audio.',
        ],
        requiresSyncRestriction: false,
      };
    case 'SYNTHETIC_SIM':
      return {
        cohortOrigin,
        headline: 'SYNTHETIC FIXTURE — NON-CLINICAL TEST DATA',
        details: [
          'Synthetic simulator signal fixtures validate pipeline orchestration, calibration plumbing, and abstention only.',
          'Predicted events and probability curves on synthetic streams carry zero diagnostic or physiological benchmark meaning.',
        ],
        requiresSyncRestriction: false,
      };
  }
}

export function evaluateTimelineSynchronization(
  session: SessionResponse | undefined | null,
  run: PredictionRunResponse | undefined | null,
): TimelineSyncEvaluation {
  const streams = session?.streams ?? [];
  const hasAudioAsset = streams.some((s) => s.streamKind === 'RAW_AUDIO_WAV');
  const hasSpo2Asset = streams.some((s) => s.streamKind === 'SPO2_1HZ_CSV');
  const hasHrAsset = streams.some((s) => s.streamKind === 'HR_1HZ_CSV');
  const hasAnnotationsAsset = streams.some((s) => s.streamKind === 'ANNOTATIONS_JSON');

  if (!session || !run) {
    return {
      isSyncVerified: false,
      reason: 'Synchronized timeline requires both loaded recording metadata and a completed prediction run.',
      unalignedTracksNotice: 'Audio, SpO2, and probability tracks cannot be aligned until run and session metadata load.',
      cohortCaveat: session ? getCohortCaveat(session.cohortOrigin) : null,
      hasAudioAsset,
      hasSpo2Asset,
      hasHrAsset,
      hasAnnotationsAsset,
    };
  }

  const cohortCaveat = getCohortCaveat(session.cohortOrigin);
  if (session.cohortOrigin === 'SCIENCEDB_19070') {
    return {
      isSyncVerified: false,
      reason:
        'ScienceDB 19070 V5 lacks verified sub-second audio-to-PSG synchronization (0/50 nights aligned); cross-modal tracks are blocked from shared synchronized display.',
      unalignedTracksNotice:
        'Audio-branch activity, raw recorder WAVs, and physiological SpO2 signals from SCIENCEDB_19070 cannot be compared temporally on a shared sub-second axis.',
      cohortCaveat,
      hasAudioAsset,
      hasSpo2Asset,
      hasHrAsset,
      hasAnnotationsAsset,
    };
  }

  const contractVerified =
    session.syncContract === 'CONTRACT_A_RETROSPECTIVE' &&
    run.syncContractUsed === 'CONTRACT_A_RETROSPECTIVE';

  if (!contractVerified) {
    return {
      isSyncVerified: false,
      reason: `Synchronization unverified: session contract is ${session.syncContract} and run contract is ${run.syncContractUsed}; CONTRACT_A_RETROSPECTIVE is required.`,
      unalignedTracksNotice:
        'SpO2, audio modality gate, and model probability traces are withheld because cross-modal timebase synchronization is not verified.',
      cohortCaveat,
      hasAudioAsset,
      hasSpo2Asset,
      hasHrAsset,
      hasAnnotationsAsset,
    };
  }

  const slope =
    typeof session.syncSlope === 'number' && Number.isFinite(session.syncSlope)
      ? session.syncSlope
      : 1.0;
  const intercept =
    typeof session.syncInterceptS === 'number' && Number.isFinite(session.syncInterceptS)
      ? session.syncInterceptS
      : 0.0;
  return {
    isSyncVerified: true,
    reason: `Verified CONTRACT_A_RETROSPECTIVE affine alignment (slope=${slope.toFixed(4)}, intercept=${intercept.toFixed(2)} s).`,
    unalignedTracksNotice: null,
    cohortCaveat,
    hasAudioAsset,
    hasSpo2Asset,
    hasHrAsset,
    hasAnnotationsAsset,
  };
}

function pushContiguousMaskIntervals(
  times: readonly number[],
  flags: readonly boolean[],
  stepS: number,
): TimelineIntervalSpan[] {
  const result: TimelineIntervalSpan[] = [];
  let activeStart: number | null = null;
  let prevTime: number | null = null;

  for (let i = 0; i < times.length; i += 1) {
    const t = times[i];
    const flag = Boolean(flags[i]);
    const hasGap = prevTime !== null && t - prevTime > stepS * 1.5;

    if (flag) {
      if (activeStart === null) {
        activeStart = t;
      } else if (hasGap && prevTime !== null) {
        result.push({ startS: activeStart, endS: prevTime + stepS });
        activeStart = t;
      }
    } else if (activeStart !== null && prevTime !== null) {
      result.push({ startS: activeStart, endS: prevTime + stepS });
      activeStart = null;
    }

    prevTime = t;
  }

  if (activeStart !== null && prevTime !== null) {
    result.push({ startS: activeStart, endS: prevTime + stepS });
  }
  return result;
}

function splitNumericSegments(
  times: readonly number[],
  values: readonly (number | null)[],
  stepS: number,
  extraBreakMask?: readonly boolean[],
): TimelinePoint2D[][] {
  const segments: TimelinePoint2D[][] = [];
  let current: TimelinePoint2D[] = [];
  let prevTime: number | null = null;

  for (let i = 0; i < times.length; i += 1) {
    const t = times[i];
    const val = values[i];
    const blocked = extraBreakMask ? Boolean(extraBreakMask[i]) : false;
    const isGap = prevTime !== null && t - prevTime > stepS * 1.5;

    if (blocked || val === null || !Number.isFinite(val)) {
      if (current.length > 0) {
        segments.push(current);
        current = [];
      }
      prevTime = t;
      continue;
    }

    if (isGap && current.length > 0) {
      segments.push(current);
      current = [];
    }

    current.push({ tRelS: t, value: val });
    prevTime = t;
  }

  if (current.length > 0) {
    segments.push(current);
  }
  return segments;
}

function minMaxBucketSegment(
  segment: readonly TimelinePoint2D[],
  maxBuckets: number,
): TimelinePoint2D[] {
  if (segment.length <= maxBuckets * 2) {
    return [...segment];
  }
  const bucketSize = segment.length / maxBuckets;
  const out: TimelinePoint2D[] = [];

  for (let b = 0; b < maxBuckets; b += 1) {
    const lo = Math.floor(b * bucketSize);
    const hi =
      b === maxBuckets - 1
        ? segment.length
        : Math.min(segment.length, Math.floor((b + 1) * bucketSize));
    if (lo >= hi) {
      continue;
    }
    let minPt = segment[lo];
    let maxPt = segment[lo];
    for (let i = lo + 1; i < hi; i += 1) {
      const pt = segment[i];
      if (pt.value < minPt.value) minPt = pt;
      if (pt.value > maxPt.value) maxPt = pt;
    }
    if (minPt === maxPt) {
      out.push(minPt);
    } else if (minPt.tRelS <= maxPt.tRelS) {
      out.push(minPt, maxPt);
    } else {
      out.push(maxPt, minPt);
    }
  }
  return out;
}

function bucketSegments(
  segments: readonly (readonly TimelinePoint2D[])[],
  totalPointCount: number,
): TimelinePoint2D[][] {
  if (totalPointCount <= MAX_SVG_POINTS_BEFORE_BUCKET) {
    return segments.map((seg) => [...seg]);
  }
  return segments.map((seg) => {
    const proportion = Math.max(8, Math.round((seg.length / totalPointCount) * MAX_SVG_BUCKETS));
    return minMaxBucketSegment(seg, proportion);
  });
}

export function normalizeTimelineSlice(slice: TimelineSliceResponse): NormalizedTimelineSlice {
  const len = Math.min(
    slice.tRelS.length,
    slice.spo21hz.length,
    slice.prob1hz.length,
    slice.abstainMask.length,
    slice.gatePhys.length,
    slice.gateAudio.length,
    slice.physMaskEffective.length,
    slice.audioMaskEffective.length,
  );
  const stepS = Math.max(1, Math.round(slice.downsampleFactor || 1));

  const times: number[] = [];
  const spo2Vals: (number | null)[] = [];
  const probVals: (number | null)[] = [];
  const abstFlags: boolean[] = [];
  const gatePhysVals: (number | null)[] = [];
  const gateAudioVals: (number | null)[] = [];
  const physEffFlags: boolean[] = [];
  const audEffFlags: boolean[] = [];
  const spo2MissingFlags: boolean[] = [];
  const samples: TimelineSamplePoint[] = [];

  let validSpo2Count = 0;
  let validProbCount = 0;
  let abstainedCount = 0;
  let minSpo2: number | null = null;
  let maxSpo2: number | null = null;
  let observedMaxGate = 2.0;

  for (let i = 0; i < len; i += 1) {
    const rawT = slice.tRelS[i];
    if (typeof rawT !== 'number' || !Number.isFinite(rawT)) {
      continue;
    }
    const rawSpo2 = slice.spo21hz[i];
    const spo2 = typeof rawSpo2 === 'number' && Number.isFinite(rawSpo2) ? rawSpo2 : null;
    const abstained = Boolean(slice.abstainMask[i]);
    const rawProb = slice.prob1hz[i];
    const prob =
      !abstained && typeof rawProb === 'number' && Number.isFinite(rawProb) ? rawProb : null;
    const rawGp = slice.gatePhys[i];
    const gp = typeof rawGp === 'number' && Number.isFinite(rawGp) ? rawGp : null;
    const rawGa = slice.gateAudio[i];
    const ga = typeof rawGa === 'number' && Number.isFinite(rawGa) ? rawGa : null;
    const physEff = Boolean(slice.physMaskEffective[i]);
    const audEff = Boolean(slice.audioMaskEffective[i]);

    if (spo2 !== null) {
      validSpo2Count += 1;
      if (minSpo2 === null || spo2 < minSpo2) minSpo2 = spo2;
      if (maxSpo2 === null || spo2 > maxSpo2) maxSpo2 = spo2;
    }
    if (prob !== null) {
      validProbCount += 1;
    }
    if (abstained) {
      abstainedCount += 1;
    }
    if (gp !== null && gp > observedMaxGate) observedMaxGate = gp;
    if (ga !== null && ga > observedMaxGate) observedMaxGate = ga;

    times.push(rawT);
    spo2Vals.push(spo2);
    probVals.push(prob);
    abstFlags.push(abstained);
    gatePhysVals.push(gp);
    gateAudioVals.push(ga);
    physEffFlags.push(physEff);
    audEffFlags.push(audEff);
    spo2MissingFlags.push(spo2 === null);
    samples.push({
      tRelS: rawT,
      spo2,
      prob,
      abstained,
      gatePhys: gp,
      gateAudio: ga,
      physEffective: physEff,
      audioEffective: audEff,
    });
  }

  const rawSpo2Segs = splitNumericSegments(times, spo2Vals, stepS);
  const rawProbSegs = splitNumericSegments(times, probVals, stepS, abstFlags);
  const rawGpSegs = splitNumericSegments(times, gatePhysVals, stepS);
  const rawGaSegs = splitNumericSegments(times, gateAudioVals, stepS);

  const safeStartS =
    typeof slice.startS === 'number' && Number.isFinite(slice.startS) && slice.startS >= 0
      ? slice.startS
      : (times[0] ?? 0);
  const safeEndS =
    typeof slice.endS === 'number' && Number.isFinite(slice.endS) && slice.endS > safeStartS
      ? slice.endS
      : Math.max(safeStartS + stepS, (times[times.length - 1] ?? safeStartS) + stepS);

  return {
    nPoints: times.length,
    startS: safeStartS,
    endS: safeEndS,
    downsampleFactor: stepS,
    samples,
    spo2Segments: bucketSegments(rawSpo2Segs, times.length),
    probSegments: bucketSegments(rawProbSegs, times.length),
    gatePhysSegments: bucketSegments(rawGpSegs, times.length),
    gateAudioSegments: bucketSegments(rawGaSegs, times.length),
    abstainIntervals: pushContiguousMaskIntervals(times, abstFlags, stepS),
    audioActiveIntervals: pushContiguousMaskIntervals(times, audEffFlags, stepS),
    physActiveIntervals: pushContiguousMaskIntervals(times, physEffFlags, stepS),
    spo2MissingIntervals: pushContiguousMaskIntervals(times, spo2MissingFlags, stepS),
    validSpo2Count,
    validProbCount,
    abstainedCount,
    minSpo2,
    maxSpo2,
    observedMaxGate,
  };
}

export function buildPolylinePath(
  segments: readonly (readonly TimelinePoint2D[])[],
  mapX: (tRelS: number) => number,
  mapY: (value: number) => number,
): string {
  const parts: string[] = [];
  for (const segment of segments) {
    const coords: Array<{ x: number; y: number }> = [];
    for (const pt of segment) {
      const x = mapX(pt.tRelS);
      const y = mapY(pt.value);
      if (Number.isFinite(x) && Number.isFinite(y)) {
        coords.push({ x, y });
      }
    }
    if (coords.length === 0) {
      continue;
    }
    if (coords.length === 1) {
      parts.push(`M${coords[0].x.toFixed(2)},${coords[0].y.toFixed(2)} h0.01`);
      continue;
    }
    for (let i = 0; i < coords.length; i += 1) {
      parts.push(`${i === 0 ? 'M' : 'L'}${coords[i].x.toFixed(2)},${coords[i].y.toFixed(2)}`);
    }
  }
  return parts.join(' ');
}

export function coalesceIntervalsForPlot(
  intervals: readonly TimelineIntervalSpan[],
  startS: number,
  endS: number,
  plotWidthPx: number,
): TimelineIntervalSpan[] {
  const span = Math.max(0.001, endS - startS);
  const minGapS = span / Math.max(1, plotWidthPx);
  const out: TimelineIntervalSpan[] = [];
  for (const iv of intervals) {
    const s = Math.max(startS, iv.startS);
    const e = Math.min(endS, iv.endS);
    if (e <= s) continue;
    const prev = out[out.length - 1];
    if (prev && s - prev.endS <= minGapS) {
      prev.endS = Math.max(prev.endS, e);
    } else {
      out.push({ startS: s, endS: e });
    }
  }
  return out;
}

export function findNearestTimelineSample(
  samples: readonly TimelineSamplePoint[],
  targetTimeS: number,
): TimelineSamplePoint | null {
  if (samples.length === 0 || !Number.isFinite(targetTimeS)) {
    return null;
  }
  let lo = 0;
  let hi = samples.length - 1;
  while (lo < hi) {
    const mid = (lo + hi) >> 1;
    if (samples[mid].tRelS < targetTimeS) {
      lo = mid + 1;
    } else {
      hi = mid;
    }
  }
  if (lo > 0) {
    const prev = samples[lo - 1];
    const curr = samples[lo];
    if (Math.abs(targetTimeS - prev.tRelS) < Math.abs(curr.tRelS - targetTimeS)) {
      return prev;
    }
  }
  return samples[lo];
}

export function formatRelativeTime(seconds: number): string {
  if (!Number.isFinite(seconds) || seconds < 0) {
    return '0.0 s';
  }
  const hrs = Math.floor(seconds / 3600);
  const mins = Math.floor((seconds % 3600) / 60);
  const secs = seconds % 60;
  const hh = String(hrs).padStart(2, '0');
  const mm = String(mins).padStart(2, '0');
  const ss = secs.toFixed(1).padStart(4, '0');
  return hrs > 0 ? `${hh}:${mm}:${ss} (${seconds.toFixed(1)} s)` : `${mm}:${ss} (${seconds.toFixed(1)} s)`;
}
