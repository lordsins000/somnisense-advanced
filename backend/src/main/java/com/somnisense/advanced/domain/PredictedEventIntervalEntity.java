package com.somnisense.advanced.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import java.util.UUID;

@Entity
@Table(name = "predicted_event_intervals")
public class PredictedEventIntervalEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(name = "interval_id", nullable = false, updatable = false)
    private UUID intervalId;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "run_id", nullable = false)
    private PredictionRunEntity run;

    @Column(name = "onset_rel_s", nullable = false)
    private Double onsetRelS;

    @Column(name = "offset_rel_s", nullable = false)
    private Double offsetRelS;

    @Column(name = "peak_prob", nullable = false)
    private Float peakProb;

    @Column(name = "mean_prob", nullable = false)
    private Float meanProb;

    @Column(name = "used_audio_branch", nullable = false)
    private boolean usedAudioBranch;

    protected PredictedEventIntervalEntity() {
    }

    public PredictedEventIntervalEntity(
            PredictionRunEntity run,
            Double onsetRelS,
            Double offsetRelS,
            Float peakProb,
            Float meanProb,
            boolean usedAudioBranch
    ) {
        this.run = run;
        this.onsetRelS = onsetRelS;
        this.offsetRelS = offsetRelS;
        this.peakProb = peakProb;
        this.meanProb = meanProb;
        this.usedAudioBranch = usedAudioBranch;
    }

    public UUID getIntervalId() { return intervalId; }
    public PredictionRunEntity getRun() { return run; }
    public Double getOnsetRelS() { return onsetRelS; }
    public Double getOffsetRelS() { return offsetRelS; }
    public Float getPeakProb() { return peakProb; }
    public Float getMeanProb() { return meanProb; }
    public boolean isUsedAudioBranch() { return usedAudioBranch; }
}
