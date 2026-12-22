package com.aeroroster.service.dto;

import com.aeroroster.domain.scheduling.SchedulingPolicy;
import com.aeroroster.persistence.entity.CrewRole;
import com.aeroroster.persistence.entity.FlightStatus;
import java.time.Instant;
import java.util.List;

/** Advisory, read-only ranked candidate view evaluated at a single UTC instant. */
public record CandidateRecommendationsView(Long flightId, CrewRole role, FlightStatus flightStatus,
        Instant evaluatedAt, SchedulingPolicy policy, String policyNotice,
        int eligibleCount, int ineligibleCount,
        List<CrewCandidateRecommendation> eligibleCandidates,
        List<CrewCandidateRecommendation> ineligibleCandidates) {
    public CandidateRecommendationsView {
        eligibleCandidates = List.copyOf(eligibleCandidates);
        ineligibleCandidates = List.copyOf(ineligibleCandidates);
    }
}
