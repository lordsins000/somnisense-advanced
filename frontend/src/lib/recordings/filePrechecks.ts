import type { StreamKind } from '@/types/api';
import { formatByteSize, MAX_AUDIO_BYTES, MAX_TEXT_ASSET_BYTES } from './validation';

export interface FilePreflightResult {
  valid: boolean;
  errors: string[];
  warnings: string[];
}

const STREAM_ACCEPT_EXTENSION: Record<StreamKind, string> = {
  RAW_AUDIO_WAV: '.wav',
  SPO2_1HZ_CSV: '.csv',
  HR_1HZ_CSV: '.csv',
  ANNOTATIONS_JSON: '.json',
};

const MULTIPART_BOUNDARY_HEADROOM = 4096;

async function readSliceBytes(slice: Blob): Promise<Uint8Array> {
  if (typeof slice.arrayBuffer === 'function') {
    const buffer = await slice.arrayBuffer();
    return new Uint8Array(buffer);
  }
  return new Promise<Uint8Array>((resolve, reject) => {
    const reader = new FileReader();
    reader.onload = () => {
      if (reader.result instanceof ArrayBuffer) {
        resolve(new Uint8Array(reader.result));
      } else {
        reject(new Error('Unable to read file slice bytes.'));
      }
    };
    reader.onerror = () => reject(new Error('Unable to read file slice bytes.'));
    reader.readAsArrayBuffer(slice);
  });
}

function readAscii(bytes: Uint8Array, offset: number, length: number): string {
  let out = '';
  for (let i = 0; i < length && offset + i < bytes.length; i += 1) {
    out += String.fromCharCode(bytes[offset + i]);
  }
  return out;
}

function readUint16LE(bytes: Uint8Array, offset: number): number {
  return bytes[offset] | (bytes[offset + 1] << 8);
}

function readUint32LE(bytes: Uint8Array, offset: number): number {
  return (
    (bytes[offset] |
      (bytes[offset + 1] << 8) |
      (bytes[offset + 2] << 16) |
      (bytes[offset + 3] << 24)) >>>
    0
  );
}

