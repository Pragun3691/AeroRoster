package com.aeroroster.service;

import com.aeroroster.domain.DutyWindow;
import com.aeroroster.domain.scheduling.CrewDutyWindow;
import com.aeroroster.domain.scheduling.CrewQualificationValidity;
import com.aeroroster.domain.scheduling.DutyLoad;
import com.aeroroster.domain.scheduling.DutyLoadCalculator;
import com.aeroroster.domain.scheduling.QualificationValidity;
import com.aeroroster.domain.scheduling.SchedulingPolicy;
import com.aeroroster.persistence.entity.Crew;
import com.aeroroster.persistence.entity.CrewRole;
import com.aeroroster.persistence.entity.Flight;
import com.aeroroster.persistence.repository.CrewQualificationRepository;
import com.aeroroster.persistence.repository.CrewRepository;
import com.aeroroster.persistence.repository.CrewUnavailabilityRepository;
import com.aeroroster.persistence.repository.DutyAssignmentRepository;
import com.aeroroster.persistence.repository.FlightRepository;
import com.aeroroster.service.dto.AssignmentRequest;
import com.aeroroster.service.dto.CandidateCrewSummary;
import com.aeroroster.service.dto.CandidateRecommendationsView;
import com.aeroroster.service.dto.CrewCandidateRecommendation;
import com.aeroroster.service.dto.EligibilityDecision;
import com.aeroroster.service.exception.InvalidInputException;
import com.aeroroster.service.exception.ResourceNotFoundException;
import com.aeroroster.service.validation.ServiceValidation;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;

/** Read-only, deterministic, explainable candidate ranking per (flightId, role). */
@Service
public class CrewCandidateRankingService {
    private static final int BATCH_SIZE = 500;

    static final Comparator<CrewCandidateRecommendation> ELIGIBLE_ORDER = Comparator
            .comparing((CrewCandidateRecommendation r) -> r.existingDutyLoad().maximumRolling7Days())
            .thenComparing(r -> r.existingDutyLoad().maximumRolling24Hours())
            .thenComparing(r -> r.existingDutyLoad().maximumUtcDay())
            .thenComparing(r -> r.crew().crewId());

    static final Comparator<CrewCandidateRecommendation> INELIGIBLE_ORDER = Comparator
            .comparingInt((CrewCandidateRecommendation r) -> r.reasons().size())
            .thenComparing(r -> r.crew().crewId());

    private final FlightRepository flights;
    private final CrewRepository crew;
    private final DutyAssignmentRepository assignments;
    private final CrewUnavailabilityRepository unavailability;
    private final CrewQualificationRepository qualifications;
    private final CrewEligibilityService eligibility;
    private final DutyLoadCalculator calculator;
    private final SchedulingPolicy policy;
    private final ServiceTransactions transactions;
    private final ServiceValidation validation;
    private final Clock clock;

    public CrewCandidateRankingService(FlightRepository flights, CrewRepository crew,
            DutyAssignmentRepository assignments, CrewUnavailabilityRepository unavailability,
            CrewQualificationRepository qualifications, CrewEligibilityService eligibility,
            DutyLoadCalculator calculator, SchedulingPolicy policy, ServiceTransactions transactions,
            ServiceValidation validation, Clock clock) {
        this.flights = flights;
        this.crew = crew;
        this.assignments = assignments;
        this.unavailability = unavailability;
        this.qualifications = qualifications;
        this.eligibility = eligibility;
        this.calculator = calculator;
        this.policy = policy;
        this.transactions = transactions;
        this.validation = validation;
        this.clock = clock;
    }

