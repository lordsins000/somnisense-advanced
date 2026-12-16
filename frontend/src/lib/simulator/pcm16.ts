export interface EnvelopeBucket {
  index: number;
  minNorm: number;
  maxNorm: number;
}

export interface DecodedChannelEnvelope {
  channelIndex: number;
  buckets: readonly EnvelopeBucket[];
  peakAbsNorm: number;
  rmsNorm: number;
  clippedSampleCount: number;
}

export interface Pcm16EnvelopeResult {
  valid: boolean;
  error: string | null;
  frameCount: number;
  channelCount: number;
  channels: readonly DecodedChannelEnvelope[];
}

const PCM16_POS_SCALE = 32767;
const PCM16_NEG_SCALE = 32768;
const MAX_PCM16_BYTES = 480_000 * 4;
const MAX_ENVELOPE_BUCKETS = 2048;

function decodeBase64ToBytes(base64: string): Uint8Array | null {
  if (typeof base64 !== 'string') {
    return null;
  }
  const trimmed = base64.trim();
  if (trimmed.length === 0) {
    return new Uint8Array(0);
  }
  try {
    const binary = globalThis.atob(trimmed);
    const bytes = new Uint8Array(binary.length);
    for (let i = 0; i < binary.length; i += 1) {
      bytes[i] = binary.charCodeAt(i);
    }
    return bytes;
  } catch {
    return null;
  }
}

function normalizePcm16Sample(sample: number): number {
  if (sample < 0) {
    return sample / PCM16_NEG_SCALE;
  }
  return sample / PCM16_POS_SCALE;
}

export function decodePcm16Envelope(
  pcm16Base64: string,
  channelCount: number,
  targetBuckets = 320,
): Pcm16EnvelopeResult {
  if (channelCount !== 1 && channelCount !== 2) {
    return {
      valid: false,
      error: `Unsupported channel count (${channelCount}); expected mono or stereo PCM16.`,
      frameCount: 0,
      channelCount,
      channels: [],
    };
  }

  const trimmedLength = pcm16Base64.trim().length;
  if (trimmedLength > Math.ceil((MAX_PCM16_BYTES * 4) / 3) + 4) {
    return {
      valid: false,
      error: `Audio window payload exceeds maximum bounded PCM16 limit (${MAX_PCM16_BYTES} bytes).`,
      frameCount: 0,
      channelCount,
      channels: [],
    };
  }

  const bytes = decodeBase64ToBytes(pcm16Base64);
  if (bytes === null) {
    return {
      valid: false,
      error: 'Audio window payload is not valid base64.',
      frameCount: 0,
      channelCount,
      channels: [],
    };
  }

  if (bytes.byteLength === 0) {
    return {
      valid: true,
      error: null,
      frameCount: 0,
      channelCount,
      channels: [],
    };
  }

  const bytesPerFrame = channelCount * 2;
  if (bytes.byteLength % bytesPerFrame !== 0) {
    return {
      valid: false,
      error: `PCM16 payload length (${bytes.byteLength} bytes) is not aligned to ${bytesPerFrame}-byte frames.`,
      frameCount: 0,
      channelCount,
      channels: [],
    };
  }

  const normalizedBuckets = Number.isFinite(targetBuckets)
    ? Math.min(MAX_ENVELOPE_BUCKETS, Math.max(1, Math.floor(targetBuckets)))
    : 320;
  const frameCount = bytes.byteLength / bytesPerFrame;
  const bucketCount = Math.max(1, Math.min(normalizedBuckets, frameCount));
  const view = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);

  const channels: DecodedChannelEnvelope[] = [];

  for (let ch = 0; ch < channelCount; ch += 1) {
    const bucketMin = new Float64Array(bucketCount);
    const bucketMax = new Float64Array(bucketCount);
    bucketMin.fill(1);
    bucketMax.fill(-1);

    let sumSquares = 0;
    let peakAbsNorm = 0;
    let clippedSampleCount = 0;

    for (let frame = 0; frame < frameCount; frame += 1) {
      const byteOffset = (frame * channelCount + ch) * 2;
      const rawSample = view.getInt16(byteOffset, true);
      if (rawSample === PCM16_POS_SCALE || rawSample === -PCM16_NEG_SCALE) {
        clippedSampleCount += 1;
      }

      const norm = normalizePcm16Sample(rawSample);
      const absNorm = Math.abs(norm);
      if (absNorm > peakAbsNorm) {
        peakAbsNorm = absNorm;
      }
      sumSquares += norm * norm;

      const bucketIdx = Math.min(
        bucketCount - 1,
        Math.floor((frame * bucketCount) / frameCount),
      );
      if (norm < bucketMin[bucketIdx]) {
        bucketMin[bucketIdx] = norm;
      }
      if (norm > bucketMax[bucketIdx]) {
        bucketMax[bucketIdx] = norm;
      }
    }

    const buckets: EnvelopeBucket[] = Array.from({ length: bucketCount }, (_, b) => {
      const minNorm = bucketMin[b] > bucketMax[b] ? 0 : bucketMin[b];
      const maxNorm = bucketMin[b] > bucketMax[b] ? 0 : bucketMax[b];
      return { index: b, minNorm, maxNorm };
    });

    channels.push({
      channelIndex: ch,
      buckets,
      peakAbsNorm,
      rmsNorm: Math.sqrt(sumSquares / frameCount),
      clippedSampleCount,
    });
  }

  return {
    valid: true,
    error: null,
    frameCount,
    channelCount,
    channels,
  };
}

export function buildEnvelopeSvgPath(
  buckets: readonly EnvelopeBucket[],
  width: number,
  height: number,
): string {
  if (buckets.length === 0 || width <= 0 || height <= 0) {
    return '';
  }

  const midY = height / 2;
  const halfH = Math.max(1, height / 2 - 4);
  const count = buckets.length;

  const upperCommands: string[] = [];
  const lowerCommands: string[] = [];

  for (let i = 0; i < count; i += 1) {
    const x = count === 1 ? width / 2 : (i / (count - 1)) * width;
    const minVal = Math.max(-1, Math.min(1, buckets[i].minNorm));
    const maxVal = Math.max(-1, Math.min(1, buckets[i].maxNorm));
    const yTop = midY - maxVal * halfH;
    const yBottom = midY - minVal * halfH;

    if (i === 0) {
      upperCommands.push(`M ${x.toFixed(2)} ${yTop.toFixed(2)}`);
    } else {
      upperCommands.push(`L ${x.toFixed(2)} ${yTop.toFixed(2)}`);
    }
    lowerCommands.unshift(`L ${x.toFixed(2)} ${yBottom.toFixed(2)}`);
  }

  if (count === 1) {
    const xLeft = Math.max(0, width / 2 - 2);
    const xRight = Math.min(width, width / 2 + 2);
    const minVal = Math.max(-1, Math.min(1, buckets[0].minNorm));
    const maxVal = Math.max(-1, Math.min(1, buckets[0].maxNorm));
    const yTop = midY - maxVal * halfH;
    const yBottom = midY - minVal * halfH;
    return `M ${xLeft.toFixed(2)} ${yTop.toFixed(2)} L ${xRight.toFixed(2)} ${yTop.toFixed(2)} L ${xRight.toFixed(2)} ${yBottom.toFixed(2)} L ${xLeft.toFixed(2)} ${yBottom.toFixed(2)} Z`;
  }

  return `${upperCommands.join(' ')} ${lowerCommands.join(' ')} Z`;
}
