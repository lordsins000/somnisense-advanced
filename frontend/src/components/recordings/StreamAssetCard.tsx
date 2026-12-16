import { useRef, useState, type ChangeEvent } from 'react';
import {
  AlertTriangle,
  CheckCircle2,
  FileAudio,
  FileSpreadsheet,
  FileText,
  Upload,
  XCircle,
} from 'lucide-react';
import type { StreamAssetResponse, StreamKind } from '@/types/api';
import { useUploadStreamMutation } from '@/hooks';
import { ApiClientError } from '@/lib/api';
import {
  formatByteSize,
  MAX_AUDIO_BYTES,
  MAX_TEXT_ASSET_BYTES,
  preflightValidateStreamFile,
  type FilePreflightResult,
} from '@/lib/recordings';
import {
  Badge,
  Button,
  Card,
  CardContent,
  CardDescription,
  CardHeader,
  CardTitle,
  ErrorState,
  Separator,
} from '@/components/ui';

export interface StreamAssetCardProps {
  sessionId: string;
  streamKind: StreamKind;
  asset: StreamAssetResponse | undefined;
  canModify: boolean;
  isFinalized: boolean;
}

interface StreamMeta {
  title: string;
  description: string;
  accept: string;
  requiredForFinalize: boolean;
  icon: typeof FileAudio;
}

const STREAM_META: Record<StreamKind, StreamMeta> = {
  RAW_AUDIO_WAV: {
    title: 'Raw Audio Stream (WAV)',
    description: 'PCM16 WAV (1-2 channels, 4,000–48,000 Hz, max 2 GiB).',
    accept: '.wav,audio/wav',
    requiredForFinalize: true,
    icon: FileAudio,
  },
  SPO2_1HZ_CSV: {
    title: 'SpO2 Physiological Time Series (1 Hz CSV)',
    description: 'UTF-8 CSV with non-numeric header row and monotonic timestamps (max 512 MiB).',
    accept: '.csv,text/csv',
    requiredForFinalize: true,
    icon: FileSpreadsheet,
  },
  HR_1HZ_CSV: {
    title: 'Heart Rate Time Series (1 Hz CSV)',
    description: 'Optional UTF-8 CSV physiological stream (max 512 MiB).',
    accept: '.csv,text/csv',
    requiredForFinalize: false,
    icon: FileSpreadsheet,
  },
  ANNOTATIONS_JSON: {
    title: 'Annotations Metadata (JSON)',
    description: 'Optional JSON annotations document (max 512 MiB).',
    accept: '.json,application/json',
    requiredForFinalize: false,
    icon: FileText,
  },
};

function createPreflightSequence() {
  let seq = 0;
  return {
    next(): number {
      seq += 1;
      return seq;
    },
    isCurrent(candidate: number): boolean {
      return seq === candidate;
    },
  };
}

