package com.somnisense.advanced.service;

import com.somnisense.advanced.domain.DomainEnums;
import com.somnisense.advanced.web.ApiExceptions;
import java.io.BufferedReader;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.io.InputStream;
import java.util.Locale;
import java.util.Set;
import org.springframework.stereotype.Component;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.ObjectMapper;

@Component
public class StreamValidator {

    private static final double MAX_DURATION_SECONDS = 172_800.0;
    private static final double MAX_SPO2_TIMESTAMP_SECONDS = 172_799.0;
    private static final long MAX_WAV_HEADER_SCAN_BYTES = 65_536L;
    private static final int MAX_WAV_CHUNKS_TO_SCAN = 4_096;
    private static final long MAX_CSV_ROWS = 500_000L;
    private static final Set<String> MISSING_CSV_TOKENS = Set.of("", "nan", "-", "na", "null", "none");

    public record FinalizationStreamMetrics(
            int sampleRateHz,
            Double wavDurationSeconds,
            Long wavFrameCount,
            Double csvFirstTimestampS,
            Double csvLastTimestampS,
            Long csvRowCount
    ) {
    }

    private final ObjectMapper objectMapper;

    public StreamValidator(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    public int validateAndExtractSampleRateHz(DomainEnums.StreamKind kind, Path filePath) {
        return switch (kind) {
            case RAW_AUDIO_WAV -> validateWavPcm16(filePath).sampleRateHz();
            case SPO2_1HZ_CSV -> validatePhysCsv1Hz(kind, filePath, true).sampleRateHz();
            case HR_1HZ_CSV -> validatePhysCsv1Hz(kind, filePath, false).sampleRateHz();
            case ANNOTATIONS_JSON -> validateAnnotationsJson(filePath);
        };
    }

    public FinalizationStreamMetrics inspectForFinalization(DomainEnums.StreamKind kind, Path filePath) {
        return switch (kind) {
            case RAW_AUDIO_WAV -> validateWavPcm16(filePath);
            case SPO2_1HZ_CSV -> validatePhysCsv1Hz(kind, filePath, true);
            case HR_1HZ_CSV -> validatePhysCsv1Hz(kind, filePath, false);
            case ANNOTATIONS_JSON -> new FinalizationStreamMetrics(validateAnnotationsJson(filePath), null, null, null, null, null);
        };
    }

    private FinalizationStreamMetrics validateWavPcm16(Path filePath) {
        try (SeekableByteChannel ch = Files.newByteChannel(filePath, StandardOpenOption.READ)) {
            long fileSize = ch.size();
            if (fileSize < 44) {
                throw new ApiExceptions.InvalidStreamException("WAV file shorter than minimum 44-byte RIFF header.");
            }
            ByteBuffer riffHdr = readExact(ch, 12);
            if (!asciiTag(riffHdr, 0).equals("RIFF") || !asciiTag(riffHdr, 8).equals("WAVE")) {
                throw new ApiExceptions.InvalidStreamException("Invalid WAV container: expected RIFF/WAVE signature.");
            }
            long riffDeclaredSize = Integer.toUnsignedLong(riffHdr.getInt(4));
            if (riffDeclaredSize < 36L) {
                throw new ApiExceptions.InvalidStreamException("Malformed WAV RIFF size (<36 bytes).");
            }
            long riffEnd = 8L + riffDeclaredSize;
            if (riffEnd > fileSize) {
                throw new ApiExceptions.InvalidStreamException("Truncated WAV RIFF container exceeding file size.");
            }
            long headerScanLimit = Math.min(riffEnd, MAX_WAV_HEADER_SCAN_BYTES);

            boolean foundFmt = false;
            boolean foundData = false;
            int audioFormat = -1;
            int channels = -1;
            int sampleRateHz = -1;
            int byteRate = -1;
            int blockAlign = -1;
            int bitsPerSample = -1;
            long dataChunkSize = 0L;
            int chunksSeen = 0;

            while (ch.position() + 8 <= headerScanLimit && (!foundFmt || !foundData)) {
                chunksSeen++;
                if (chunksSeen > MAX_WAV_CHUNKS_TO_SCAN) {
                    throw new ApiExceptions.InvalidStreamException("WAV chunk count exceeded maximum scan limit (4096).");
                }
                ByteBuffer chunkHdr = readExact(ch, 8);
                String chunkId = asciiTag(chunkHdr, 0);
                long chunkSize = Integer.toUnsignedLong(chunkHdr.getInt(4));
                long payloadPos = ch.position();
                if (payloadPos + chunkSize > riffEnd || payloadPos + chunkSize > fileSize) {
                    throw new ApiExceptions.InvalidStreamException("Truncated WAV chunk: " + chunkId);
                }

                if ("fmt ".equals(chunkId)) {
                    if (foundFmt) {
                        throw new ApiExceptions.InvalidStreamException("Duplicate WAV fmt chunk is prohibited.");
                    }
                    if (chunkSize < 16) {
                        throw new ApiExceptions.InvalidStreamException("Malformed WAV fmt chunk (<16 bytes).");
                    }
                    if (payloadPos + 16 > headerScanLimit) {
                        throw new ApiExceptions.InvalidStreamException("WAV fmt chunk extends past 64 KiB header scan window.");
                    }
                    ByteBuffer fmt = readExact(ch, 16);
                    audioFormat = Short.toUnsignedInt(fmt.getShort(0));
                    channels = Short.toUnsignedInt(fmt.getShort(2));
                    sampleRateHz = fmt.getInt(4);
                    byteRate = fmt.getInt(8);
                    blockAlign = Short.toUnsignedInt(fmt.getShort(12));
                    bitsPerSample = Short.toUnsignedInt(fmt.getShort(14));
                    foundFmt = true;
                } else if ("data".equals(chunkId)) {
                    if (!foundFmt) {
                        throw new ApiExceptions.InvalidStreamException("WAV missing fmt chunk prior to data chunk.");
                    }
                    if (foundData) {
                        throw new ApiExceptions.InvalidStreamException("Duplicate WAV data chunk is prohibited.");
                    }
                    dataChunkSize = chunkSize;
                    foundData = true;
                }

                if (foundFmt && foundData) {
                    break;
                }
                long chunkStartPos = payloadPos - 8L;
                long nextPos = payloadPos + chunkSize + (chunkSize & 1L);
                if (nextPos <= chunkStartPos || nextPos > riffEnd || nextPos > headerScanLimit) {
                    break;
                }
                ch.position(nextPos);
            }

            if (!foundFmt || !foundData) {
                throw new ApiExceptions.InvalidStreamException("WAV missing required fmt or data chunks within 64 KiB header window.");
            }
            if (audioFormat != 1 || bitsPerSample != 16 || channels < 1 || channels > 2) {
                throw new ApiExceptions.InvalidStreamException("Only PCM16 WAV (1-2 channels) is permitted.");
            }
            if (sampleRateHz < 4000 || sampleRateHz > 48000) {
                throw new ApiExceptions.InvalidStreamException("WAV sample rate must be within [4000, 48000] Hz.");
            }
            int expectedBlockAlign = channels * (bitsPerSample / 8);
            int expectedByteRate = sampleRateHz * expectedBlockAlign;
            if (blockAlign != expectedBlockAlign || byteRate != expectedByteRate) {
                throw new ApiExceptions.InvalidStreamException("WAV fmt blockAlign/byteRate inconsistent with PCM16 parameters.");
            }
            if (dataChunkSize <= 0 || (dataChunkSize % blockAlign) != 0) {
                throw new ApiExceptions.InvalidStreamException("WAV data chunk is empty or unaligned to PCM frames.");
            }
            long frameCount = dataChunkSize / blockAlign;
            double wavDuration = (double) frameCount / (double) sampleRateHz;
            if (!Double.isFinite(wavDuration) || wavDuration <= 0.0 || wavDuration > MAX_DURATION_SECONDS) {
                throw new ApiExceptions.InvalidStreamException("WAV duration exceeds allowed bounds (0, 172800] seconds.");
            }
            return new FinalizationStreamMetrics(sampleRateHz, wavDuration, frameCount, null, null, null);
        } catch (ApiExceptions.ApiProblemException ex) {
            throw ex;
        } catch (IOException ex) {
            throw new ApiExceptions.InvalidStreamException("Unable to parse WAV audio header.");
        }
    }

    private FinalizationStreamMetrics validatePhysCsv1Hz(
            DomainEnums.StreamKind kind, Path filePath, boolean strictFinalizationMode) {
        var decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        try (BufferedReader reader = new BufferedReader(new java.io.InputStreamReader(Files.newInputStream(filePath), decoder))) {
            String header = reader.readLine();
            if (header == null || header.isBlank()) {
                throw new ApiExceptions.InvalidStreamException("CSV stream has empty header.");
            }
            String[] cols = header.trim().split(",", -1);
            if (cols.length < 2) {
                throw new ApiExceptions.InvalidStreamException("CSV stream must include timestamp and measurement columns.");
            }
            if (strictFinalizationMode) {
                for (String col : cols) {
                    if (col.trim().isEmpty()) {
                        throw new ApiExceptions.InvalidStreamException("CSV header must not contain empty column names.");
                    }
                }
                if (looksNumeric(cols[0].trim())) {
                    throw new ApiExceptions.InvalidStreamException("CSV stream appears to be missing a non-numeric header row.");
                }
            }
            long rowCount = 0L;
            double firstTRel = Double.NaN;
            double prevTRel = Double.NEGATIVE_INFINITY;
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }
                String[] parts = line.trim().split(",", -1);
                if (parts.length != cols.length) {
                    throw new ApiExceptions.InvalidStreamException("CSV row column count mismatch at row " + (rowCount + 1));
                }
                double tRel;
                try {
                    tRel = Double.parseDouble(parts[0].trim());
                } catch (NumberFormatException ex) {
                    throw new ApiExceptions.InvalidStreamException("Invalid numeric timestamp in CSV row " + (rowCount + 1));
                }
                boolean badOrder = tRel <= prevTRel;
                double maxAllowedTimestamp = strictFinalizationMode ? MAX_SPO2_TIMESTAMP_SECONDS : MAX_DURATION_SECONDS;
                if (!Double.isFinite(tRel) || tRel < 0.0 || badOrder || tRel > maxAllowedTimestamp) {
                    throw new ApiExceptions.InvalidStreamException(
                            "CSV timestamps must be finite, non-negative, within allowed timeline bounds, and monotonic.");
                }
                if (rowCount == 0L) {
                    firstTRel = tRel;
                }
                prevTRel = tRel;
                int checkCols = strictFinalizationMode ? parts.length : 2;
                for (int c = 1; c < checkCols; c++) {
                    String valTok = parts[c].trim();
                    if (!MISSING_CSV_TOKENS.contains(valTok.toLowerCase(Locale.ROOT))) {
                        double v;
                        try {
                            v = Double.parseDouble(valTok);
                        } catch (NumberFormatException ex) {
                            throw new ApiExceptions.InvalidStreamException("Invalid numeric measurement in CSV row " + (rowCount + 1));
                        }
                        if (!Double.isFinite(v)) {
                            throw new ApiExceptions.InvalidStreamException("Non-finite values prohibited in " + kind);
                        }
                    }
                }
                rowCount++;
                if (rowCount > MAX_CSV_ROWS) {
                    throw new ApiExceptions.InvalidStreamException("CSV stream row count exceeds 500000 maximum limit.");
                }
            }
            if (rowCount == 0L) {
                throw new ApiExceptions.InvalidStreamException("CSV stream contains header only with zero data rows.");
            }
            return new FinalizationStreamMetrics(1, null, null, firstTRel, prevTRel, rowCount);
        } catch (ApiExceptions.ApiProblemException ex) {
            throw ex;
        } catch (IOException ex) {
            throw new ApiExceptions.InvalidStreamException("Malformed UTF-8 CSV stream.");
        }
    }

    private static boolean looksNumeric(String token) {
        try {
            Double.parseDouble(token);
            return true;
        } catch (NumberFormatException ex) {
            return false;
        }
    }

    private int validateAnnotationsJson(Path filePath) {
        // Streaming Jackson JsonParser validates arbitrarily large annotation files in O(nesting depth) memory
        try (InputStream in = Files.newInputStream(filePath, StandardOpenOption.READ);
             JsonParser parser = objectMapper.createParser(in)) {
            JsonToken rootToken = parser.nextToken();
            if (rootToken != JsonToken.START_OBJECT && rootToken != JsonToken.START_ARRAY) {
                throw new ApiExceptions.InvalidStreamException("Annotations JSON must be a JSON object or array.");
            }
            String currentField = null;
            while (true) {
                JsonToken token = parser.nextToken();
                if (token == null) {
                    break;
                }
                if (token == JsonToken.PROPERTY_NAME) {
                    currentField = parser.currentName();
                } else if ((token == JsonToken.VALUE_NUMBER_INT || token == JsonToken.VALUE_NUMBER_FLOAT)
                        && ("t_rel_s".equals(currentField) || "onset_rel_s".equals(currentField) || "offset_rel_s".equals(currentField))) {
                    double v = parser.getDoubleValue();
                    if (!Double.isFinite(v) || v < 0.0) {
                        throw new ApiExceptions.InvalidStreamException("Annotations relative timestamps must be finite and >= 0.0.");
                    }
                }
            }
            return 1;
        } catch (ApiExceptions.ApiProblemException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new ApiExceptions.InvalidStreamException("Malformed annotations JSON payload.");
        }
    }

    private static ByteBuffer readExact(SeekableByteChannel ch, int n) throws IOException {
        ByteBuffer buf = ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN);
        while (buf.hasRemaining()) {
            if (ch.read(buf) < 0) {
                throw new ApiExceptions.InvalidStreamException("Unexpected EOF while parsing WAV container.");
            }
        }
        buf.flip();
        return buf;
    }

    private static String asciiTag(ByteBuffer buf, int offset) {
        byte[] bytes = new byte[4];
        for (int i = 0; i < 4; i++) {
            bytes[i] = buf.get(offset + i);
        }
        return new String(bytes, StandardCharsets.US_ASCII);
    }
}