    /** Advisory ranking only; never reserves or mutates records. Commit still revalidates under locks. */
    public CandidateRecommendationsView rankForFlight(Long flightId, CrewRole role) {
        validation.id(flightId);
        if (role == null) {
            throw new InvalidInputException("Crew role is required");
        }
        return transactions.read(() -> {
            Instant evaluatedAt = clock.instant();
            Flight flight = flights.findById(flightId)
                    .orElseThrow(() -> new ResourceNotFoundException("Flight was not found"));
            // Only active crew are returned in recommendations; management views and single-crew checks remain unchanged.
            List<Crew> candidates = crew.findByActiveTrueAndRole(role);
            if (candidates.isEmpty()) {
                return new CandidateRecommendationsView(flightId, role, flight.getStatus(), evaluatedAt,
                        policy, SchedulingPolicy.NOTICE, 0, 0, List.of(), List.of());
            }

            DutyWindow proposedWindow = computeProposedWindow(flight);
            Instant from = null;
            Instant until = null;
            if (proposedWindow != null) {
                Duration margin = eligibility.historyMargin();
                from = proposedWindow.start().minus(margin);
                until = proposedWindow.end().plus(margin);
            }

            List<Long> crewIds = candidates.stream().map(Crew::getId).toList();
            Set<Long> activeOnFlight = new HashSet<>(assignments.findActiveCrewIdsByFlight(flightId));
            long activeRoleCount = role == CrewRole.CABIN_CREW
                    ? 0L
                    : assignments.findActiveCrewIdsByFlightAndRole(flightId, role).size();

            Long aircraftTypeId = flight.getAircraft().getAircraftType().getId();
            Map<Long, List<DutyWindow>> dutyByCrew = new HashMap<>();
            Map<Long, List<DutyWindow>> unavailableByCrew = new HashMap<>();
            Map<Long, List<QualificationValidity>> qualByCrew = new HashMap<>();

            for (int start = 0; start < crewIds.size(); start += BATCH_SIZE) {
                List<Long> batch = crewIds.subList(start, Math.min(start + BATCH_SIZE, crewIds.size()));
                for (CrewQualificationValidity row : qualifications.findValidityByCrewIds(batch, aircraftTypeId, role)) {
                    qualByCrew.computeIfAbsent(row.crewId(), ignored -> new ArrayList<>()).add(row.validity());
                }
                if (proposedWindow != null) {
                    for (CrewDutyWindow row : assignments.findActiveWindowsByCrewIds(batch, from, until)) {
                        dutyByCrew.computeIfAbsent(row.crewId(), ignored -> new ArrayList<>()).add(row.window());
                    }
                    for (CrewDutyWindow row : unavailability.findWindowsByCrewIds(batch, proposedWindow.start(), proposedWindow.end())) {
                        unavailableByCrew.computeIfAbsent(row.crewId(), ignored -> new ArrayList<>()).add(row.window());
                    }
                }
            }

            List<CrewCandidateRecommendation> eligible = new ArrayList<>();
            List<CrewCandidateRecommendation> ineligible = new ArrayList<>();
            for (Crew member : candidates) {
                List<DutyWindow> existing = dutyByCrew.getOrDefault(member.getId(), List.of());
                List<DutyWindow> absent = unavailableByCrew.getOrDefault(member.getId(), List.of());
                List<QualificationValidity> held = qualByCrew.getOrDefault(member.getId(), List.of());
                EligibilityDecision decision = eligibility.evaluateWithData(
                        new AssignmentRequest(member.getId(), flightId, role),
                        member, flight, evaluatedAt, proposedWindow, existing, absent, held,
                        activeRoleCount, activeOnFlight.contains(member.getId()));
                DutyLoad existingLoad = proposedWindow == null ? null : calculator.assessExisting(proposedWindow, existing);
                CandidateCrewSummary summary = new CandidateCrewSummary(
                        member.getId(), member.getName(), member.getLicenseNo(),
                        member.getRole(), member.isActive(), member.getExperienceYears());
                if (decision.eligible()) {
                    eligible.add(new CrewCandidateRecommendation(summary, true, null,
                            decision.dutyWindow(), existingLoad, decision.dutyLoad(),
                            List.of(), null));
                } else {
                    String explanation = "Ineligible (" + decision.reasons().size() + " blocker"
                            + (decision.reasons().size() == 1 ? "" : "s") + "): "
                            + decision.reasons().getFirst().explanation();
                    ineligible.add(new CrewCandidateRecommendation(summary, false, null,
                            decision.dutyWindow(), existingLoad, decision.dutyLoad(),
                            decision.reasons(), explanation));
                }
            }

            eligible.sort(ELIGIBLE_ORDER);
            List<CrewCandidateRecommendation> rankedEligible = new ArrayList<>(eligible.size());
            for (int i = 0; i < eligible.size(); i++) {
                CrewCandidateRecommendation item = eligible.get(i);
                rankedEligible.add(new CrewCandidateRecommendation(
                        item.crew(), true, i + 1, item.dutyWindow(),
                        item.existingDutyLoad(), item.projectedDutyLoad(),
                        List.of(), eligibleExplanation(i + 1, item.existingDutyLoad())));
            }
            ineligible.sort(INELIGIBLE_ORDER);

            return new CandidateRecommendationsView(flightId, role, flight.getStatus(), evaluatedAt,
                    policy, SchedulingPolicy.NOTICE, rankedEligible.size(), ineligible.size(),
                    rankedEligible, ineligible);
        });
    }

    private DutyWindow computeProposedWindow(Flight flight) {
        try {
            return policy.dutyWindow(flight.getDepartureTime(), flight.getArrivalTime());
        } catch (DateTimeException | ArithmeticException | IllegalArgumentException exception) {
            return null;
        }
    }

    static String eligibleExplanation(int rank, DutyLoad existingLoad) {
        return "Rank " + rank + " eligible candidate by existing scheduled duty load: "
                + "7d " + format(existingLoad.maximumRolling7Days())
                + ", 24h " + format(existingLoad.maximumRolling24Hours())
                + ", UTC day " + format(existingLoad.maximumUtcDay())
                + " (tie-break: crew ID ascending).";
    }

    static String format(Duration duration) {
        long totalMinutes = duration.toMinutes();
        long hours = totalMinutes / 60;
        long minutes = totalMinutes % 60;
        if (hours == 0 && minutes == 0) {
            return "0m";
        }
        if (minutes == 0) {
            return hours + "h";
        }
        if (hours == 0) {
            return minutes + "m";
        }
        return hours + "h " + minutes + "m";
    }
}
