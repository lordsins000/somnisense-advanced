import type { CsvMetaPublicDto, Spo2RowPublicDto } from '@/types/api';

export interface Spo2SamplePoint {
  timestampS: number;
  spo2: number;
}

export interface Spo2WindowAnalysis {
  segments: readonly (readonly Spo2SamplePoint[])[];
  missingTimestampsS: readonly number[];
  validCount: number;
  missingCount: number;
  minSpo2: number | null;
  maxSpo2: number | null;
}

export interface ResolvedCsvHeaders {
  timestampLabel: string;
  spo2Label: string;
  extraLabels: readonly string[];
}

export function resolveCsvHeaders(
  csvMeta: CsvMetaPublicDto | null | undefined,
  rows: readonly Spo2RowPublicDto[],
): ResolvedCsvHeaders {
  const columnNames = csvMeta?.columnNames ?? [];
  const maxExtraLength = rows.reduce((acc, row) => Math.max(acc, row.extraValues.length), 0);
  const metaExtraCount = Math.max(0, columnNames.length - 2);
  const extraCount = Math.max(maxExtraLength, metaExtraCount);

  const timestampLabel = columnNames[0]?.trim() || 'timestamp_s';
  const spo2Label = columnNames[1]?.trim() || 'spo2';
  const extraLabels: string[] = [];

  for (let i = 0; i < extraCount; i += 1) {
    const colName = columnNames[2 + i]?.trim();
    extraLabels.push(colName && colName.length > 0 ? colName : `Extra #${i + 1}`);
  }

  return {
    timestampLabel,
    spo2Label,
    extraLabels,
  };
}

export function analyzeSpo2Window(rows: readonly Spo2RowPublicDto[]): Spo2WindowAnalysis {
  const segments: Spo2SamplePoint[][] = [];
  const missingTimestampsS: number[] = [];
  let currentSegment: Spo2SamplePoint[] = [];
  let validCount = 0;
  let minSpo2: number | null = null;
  let maxSpo2: number | null = null;

  for (const row of rows) {
    if (row.spo2 === null || !Number.isFinite(row.spo2)) {
      missingTimestampsS.push(row.timestampS);
      if (currentSegment.length > 0) {
        segments.push(currentSegment);
        currentSegment = [];
      }
      continue;
    }

    validCount += 1;
    if (minSpo2 === null || row.spo2 < minSpo2) {
      minSpo2 = row.spo2;
    }
    if (maxSpo2 === null || row.spo2 > maxSpo2) {
      maxSpo2 = row.spo2;
    }
    currentSegment.push({
      timestampS: row.timestampS,
      spo2: row.spo2,
    });
  }

  if (currentSegment.length > 0) {
    segments.push(currentSegment);
  }

  return {
    segments,
    missingTimestampsS,
    validCount,
    missingCount: missingTimestampsS.length,
    minSpo2,
    maxSpo2,
  };
}