export function StreamAssetCard({
  sessionId,
  streamKind,
  asset,
  canModify,
  isFinalized,
}: StreamAssetCardProps) {
  const meta = STREAM_META[streamKind];
  const Icon = meta.icon;
  const maxBytes = streamKind === 'RAW_AUDIO_WAV' ? MAX_AUDIO_BYTES : MAX_TEXT_ASSET_BYTES;

  const inputRef = useRef<HTMLInputElement | null>(null);
  const uploadMutation = useUploadStreamMutation();
  const [preflightSeq] = useState(createPreflightSequence);
  const [selectedFile, setSelectedFile] = useState<File | null>(null);
  const [preflight, setPreflight] = useState<FilePreflightResult | null>(null);
  const [checkingPreflight, setCheckingPreflight] = useState(false);

  const errorInfo =
    uploadMutation.error instanceof ApiClientError
      ? {
          title: uploadMutation.error.title,
          message: uploadMutation.error.message,
          code: uploadMutation.error.code,
        }
      : uploadMutation.error
        ? {
            title: 'Stream Upload Failed',
            message: 'An unexpected error occurred while uploading the stream.',
            code: 'UPLOAD_ERROR',
          }
        : null;
  const uploadDisabled = !canModify || isFinalized;

  const handleFileChange = (event: ChangeEvent<HTMLInputElement>) => {
    const file = event.target.files?.[0] ?? null;
    const seq = preflightSeq.next();
    uploadMutation.resetUploadState();
    setSelectedFile(file);
    setPreflight(null);

    if (file === null) {
      setCheckingPreflight(false);
      return;
    }

    setCheckingPreflight(true);
    void preflightValidateStreamFile(streamKind, file)
      .then((result) => {
        if (preflightSeq.isCurrent(seq)) {
          setPreflight(result);
        }
      })
      .finally(() => {
        if (preflightSeq.isCurrent(seq)) {
          setCheckingPreflight(false);
        }
      });
  };

  const handleUpload = () => {
    if (
      uploadDisabled ||
      selectedFile === null ||
      preflight === null ||
      !preflight.valid ||
      uploadMutation.isPending
    ) {
      return;
    }

    void uploadMutation
      .mutateAsync({
        sessionId,
        streamKind,
        file: selectedFile,
      })
      .then(() => {
        setSelectedFile(null);
        setPreflight(null);
        if (inputRef.current) {
          inputRef.current.value = '';
        }
      })
      .catch(() => {
        // Surfaced via uploadMutation.error
      });
  };

  const progress = uploadMutation.progress;
  const waitingForGatewayValidation =
    uploadMutation.isPending && progress !== null && progress.percent === 100;

  return (
    <Card as="article" aria-labelledby={`stream-title-${streamKind}`}>
      <CardHeader>
        <div className="flex flex-wrap items-start justify-between gap-2">
          <div className="flex items-start gap-2.5">
            <div
              className="mt-0.5 flex size-8 shrink-0 items-center justify-center rounded-md border border-border bg-subtle text-ink-secondary"
              aria-hidden="true"
            >
              <Icon className="size-4" />
            </div>
            <div>
              <div className="flex flex-wrap items-center gap-2">
                <CardTitle id={`stream-title-${streamKind}`}>{meta.title}</CardTitle>
                <Badge variant="neutral" mono>
                  {streamKind}
                </Badge>
              </div>
              <CardDescription>{meta.description}</CardDescription>
            </div>
          </div>

          <div className="flex flex-wrap items-center gap-1.5">
            {meta.requiredForFinalize && (
              <Badge variant="info">Finalization Eligible Sensor</Badge>
            )}
            {asset ? (
              asset.checksumVerified ? (
                <Badge variant="success" icon={<CheckCircle2 className="size-3.5" />}>
                  Checksum Verified
                </Badge>
              ) : (
                <Badge variant="danger" icon={<AlertTriangle className="size-3.5" />}>
                  Checksum Mismatch
                </Badge>
              )
            ) : (
              <Badge variant="neutral">Not Registered</Badge>
            )}
          </div>
        </div>
      </CardHeader>

      <CardContent className="space-y-4">
        {asset ? (
          <div className="space-y-3">
            {!asset.checksumVerified && (
              <ErrorState
                title="Stored Asset Integrity Alert"
                description="Backend SHA-256 verification returned checksumVerified = false for this stored stream."
                code="CHECKSUM_MISMATCH"
              />
            )}

            <dl className="grid gap-3 rounded-md border border-border bg-subtle p-3 text-xs sm:grid-cols-2 lg:grid-cols-4">
              <div>
                <dt className="text-ink-muted">Asset ID</dt>
                <dd className="mt-0.5 break-all font-mono text-ink tabular-nums">{asset.assetId}</dd>
              </div>
              <div>
                <dt className="text-ink-muted">Byte Size &amp; Sample Rate</dt>
                <dd className="mt-0.5 font-mono text-ink tabular-nums">
                  {formatByteSize(asset.byteSize)}
                  {asset.sampleRateHz !== null ? ` · ${asset.sampleRateHz} Hz` : ''}
                </dd>
              </div>
              <div>
                <dt className="text-ink-muted">SHA-256 Digest</dt>
                <dd className="mt-0.5 break-all font-mono text-ink tabular-nums">
                  {asset.sha256Hex}
                </dd>
              </div>
              <div>
                <dt className="text-ink-muted">Registered At</dt>
                <dd className="mt-0.5 font-mono text-ink tabular-nums">
                  {new Date(asset.createdAt).toLocaleString()}
                </dd>
              </div>
            </dl>

            {asset.idempotentReplay && (
              <p className="text-xs font-medium text-status-info-fg">
                Idempotent replay confirmed: uploaded file matched the existing SHA-256 asset.
              </p>
            )}
          </div>
        ) : (
          <p className="text-xs text-ink-muted">
            No {streamKind} asset is registered on this session yet (max {formatByteSize(maxBytes)}).
          </p>
        )}

        {uploadMutation.isSuccess && uploadMutation.data && (
          <div
            role="status"
            aria-live="polite"
            className="flex flex-wrap items-center justify-between gap-2 rounded-md border border-status-success-border bg-status-success-bg px-3 py-2 text-xs text-status-success-fg"
          >
            <span className="font-medium">
              {uploadMutation.data.idempotentReplay
                ? `Identical ${streamKind} SHA-256 already stored (idempotent replay).`
                : `Registered ${streamKind} (${formatByteSize(uploadMutation.data.byteSize)}).`}
            </span>
            <Badge variant="success" mono>
              SHA-256 Verified
            </Badge>
          </div>
        )}

        {errorInfo && (
          <ErrorState
            title={errorInfo.title}
            description={errorInfo.message}
            code={errorInfo.code}
          />
        )}

        {!uploadDisabled && (
          <>
            <Separator />
            <div className="space-y-3">
              <div className="flex flex-col gap-2 sm:flex-row sm:items-center sm:justify-between">
                <div className="space-y-1">
                  <label
                    htmlFor={`file-input-${streamKind}`}
                    className="block text-xs font-medium text-ink"
                  >
                    {asset
                      ? `Verify matching upload for ${streamKind} (slot is immutable once committed)`
                      : `Select ${streamKind} file`}
                  </label>
                  <input
                    ref={inputRef}
                    id={`file-input-${streamKind}`}
                    type="file"
                    accept={meta.accept}
                    disabled={uploadMutation.isPending}
                    aria-invalid={preflight && preflight.errors.length > 0 ? true : undefined}
                    aria-describedby={
                      preflight && preflight.errors.length > 0
                        ? `stream-preflight-${streamKind}`
                        : undefined
                    }
                    onChange={handleFileChange}
                    className="block w-full text-xs text-ink-secondary file:mr-3 file:cursor-pointer file:rounded-md file:border file:border-border-control file:bg-subtle file:px-3 file:py-1.5 file:text-xs file:font-medium file:text-ink hover:file:bg-muted disabled:cursor-not-allowed disabled:opacity-60"
                  />
                </div>

                <div className="flex shrink-0 items-center gap-2">
                  {uploadMutation.isPending ? (
                    <Button
                      variant="danger"
                      size="sm"
                      onClick={uploadMutation.cancelUpload}
                      leftIcon={<XCircle className="size-3.5" />}
                    >
                      Cancel Upload
                    </Button>
                  ) : (
                    <Button
                      variant="primary"
                      size="sm"
                      disabled={
                        selectedFile === null ||
                        checkingPreflight ||
                        preflight === null ||
                        !preflight.valid
                      }
                      onClick={handleUpload}
                      leftIcon={<Upload className="size-3.5" />}
                    >
                      Upload {streamKind}
                    </Button>
                  )}
                </div>
              </div>

              {selectedFile && preflight && (
                <div id={`stream-preflight-${streamKind}`} className="space-y-1.5 text-xs">
                  <p className="font-mono text-ink-secondary tabular-nums">
                    Selected: {selectedFile.name} ({formatByteSize(selectedFile.size)})
                  </p>
                  {preflight.errors.map((err) => (
                    <p key={err} role="alert" className="font-medium text-status-danger-fg">
                      • {err}
                    </p>
                  ))}
                  {preflight.warnings.map((warn) => (
                    <p key={warn} className="font-medium text-status-warning-fg">
                      • {warn}
                    </p>
                  ))}
                </div>
              )}

              {uploadMutation.isPending && progress && (
                <div role="status" aria-live="polite" className="space-y-1.5">
                  <div className="flex items-center justify-between text-xs text-ink-secondary tabular-nums">
                    <span>
                      {waitingForGatewayValidation
                        ? '100% sent — validating format & computing SHA-256 on gateway...'
                        : progress.percent !== null
                          ? `Uploading stream (${progress.percent}%)`
                          : 'Uploading stream...'}
                    </span>
                    <span className="font-mono">
                      {formatByteSize(progress.loaded)}
                      {progress.lengthComputable ? ` / ${formatByteSize(progress.total)}` : ''}
                    </span>
                  </div>
                  <div className="h-2 w-full overflow-hidden rounded-full bg-muted">
                    <div
                      className="h-full bg-accent transition-all motion-reduce:transition-none"
                      style={{ width: `${progress.percent ?? 100}%` }}
                    />
                  </div>
                </div>
              )}
            </div>
          </>
        )}
      </CardContent>
    </Card>
  );
}
