package com.aeroroster.web.api.dto;

import com.aeroroster.domain.scheduling.SchedulingReason;
import com.aeroroster.persistence.entity.CrewRole;
import java.util.List;

/** Structured per-item rejection detail inside a 409 BATCH_ASSIGNMENT_REJECTED ApiError. */
public record ApiBatchFailure(int index, Long crewId, CrewRole assignedRole, List<SchedulingReason> reasons) {
    public ApiBatchFailure {
        reasons = List.copyOf(reasons);
    }
}
