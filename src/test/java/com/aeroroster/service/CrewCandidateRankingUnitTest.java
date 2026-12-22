package com.aeroroster.service;

import com.aeroroster.domain.DutyWindow;
import com.aeroroster.domain.scheduling.DutyLoad;
import com.aeroroster.domain.scheduling.DutyLoadCalculator;
import com.aeroroster.persistence.entity.CrewRole;
import com.aeroroster.service.dto.CandidateCrewSummary;
import com.aeroroster.service.dto.CrewCandidateRecommendation;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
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
    void assessExistingDetectsRolling24hBoundaryPeakEnding20HoursBeforeProposedStart() {
        // Edge case A: 10h existing duty ending 20h before proposed.start.
        // At window start = proposed.start - 24h, the window [proposed.start-24h, proposed.start]
        // captures the final 4h of that existing duty.
        DutyWindow proposed = new DutyWindow(
                Instant.parse("2026-12-20T08:00:00Z"),
                Instant.parse("2026-12-20T11:30:00Z"));
        DutyWindow prior = new DutyWindow(
                proposed.start().minus(Duration.ofHours(30)),
                proposed.start().minus(Duration.ofHours(20)));

        DutyLoad existing = calculator.assessExisting(proposed, List.of(prior));
        assertEquals(Duration.ofHours(4), existing.maximumRolling24Hours());
        assertEquals(Duration.ofHours(10), existing.maximumRolling7Days());
        assertEquals(Duration.ZERO, existing.maximumUtcDay());
    }

    @Test
    void assessExistingDetectsRolling7dBoundaryStraddlingDuty() {
        // Edge case B: 2.5h existing duty straddling proposed.start - 7d.
        DutyWindow proposed = new DutyWindow(
                Instant.parse("2026-12-20T08:00:00Z"),
                Instant.parse("2026-12-20T11:30:00Z"));
        Instant sevenDayBoundary = proposed.start().minus(Duration.ofDays(7));
        DutyWindow straddling = new DutyWindow(
                sevenDayBoundary.minus(Duration.ofMinutes(30)),
                sevenDayBoundary.plus(Duration.ofHours(2)));

        // At window start = sevenDayBoundary, 2h of the 2.5h duty overlaps [sevenDayBoundary, proposed.start].
        DutyLoad existingStraddling = calculator.assessExisting(proposed, List.of(straddling));
        assertEquals(Duration.ofHours(2), existingStraddling.maximumRolling7Days());
        assertEquals(Duration.ZERO, existingStraddling.maximumRolling24Hours());

        // When the full 2.5h duty starts exactly at the rolling-7d boundary, all 2.5h contribute.
        DutyWindow startingAtBoundary = new DutyWindow(
                sevenDayBoundary,
                sevenDayBoundary.plus(Duration.ofMinutes(150)));
        DutyLoad existingFull = calculator.assessExisting(proposed, List.of(startingAtBoundary));
        assertEquals(Duration.ofMinutes(150), existingFull.maximumRolling7Days());
    }

    @Test
    void assessExistingMatchesIndependentBruteForceReferenceAcrossRandomSchedules() {
        Random random = new Random(42L);
        Instant base = Instant.parse("2026-12-20T08:00:00Z");

        for (int trial = 0; trial < 50; trial++) {
            int propMinutes = 60 + random.nextInt(360);
            DutyWindow proposed = new DutyWindow(base, base.plus(Duration.ofMinutes(propMinutes)));

            int dutyCount = 1 + random.nextInt(6);
            List<DutyWindow> existing = new ArrayList<>();
            for (int d = 0; d < dutyCount; d++) {
                // Place duties from 9 days before proposed.start to 1 day after proposed.end
                long offsetMinutes = -9L * 24 * 60 + random.nextInt(10 * 24 * 60 + propMinutes + 24 * 60);
                int lenMinutes = 30 + random.nextInt(12 * 60);
                Instant start = proposed.start().plus(Duration.ofMinutes(offsetMinutes));
                existing.add(new DutyWindow(start, start.plus(Duration.ofMinutes(lenMinutes))));
            }

            DutyLoad actual = calculator.assessExisting(proposed, existing);
            Duration ref24h = bruteForceRollingMax(existing, proposed, Duration.ofHours(24), Duration.ofMinutes(30));
            Duration ref7d = bruteForceRollingMax(existing, proposed, Duration.ofDays(7), Duration.ofHours(2));

            // Exact implementation must never underestimate any sampled window.
            assertTrue(actual.maximumRolling24Hours().compareTo(ref24h) >= 0,
                    "Trial " + trial + ": rolling 24h " + actual.maximumRolling24Hours() + " < sampled " + ref24h);
            assertTrue(actual.maximumRolling7Days().compareTo(ref7d) >= 0,
                    "Trial " + trial + ": rolling 7d " + actual.maximumRolling7Days() + " < sampled " + ref7d);

            // And must match an independent exact-domain-breakpoint reference.
            Duration exact24h = referenceRollingMax(existing, proposed, Duration.ofHours(24));
            Duration exact7d = referenceRollingMax(existing, proposed, Duration.ofDays(7));
            assertEquals(exact24h, actual.maximumRolling24Hours(), "Trial " + trial + " 24h mismatch");
            assertEquals(exact7d, actual.maximumRolling7Days(), "Trial " + trial + " 7d mismatch");
        }
    }

    private Duration bruteForceRollingMax(List<DutyWindow> duties, DutyWindow proposed, Duration period, Duration step) {
        Instant minStart = proposed.start().minus(period);
        Instant maxStart = proposed.end();
        Duration max = Duration.ZERO;
        for (Instant s = minStart; !s.isAfter(maxStart); s = s.plus(step)) {
            Duration load = overlapTotal(duties, s, s.plus(period));
            if (load.compareTo(max) > 0) {
                max = load;
            }
        }
        Duration endLoad = overlapTotal(duties, maxStart, maxStart.plus(period));
        return endLoad.compareTo(max) > 0 ? endLoad : max;
    }

    private Duration referenceRollingMax(List<DutyWindow> duties, DutyWindow proposed, Duration period) {
        Instant minStart = proposed.start().minus(period);
        Instant maxStart = proposed.end();
        List<Instant> candidates = new ArrayList<>();
        candidates.add(minStart);
        candidates.add(maxStart);
        for (DutyWindow d : duties) {
            candidates.add(d.start());
            candidates.add(d.end());
            candidates.add(d.start().minus(period));
            candidates.add(d.end().minus(period));
        }
        Duration max = Duration.ZERO;
        for (Instant s : candidates) {
            if (!s.isBefore(minStart) && !s.isAfter(maxStart)) {
                Duration load = overlapTotal(duties, s, s.plus(period));
                if (load.compareTo(max) > 0) {
                    max = load;
                }
            }
        }
        return max;
    }

    private Duration overlapTotal(List<DutyWindow> duties, Instant start, Instant end) {
        Duration sum = Duration.ZERO;
        for (DutyWindow d : duties) {
            Instant lo = d.start().isAfter(start) ? d.start() : start;
            Instant hi = d.end().isBefore(end) ? d.end() : end;
            if (hi.isAfter(lo)) {
                sum = sum.plus(Duration.between(lo, hi));
            }
        }
        return sum;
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
