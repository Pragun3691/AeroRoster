package com.aeroroster.service.dto;

import com.aeroroster.domain.DutyWindow;
import com.aeroroster.domain.scheduling.DutyLoad;
import com.aeroroster.domain.scheduling.SchedulingReason;
import java.util.List;

/** Single candidate recommendation; rank is 1..N for eligible crew and null for ineligible crew. */
public record CrewCandidateRecommendation(CandidateCrewSummary crew, boolean eligible, Integer rank,
        DutyWindow dutyWindow, DutyLoad existingDutyLoad, DutyLoad projectedDutyLoad,
        List<SchedulingReason> reasons, String explanation) {
    public CrewCandidateRecommendation {
        reasons = List.copyOf(reasons);
    }
}
