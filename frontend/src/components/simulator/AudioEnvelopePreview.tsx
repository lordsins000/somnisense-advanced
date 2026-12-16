import { useMemo } from 'react';
import { Volume2 } from 'lucide-react';
import type { AudioWindowPublicDto, WavMetaPublicDto } from '@/types/api';
import { buildEnvelopeSvgPath, decodePcm16Envelope } from '@/lib/simulator';
import {
  Badge,
  Card,
  CardContent,
  CardDescription,
  CardHeader,
  CardTitle,
  EmptyState,
  ErrorState,
} from '@/components/ui';

export interface AudioEnvelopePreviewProps {
  hasAudio: boolean;
  wavMeta: WavMetaPublicDto | null;
  audioWindow: AudioWindowPublicDto | null;
}

const SVG_WIDTH = 720;
const TRACK_HEIGHT = 112;

export function AudioEnvelopePreview({
  hasAudio,
  wavMeta,
  audioWindow,
}: AudioEnvelopePreviewProps) {
  const decoded = useMemo(() => {
    if (!audioWindow) {
      return null;
    }
    return decodePcm16Envelope(audioWindow.pcm16Base64, audioWindow.channels, 320);
  }, [audioWindow]);

  return (
    <Card as="section" aria-labelledby="audio-preview-heading">
      <CardHeader>
        <div className="flex flex-wrap items-start justify-between gap-2">
          <div>
            <CardTitle id="audio-preview-heading">
              PCM16 Acoustic Amplitude Envelope Preview
            </CardTitle>
            <CardDescription>
              Visual min/max envelope preview across the current window (not audio playback or
              diagnostic analysis).
            </CardDescription>
          </div>
          {wavMeta && (
            <Badge variant="neutral" mono>
              {wavMeta.sampleRateHz} Hz · {wavMeta.channels}ch · {wavMeta.bitsPerSample}-bit
            </Badge>
          )}
        </div>
      </CardHeader>

      <CardContent className="space-y-3">
        {!hasAudio && (
          <EmptyState
            icon={<Volume2 className="size-5" />}
            title="RAW_AUDIO_WAV Not Present"
            description="This session has no RAW_AUDIO_WAV stream attached; SpO2 CSV playback continues independently."
          />
        )}

        {hasAudio && audioWindow === null && (
          <p className="rounded-md border border-border bg-subtle px-3.5 py-3 text-xs text-ink-muted">
            Audio track hidden by window filter or awaiting initial window read.
          </p>
        )}

        {hasAudio && audioWindow !== null && decoded !== null && !decoded.valid && (
          <ErrorState
            title="PCM16 Window Decode Error"
            description={decoded.error ?? 'Unable to decode PCM16 window bytes.'}
            code="AUDIO_DECODE_ERROR"
          />
        )}

        {hasAudio && audioWindow !== null && decoded !== null && decoded.valid && (
          <>
            <dl className="grid gap-3 rounded-md border border-border bg-subtle px-3.5 py-2.5 text-xs sm:grid-cols-4">
              <div>
                <dt className="text-ink-muted">Window Interval</dt>
                <dd className="font-mono text-ink tabular-nums">
                  [{audioWindow.startS.toFixed(2)}, {audioWindow.endS.toFixed(2)}) s
                </dd>
              </div>
              <div>
                <dt className="text-ink-muted">Start / Count Frames</dt>
                <dd className="font-mono text-ink tabular-nums">
                  {audioWindow.startFrame.toLocaleString()} / {audioWindow.frameCount.toLocaleString()}
                </dd>
              </div>
              <div>
                <dt className="text-ink-muted">Full Recording Frames</dt>
                <dd className="font-mono text-ink tabular-nums">
                  {wavMeta ? wavMeta.frameCount.toLocaleString() : '—'}
                </dd>
              </div>
              <div>
                <dt className="text-ink-muted">Source SHA-256</dt>
                <dd className="truncate font-mono text-ink" title={audioWindow.sourceSha256}>
                  {audioWindow.sourceSha256.slice(0, 16)}…
                </dd>
              </div>
            </dl>

            {decoded.frameCount === 0 ? (
              <p className="rounded-md border border-border bg-subtle px-3.5 py-6 text-center text-xs text-ink-muted">
                No PCM16 audio frames fall inside [{audioWindow.startS.toFixed(2)},{' '}
                {audioWindow.endS.toFixed(2)}) s.
              </p>
            ) : (
              <div className="space-y-3">
                {decoded.channels.map((channel) => {
                  const pathD = buildEnvelopeSvgPath(channel.buckets, SVG_WIDTH, TRACK_HEIGHT);
                  const channelLabel =
                    decoded.channelCount === 1
                      ? 'Channel 1 (Mono)'
                      : `Channel ${channel.channelIndex + 1}`;
                  return (
                    <div
                      key={channel.channelIndex}
                      className="space-y-1.5 rounded-md border border-border bg-canvas p-3"
                    >
                      <div className="flex flex-wrap items-center justify-between gap-2 text-xs">
                        <span className="font-semibold text-ink">{channelLabel}</span>
                        <div className="flex flex-wrap items-center gap-2 font-mono text-[11px] text-ink-secondary tabular-nums">
                          <span>Peak {(channel.peakAbsNorm * 100).toFixed(1)}% FS</span>
                          <span>RMS {(channel.rmsNorm * 100).toFixed(1)}% FS</span>
                          {channel.clippedSampleCount > 0 && (
                            <Badge variant="warning" mono>
                              {channel.clippedSampleCount} full-scale sample(s)
                            </Badge>
                          )}
                        </div>
                      </div>

                      <svg
                        role="img"
                        aria-label={`${channelLabel} PCM16 amplitude envelope for ${audioWindow.startS.toFixed(2)}s to ${audioWindow.endS.toFixed(2)}s`}
                        viewBox={`0 0 ${SVG_WIDTH} ${TRACK_HEIGHT}`}
                        className="h-28 w-full overflow-visible rounded border border-border bg-panel"
                        preserveAspectRatio="none"
                      >
                        <line
                          x1={0}
                          y1={TRACK_HEIGHT / 2}
                          x2={SVG_WIDTH}
                          y2={TRACK_HEIGHT / 2}
                          stroke="var(--border-strong)"
                          strokeWidth={1}
                          strokeDasharray="4 4"
                        />
                        {pathD && (
                          <path
                            d={pathD}
                            fill="var(--accent-primary-soft)"
                            stroke="var(--accent-primary)"
                            strokeWidth={1.25}
                          />
                        )}
                      </svg>
                    </div>
                  );
                })}
              </div>
            )}
          </>
        )}
      </CardContent>
    </Card>
  );
}
