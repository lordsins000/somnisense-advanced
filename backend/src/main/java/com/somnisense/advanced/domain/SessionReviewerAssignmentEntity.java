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
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "session_reviewer_assignments")
public class SessionReviewerAssignmentEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(name = "assignment_id", nullable = false, updatable = false)
    private UUID assignmentId;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "session_id", nullable = false)
    private RecordingSessionEntity session;

    @Column(name = "reviewer_subject", nullable = false)
    private String reviewerSubject;

    @Column(name = "assigned_at", nullable = false, updatable = false)
    private Instant assignedAt = Instant.now();

    protected SessionReviewerAssignmentEntity() {
    }

    public SessionReviewerAssignmentEntity(RecordingSessionEntity session, String reviewerSubject) {
        this.session = session;
        this.reviewerSubject = reviewerSubject;
        this.assignedAt = Instant.now();
    }

    public UUID getAssignmentId() { return assignmentId; }
    public RecordingSessionEntity getSession() { return session; }
    public String getReviewerSubject() { return reviewerSubject; }
    public Instant getAssignedAt() { return assignedAt; }
}
