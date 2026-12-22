package com.aeroroster.service.dto;

import com.aeroroster.persistence.entity.FlightStatus;
import java.time.Instant;
import java.util.List;

/** Committed atomic batch result with created assignments in request order and refreshed coverage. */
public record BatchAssignmentResult(
        Long flightId,
        FlightStatus flightStatus,
        Instant evaluatedAt,
        List<AssignmentView> assignments,
        FlightCrewCoverage coverage,
        String policyNotice) {
}
