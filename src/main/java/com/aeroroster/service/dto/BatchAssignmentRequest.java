package com.aeroroster.service.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;
import java.util.List;

/** Atomic batch request to fill vacant crew positions on a single flight. */
public record BatchAssignmentRequest(
        @NotEmpty @Size(min = 1, max = 20) List<@Valid BatchAssignmentItemRequest> assignments) {
}
