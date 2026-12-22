package com.aeroroster.domain.scheduling;

import java.time.LocalDate;

/** Scalar bulk projection pairing a crew ID with a held qualification expiry. */
public record CrewQualificationValidity(Long crewId, LocalDate validUntil) {
    public QualificationValidity validity() {
        return new QualificationValidity(validUntil);
    }
}
