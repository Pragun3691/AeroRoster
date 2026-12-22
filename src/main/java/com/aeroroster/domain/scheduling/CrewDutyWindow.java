package com.aeroroster.domain.scheduling;

import com.aeroroster.domain.DutyWindow;
import java.time.Instant;

/** Scalar bulk projection pairing a crew ID with a [start, end) window. */
public record CrewDutyWindow(Long crewId, Instant start, Instant end) {
    public DutyWindow window() {
        return new DutyWindow(start, end);
    }
}
