package com.somnisense.advanced.security;

import com.somnisense.advanced.domain.PredictionRunEntity;
import com.somnisense.advanced.repository.PredictionRunRepository;
import com.somnisense.advanced.repository.RecordingSessionRepository;
import com.somnisense.advanced.repository.SessionReviewerAssignmentRepository;
import java.util.UUID;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component("sessionAccessGuard")
public class SessionAccessGuard {

    private final RecordingSessionRepository sessionRepository;
    private final SessionReviewerAssignmentRepository assignmentRepository;
    private final PredictionRunRepository runRepository;

    public SessionAccessGuard(
            RecordingSessionRepository sessionRepository,
            SessionReviewerAssignmentRepository assignmentRepository,
            PredictionRunRepository runRepository
    ) {
        this.sessionRepository = sessionRepository;
        this.assignmentRepository = assignmentRepository;
        this.runRepository = runRepository;
    }

    @Transactional(readOnly = true)
    public boolean canReadSession(UUID sessionId, Authentication authentication) {
        if (sessionId == null || authentication == null || !authentication.isAuthenticated()) {
            return false;
        }
        String subject = authentication.getName();
        if (hasRole(authentication, "system_admin")) {
            return true;
        }
        if (hasRole(authentication, "researcher_analyst")
                && sessionRepository.existsBySessionIdAndOwnerSubject(sessionId, subject)) {
            return true;
        }
        return hasRole(authentication, "clinician_reviewer")
                && assignmentRepository.existsBySession_SessionIdAndReviewerSubject(sessionId, subject);
    }

    @Transactional(readOnly = true)
    public boolean canModifySession(UUID sessionId, Authentication authentication) {
        if (sessionId == null || authentication == null || !authentication.isAuthenticated()) {
            return false;
        }
        return hasRole(authentication, "researcher_analyst")
                && sessionRepository.existsBySessionIdAndOwnerSubject(sessionId, authentication.getName());
    }

    @Transactional(readOnly = true)
    public boolean canManageAssignments(UUID sessionId, Authentication authentication) {
        if (sessionId == null || authentication == null || !authentication.isAuthenticated()) {
            return false;
        }
        if (hasRole(authentication, "system_admin")) {
            return true;
        }
        return hasRole(authentication, "researcher_analyst")
                && sessionRepository.existsBySessionIdAndOwnerSubject(sessionId, authentication.getName());
    }

    @Transactional(readOnly = true)
    public boolean canReadRun(UUID runId, Authentication authentication) {
        if (runId == null || authentication == null || !authentication.isAuthenticated()) {
            return false;
        }
        return runRepository.findById(runId)
                .map(PredictionRunEntity::getSession)
                .map(s -> canReadSession(s.getSessionId(), authentication))
                .orElse(false);
    }

    public static boolean hasRole(Authentication auth, String roleName) {
        if (auth == null) {
            return false;
        }
        String expected = "ROLE_" + roleName;
        for (GrantedAuthority ga : auth.getAuthorities()) {
            if (expected.equals(ga.getAuthority())) {
                return true;
            }
        }
        return false;
    }
}
