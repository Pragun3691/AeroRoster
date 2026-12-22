package com.aeroroster.service.dto;

import com.aeroroster.persistence.entity.CrewRole;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;

/** One crew-to-role assignment item inside an atomic flight batch request. */
public record BatchAssignmentItemRequest(
        @NotNull @Positive Long crewId,
        @NotNull CrewRole assignedRole) {
}
