package com.aeroroster.service;

import com.aeroroster.domain.DutyWindow;
import com.aeroroster.domain.scheduling.DutyLoad;
import com.aeroroster.domain.scheduling.DutyLoadCalculator;
import com.aeroroster.persistence.entity.CrewRole;
import com.aeroroster.service.dto.CandidateCrewSummary;
import com.aeroroster.service.dto.CrewCandidateRecommendation;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class CrewCandidateRankingUnitTest {
    private final DutyLoadCalculator calculator = new DutyLoadCalculator();

    private CrewCandidateRecommendation candidate(long id, Duration r7d, Duration r24h, Duration utcDay) {
        return new CrewCandidateRecommendation(
                new CandidateCrewSummary(id, "Crew " + id, "LIC-" + id, CrewRole.PILOT, true, 5),
                true, null, null,
                new DutyLoad(r24h, r7d, utcDay),
                new DutyLoad(r24h.plusHours(3), r7d.plusHours(3), utcDay.plusHours(3)),
                List.of(), null);
    }

    @Test
    void eligibleComparatorOrdersByExisting7dThen24hThenUtcDayThenCrewId() {
        CrewCandidateRecommendation tieLowId = candidate(10, Duration.ofHours(4), Duration.ofHours(2), Duration.ofHours(2));
        CrewCandidateRecommendation tieHighId = candidate(20, Duration.ofHours(4), Duration.ofHours(2), Duration.ofHours(2));
        CrewCandidateRecommendation higherUtcDay = candidate(1, Duration.ofHours(4), Duration.ofHours(2), Duration.ofHours(3));
        CrewCandidateRecommendation higher24h = candidate(2, Duration.ofHours(4), Duration.ofHours(3), Duration.ofHours(1));
        CrewCandidateRecommendation higher7d = candidate(3, Duration.ofHours(6), Duration.ofHours(1), Duration.ofHours(1));
        CrewCandidateRecommendation lowest = candidate(99, Duration.ofHours(2), Duration.ofHours(2), Duration.ofHours(2));

        List<CrewCandidateRecommendation> sorted = List.of(higher7d, higher24h, higherUtcDay, tieHighId, tieLowId, lowest)
                .stream().sorted(CrewCandidateRankingService.ELIGIBLE_ORDER).toList();

        assertEquals(List.of(99L, 10L, 20L, 1L, 2L, 3L),
                sorted.stream().map(r -> r.crew().crewId()).toList());
    }

    @Test
    void assessExistingExcludesProposedDutyUnlikeProjectedAssess() {
        DutyWindow proposed = new DutyWindow(Instant.parse("2026-12-20T05:00:00Z"), Instant.parse("2026-12-20T08:30:00Z"));

        DutyLoad emptyExisting = calculator.assessExisting(proposed, List.of());
        assertEquals(Duration.ZERO, emptyExisting.maximumRolling7Days());
        assertEquals(Duration.ZERO, emptyExisting.maximumRolling24Hours());
        assertEquals(Duration.ZERO, emptyExisting.maximumUtcDay());

        DutyLoad projectedWithNone = calculator.assess(proposed, List.of());
        assertEquals(Duration.ofMinutes(210), projectedWithNone.maximumRolling7Days());
        assertEquals(Duration.ofMinutes(210), projectedWithNone.maximumRolling24Hours());
        assertEquals(Duration.ofMinutes(210), projectedWithNone.maximumUtcDay());

        DutyWindow prior = new DutyWindow(Instant.parse("2026-12-19T05:00:00Z"), Instant.parse("2026-12-19T07:00:00Z"));
        DutyLoad existingWithPrior = calculator.assessExisting(proposed, List.of(prior));
        assertEquals(Duration.ofHours(2), existingWithPrior.maximumRolling7Days());
        assertEquals(Duration.ofHours(2), existingWithPrior.maximumRolling24Hours());
        // Prior duty is on Dec 19, while proposed duty is on Dec 20 UTC -> 0h on proposed's UTC day.
        assertEquals(Duration.ZERO, existingWithPrior.maximumUtcDay());

        DutyWindow sameDayPrior = new DutyWindow(Instant.parse("2026-12-20T00:00:00Z"), Instant.parse("2026-12-20T02:00:00Z"));
        DutyLoad existingSameDay = calculator.assessExisting(proposed, List.of(sameDayPrior));
        assertEquals(Duration.ofHours(2), existingSameDay.maximumUtcDay());
    }

    @Test
    void explanationStatesCriteriaAndDurationWithoutOptimalityClaims() {
        DutyLoad load = new DutyLoad(Duration.ofMinutes(150), Duration.ofHours(8), Duration.ZERO);
        String text = CrewCandidateRankingService.eligibleExplanation(1, load);
        assertTrue(text.contains("Rank 1"));
        assertTrue(text.contains("7d 8h"));
        assertTrue(text.contains("24h 2h 30m"));
        assertTrue(text.contains("UTC day 0m"));
        assertTrue(text.contains("crew ID ascending"));
        assertFalse(text.toLowerCase().contains("globally best"));
    }
}
