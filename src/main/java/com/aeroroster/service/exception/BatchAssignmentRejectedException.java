package com.aeroroster.service.exception;

import com.aeroroster.persistence.entity.CrewRole;
import com.aeroroster.service.dto.EligibilityDecision;
import java.util.List;

/** Raised when any item in an atomic batch fails authoritative eligibility validation. */
public class BatchAssignmentRejectedException extends BusinessConflictException {
    public record ItemFailure(int index, Long crewId, CrewRole assignedRole, EligibilityDecision decision) {
    }

    private final List<ItemFailure> failures;

    public BatchAssignmentRejectedException(List<ItemFailure> failures) {
        super("Batch assignment rejected because " + failures.size() + " item(s) failed scheduling validation");
        this.failures = List.copyOf(failures);
    }

    public List<ItemFailure> getFailures() {
        return failures;
    }
}