export async function preflightValidateStreamFile(
  kind: StreamKind,
  file: File,
): Promise<FilePreflightResult> {
  const errors: string[] = [];
  const warnings: string[] = [];

  if (file.size <= 0) {
    errors.push('Selected file is empty (0 bytes). Backend rejects empty streams.');
    return { valid: false, errors, warnings };
  }

  const maxBytes = kind === 'RAW_AUDIO_WAV' ? MAX_AUDIO_BYTES : MAX_TEXT_ASSET_BYTES;
  if (file.size > maxBytes) {
    errors.push(
      `File size (${formatByteSize(file.size)}) exceeds backend limit (${formatByteSize(maxBytes)}).`,
    );
    return { valid: false, errors, warnings };
  }

  if (file.size > maxBytes - MULTIPART_BOUNDARY_HEADROOM) {
    warnings.push(
      'File size is within 4 KiB of the maximum multipart upload request limit; boundary framing may trigger HTTP 413.',
    );
  }

  const expectedExt = STREAM_ACCEPT_EXTENSION[kind];
  if (!file.name.toLowerCase().endsWith(expectedExt)) {
    warnings.push(`Expected a ${expectedExt} file for ${kind}; Spring Boot inspects file content authoritatively.`);
  }

  if (kind === 'RAW_AUDIO_WAV') {
    if (file.size < 44) {
      errors.push('Pre-flight format check: WAV file is shorter than the 44-byte RIFF header.');
      return { valid: false, errors, warnings };
    }
    const header = await readSliceBytes(file.slice(0, 44));
    const riffTag = readAscii(header, 0, 4);
    const waveTag = readAscii(header, 8, 4);
    if (riffTag !== 'RIFF' || waveTag !== 'WAVE') {
      errors.push('Pre-flight format check: expected RIFF/WAVE signature in WAV header.');
      return { valid: false, errors, warnings };
    }

    // Advisory check only when fmt chunk starts directly at byte 12 (JUNK/LIST headers may precede fmt)
    if (header.length >= 36 && readAscii(header, 12, 4) === 'fmt ') {
      const audioFormat = readUint16LE(header, 20);
      const channels = readUint16LE(header, 22);
      const sampleRateHz = readUint32LE(header, 24);
      const bitsPerSample = readUint16LE(header, 34);
      if (audioFormat !== 1 || bitsPerSample !== 16 || channels < 1 || channels > 2) {
        warnings.push('WAV fmt header does not appear to be PCM16 (1-2 channels); backend validation may reject it.');
      }
      if (sampleRateHz < 4000 || sampleRateHz > 48000) {
        warnings.push(`Detected ${sampleRateHz} Hz sample rate; backend requires [4000, 48000] Hz.`);
      }
    }
    return { valid: true, errors, warnings };
  }

  if (kind === 'SPO2_1HZ_CSV' || kind === 'HR_1HZ_CSV') {
    const slice = await readSliceBytes(file.slice(0, 4096));
    if (slice.includes(0)) {
      errors.push('Pre-flight format check: CSV file contains NUL bytes and does not look like text.');
      return { valid: false, errors, warnings };
    }

    let safeEnd = slice.length;
    if (file.size > 4096) {
      const lastNewline = slice.lastIndexOf(10);
      if (lastNewline > 0) {
        safeEnd = lastNewline;
      }
    }

    let decoded: string;
    try {
      decoded = new TextDecoder('utf-8', { fatal: true }).decode(slice.subarray(0, safeEnd));
    } catch {
      errors.push('Pre-flight format check: CSV prefix is not valid UTF-8 text.');
      return { valid: false, errors, warnings };
    }

    const firstLine = decoded
      .split(/\r?\n/)
      .map((line) => line.trim())
      .find((line) => line.length > 0);
    if (!firstLine) {
      errors.push('Pre-flight format check: CSV header row is empty.');
      return { valid: false, errors, warnings };
    }

    const columns = firstLine.split(',').map((col) => col.trim());
    if (columns.length < 2) {
      errors.push(
        'Pre-flight format check: CSV header must include at least timestamp and measurement columns.',
      );
      return { valid: false, errors, warnings };
    }

    if (kind === 'SPO2_1HZ_CSV' && /^[+-]?\d+(\.\d+)?$/.test(columns[0])) {
      warnings.push(
        'First CSV column header looks numeric; session finalization requires a non-numeric header row.',
      );
    }

    return { valid: true, errors, warnings };
  }

  // ANNOTATIONS_JSON
  const jsonSlice = await readSliceBytes(file.slice(0, 4096));
  if (jsonSlice.includes(0)) {
    errors.push('Pre-flight format check: JSON file contains invalid binary NUL bytes.');
    return { valid: false, errors, warnings };
  }
  // Drop incomplete trailing UTF-8 sequence when sliced mid-file
  let jsonEnd = jsonSlice.length;
  if (file.size > 4096) {
    let tail = jsonEnd - 1;
    while (tail >= 0 && (jsonSlice[tail] & 0xc0) === 0x80) {
      tail -= 1;
    }
    if (tail >= 0 && (jsonSlice[tail] & 0x80) !== 0) {
      jsonEnd = tail;
    }
  }
  let textPrefix: string;
  try {
    textPrefix = new TextDecoder('utf-8', { fatal: true })
      .decode(jsonSlice.subarray(0, jsonEnd))
      .replace(/^\uFEFF/, '')
      .trimStart();
  } catch {
    errors.push('Pre-flight format check: JSON prefix is not valid UTF-8 text.');
    return { valid: false, errors, warnings };
  }
  if (!textPrefix.startsWith('{') && !textPrefix.startsWith('[')) {
    errors.push('Pre-flight format check: JSON stream must begin with "{" or "[".');
    return { valid: false, errors, warnings };
  }

  return { valid: true, errors, warnings };
}
