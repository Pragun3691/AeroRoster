package com.aeroroster.service.dto;

import com.aeroroster.persistence.entity.CrewRole;

/** Minimal public candidate profile for ranking; excludes contact details. */
public record CandidateCrewSummary(Long crewId, String name, String licenseNo,
        CrewRole role, boolean active, int experienceYears) {
}
