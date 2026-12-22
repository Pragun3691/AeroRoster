package com.aeroroster.service;

import com.aeroroster.domain.scheduling.SchedulingPolicy;
import com.aeroroster.domain.scheduling.SchedulingReasonCode;
import com.aeroroster.persistence.entity.CrewRole;
import com.aeroroster.persistence.entity.FlightStatus;
import com.aeroroster.persistence.repository.AircraftTypeRepository;
import com.aeroroster.persistence.repository.AirportRepository;
import com.aeroroster.persistence.repository.CrewRepository;
import com.aeroroster.persistence.repository.QualificationRepository;
import com.aeroroster.service.dto.*;
import com.aeroroster.support.FixedClockConfiguration;
import com.aeroroster.support.PostgresTest;
import jakarta.persistence.EntityManagerFactory;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.*;

@PostgresTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(FixedClockConfiguration.class)
class CrewCandidateRankingIntegrationTest {
    @Value("${local.server.port}") int port;
    @Autowired CrewCandidateRankingService ranking;
    @Autowired CrewEligibilityService eligibility;
    @Autowired DutyAssignmentService duties;
    @Autowired CrewService crewService;
    @Autowired AircraftService aircraftService;
    @Autowired FlightService flightService;
    @Autowired QualificationService qualificationService;
    @Autowired CrewUnavailabilityService unavailabilityService;
    @Autowired AircraftTypeRepository types;
    @Autowired AirportRepository airports;
    @Autowired QualificationRepository qualifications;
    @Autowired CrewRepository crewRepository;
    @Autowired EntityManagerFactory emf;
    @Autowired JdbcTemplate jdbc;
    @Autowired JsonMapper json;

    @Test
    @Transactional
    void ranksEligibleByExistingWorkloadMatchesEligibilityAndWritesNothing() {
        String tag = UUID.randomUUID().toString().substring(0, 8);
        Long typeId = types.findByModel("Airbus A320").orElseThrow().getId();
        Long pilotQual = qualifications.findByAircraftTypeIdAndRequiredRole(typeId, CrewRole.PILOT).orElseThrow().getId();
        Long del = airports.findByIataCode("DEL").orElseThrow().getId();
        Long bom = airports.findByIataCode("BOM").orElseThrow().getId();
        AircraftView plane = aircraftService.register(new AircraftRequest("RK-" + tag, typeId));
        AircraftView plane2 = aircraftService.register(new AircraftRequest("R2-" + tag, typeId));

        // Create target flight in the future relative to FixedClockConfiguration (2026-11-18T12:00:00Z).
        FlightView target = flightService.create(new FlightRequest("RK-TGT-" + tag.substring(0, 4), del, bom, plane.id(),
                Instant.parse("2026-12-20T08:00:00Z"), Instant.parse("2026-12-20T10:00:00Z")));

        CrewView busyPilot = crewService.create(new CrewRequest("Busy Pilot", CrewRole.PILOT, "RK-B-" + tag, 10, "9000000001"));
        CrewView freshPilot = crewService.create(new CrewRequest("Fresh Pilot", CrewRole.PILOT, "RK-F-" + tag, 4, "9000000002"));
        CrewView unqualPilot = crewService.create(new CrewRequest("Unqual Pilot", CrewRole.PILOT, "RK-U-" + tag, 8, "9000000003"));
        qualificationService.grant(busyPilot.id(), new QualificationGrantRequest(pilotQual, LocalDate.of(2027, 12, 31)));
        qualificationService.grant(freshPilot.id(), new QualificationGrantRequest(pilotQual, LocalDate.of(2027, 12, 31)));

        FlightView prior = flightService.create(new FlightRequest("RK-PRI-" + tag.substring(0, 4), del, bom, plane2.id(),
                Instant.parse("2026-12-18T05:00:00Z"), Instant.parse("2026-12-18T07:00:00Z")));
        duties.assign(new AssignmentRequest(busyPilot.id(), prior.id(), CrewRole.PILOT));

        int assignmentsBefore = jdbc.queryForObject("select count(*) from duty_assignment", Integer.class);
        int auditsBefore = jdbc.queryForObject("select count(*) from flight_audit", Integer.class);

        CandidateRecommendationsView view = ranking.rankForFlight(target.id(), CrewRole.PILOT);

        assertEquals(target.id(), view.flightId());
        assertEquals(CrewRole.PILOT, view.role());
        assertEquals(FlightStatus.SCHEDULED, view.flightStatus());
        assertEquals(Instant.parse("2026-11-18T12:00:00Z"), view.evaluatedAt());
        assertEquals(assignmentsBefore, jdbc.queryForObject("select count(*) from duty_assignment", Integer.class));
        assertEquals(auditsBefore, jdbc.queryForObject("select count(*) from flight_audit", Integer.class));

        // Eligible candidates are ranked with freshPilot strictly ahead of busyPilot.
        List<Long> eligibleIds = view.eligibleCandidates().stream().map(r -> r.crew().crewId()).toList();
        int freshIdx = eligibleIds.indexOf(freshPilot.id());
        int busyIdx = eligibleIds.indexOf(busyPilot.id());
        assertTrue(freshIdx >= 0 && busyIdx > freshIdx, "Fresh pilot must rank ahead of busy pilot");

        CrewCandidateRecommendation freshRec = view.eligibleCandidates().get(freshIdx);
        assertEquals(freshIdx + 1, freshRec.rank());
        assertEquals(Duration.ZERO, freshRec.existingDutyLoad().maximumRolling7Days());
        assertTrue(freshRec.projectedDutyLoad().maximumRolling7Days().compareTo(Duration.ZERO) > 0);

        CrewCandidateRecommendation busyRec = view.eligibleCandidates().get(busyIdx);
        assertEquals(Duration.ofMinutes(210), busyRec.existingDutyLoad().maximumRolling7Days());
        assertEquals(Duration.ofMinutes(420), busyRec.projectedDutyLoad().maximumRolling7Days());

        // Consistency with single-crew authoritative eligibility check at the exact same Clock instant.
        for (CrewCandidateRecommendation rec : view.eligibleCandidates()) {
            EligibilityDecision single = eligibility.check(new AssignmentRequest(rec.crew().crewId(), target.id(), CrewRole.PILOT));
            assertTrue(single.eligible());
            assertEquals(single.dutyLoad(), rec.projectedDutyLoad());
        }
        CrewCandidateRecommendation unqualRec = view.ineligibleCandidates().stream()
                .filter(r -> r.crew().crewId().equals(unqualPilot.id())).findFirst().orElseThrow();
        assertNull(unqualRec.rank());
        assertTrue(unqualRec.reasons().stream().anyMatch(r -> r.code() == SchedulingReasonCode.MISSING_QUALIFICATION));
    }

    @Test
    @Transactional
    void handlesDepartedFlightAndFilledCockpitRoleAndDuplicateAssignment() {
        String tag = UUID.randomUUID().toString().substring(0, 8);
        Long typeId = types.findByModel("Airbus A320").orElseThrow().getId();
        Long pilotQual = qualifications.findByAircraftTypeIdAndRequiredRole(typeId, CrewRole.PILOT).orElseThrow().getId();
        Long del = airports.findByIataCode("DEL").orElseThrow().getId();
        Long bom = airports.findByIataCode("BOM").orElseThrow().getId();
        AircraftView plane = aircraftService.register(new AircraftRequest("RB-" + tag, typeId));

        // Exact departure boundary == FixedClockConfiguration (2026-11-18T12:00:00Z).
        FlightView atDeparture = flightService.create(new FlightRequest("RB-NOW-" + tag.substring(0, 3), del, bom, plane.id(),
                Instant.parse("2026-11-18T12:00:00Z"), Instant.parse("2026-11-18T14:00:00Z")));
        CandidateRecommendationsView departedView = ranking.rankForFlight(atDeparture.id(), CrewRole.PILOT);
        assertEquals(0, departedView.eligibleCount());
        assertTrue(departedView.ineligibleCandidates().stream().allMatch(
                r -> r.reasons().stream().anyMatch(reason -> reason.code() == SchedulingReasonCode.FLIGHT_NOT_SCHEDULED)));

        // Filled cockpit role & duplicate active assignment.
        FlightView future = flightService.create(new FlightRequest("RB-FUT-" + tag.substring(0, 3), del, bom, plane.id(),
                Instant.parse("2026-12-22T08:00:00Z"), Instant.parse("2026-12-22T10:00:00Z")));
        CrewView pilot = crewService.create(new CrewRequest("Assigned Pilot", CrewRole.PILOT, "RB-P-" + tag, 6, "9000000009"));
        qualificationService.grant(pilot.id(), new QualificationGrantRequest(pilotQual, LocalDate.of(2027, 12, 31)));
        duties.assign(new AssignmentRequest(pilot.id(), future.id(), CrewRole.PILOT));

        CandidateRecommendationsView filledView = ranking.rankForFlight(future.id(), CrewRole.PILOT);
        assertEquals(0, filledView.eligibleCount());
        CrewCandidateRecommendation assignedRec = filledView.ineligibleCandidates().stream()
                .filter(r -> r.crew().crewId().equals(pilot.id())).findFirst().orElseThrow();
        assertTrue(assignedRec.reasons().stream().anyMatch(r -> r.code() == SchedulingReasonCode.FLIGHT_ROLE_FILLED));
        assertTrue(assignedRec.reasons().stream().anyMatch(r -> r.code() == SchedulingReasonCode.DUPLICATE_ACTIVE_ASSIGNMENT));
    }

    @Test
    @Transactional
    void fullEligibilityParityMatrixAndInactiveExclusionAndEmptyPool() {
        String tag = UUID.randomUUID().toString().substring(0, 8);
        Long typeId = types.findByModel("Airbus A320").orElseThrow().getId();
        Long pilotQual = qualifications.findByAircraftTypeIdAndRequiredRole(typeId, CrewRole.PILOT).orElseThrow().getId();
        Long copilotQual = qualifications.findByAircraftTypeIdAndRequiredRole(typeId, CrewRole.COPILOT).orElseThrow().getId();
        Long cabinQual = qualifications.findByAircraftTypeIdAndRequiredRole(typeId, CrewRole.CABIN_CREW).orElseThrow().getId();
        Long del = airports.findByIataCode("DEL").orElseThrow().getId();
        Long bom = airports.findByIataCode("BOM").orElseThrow().getId();
        AircraftView p1 = aircraftService.register(new AircraftRequest("PM1-" + tag, typeId));
        AircraftView p2 = aircraftService.register(new AircraftRequest("PM2-" + tag, typeId));
        AircraftView p3 = aircraftService.register(new AircraftRequest("PM3-" + tag, typeId));

        // Target flight: 2026-12-20T08:00Z to 10:00Z (duty window: 07:00Z to 10:30Z, 3h30m).
        FlightView target = flightService.create(new FlightRequest("PM-TGT-" + tag.substring(0, 3), del, bom, p1.id(),
                Instant.parse("2026-12-20T08:00:00Z"), Instant.parse("2026-12-20T10:00:00Z")));

        // 1. Valid pilot with qualification expiring on exact arrival UTC date (boundary valid).
        CrewView boundaryPilot = crewService.create(new CrewRequest("Boundary Pilot", CrewRole.PILOT, "PM-BP-" + tag, 7, "9100000001"));
        qualificationService.grant(boundaryPilot.id(), new QualificationGrantRequest(pilotQual, LocalDate.of(2026, 12, 20)));

        // 2. Pilot with expired qualification.
        CrewView expiredPilot = crewService.create(new CrewRequest("Expired Pilot", CrewRole.PILOT, "PM-EP-" + tag, 7, "9100000002"));
        qualificationService.grant(expiredPilot.id(), new QualificationGrantRequest(pilotQual, LocalDate.of(2026, 12, 19)));

        // 3. Inactive pilot (must be excluded from ranking, still rejected by single-crew check).
        CrewView inactivePilot = crewService.create(new CrewRequest("Inactive Pilot", CrewRole.PILOT, "PM-IP-" + tag, 7, "9100000003"));
        qualificationService.grant(inactivePilot.id(), new QualificationGrantRequest(pilotQual, LocalDate.of(2027, 12, 31)));
        crewService.setActive(inactivePilot.id(), false);

        // 4. Pilot unavailable overlapping proposed duty window vs touching boundary.
        CrewView unavailPilot = crewService.create(new CrewRequest("Unavail Pilot", CrewRole.PILOT, "PM-UP-" + tag, 7, "9100000004"));
        qualificationService.grant(unavailPilot.id(), new QualificationGrantRequest(pilotQual, LocalDate.of(2027, 12, 31)));
        unavailabilityService.add(unavailPilot.id(), new UnavailabilityRequest(
                Instant.parse("2026-12-20T07:30:00Z"), Instant.parse("2026-12-20T09:00:00Z"), "Approved leave"));

        CrewView touchingUnavailPilot = crewService.create(new CrewRequest("Touching Unavail", CrewRole.PILOT, "PM-TU-" + tag, 7, "9100000005"));
        qualificationService.grant(touchingUnavailPilot.id(), new QualificationGrantRequest(pilotQual, LocalDate.of(2027, 12, 31)));
        // Ends exactly at duty start 07:00Z (half-open boundary -> no conflict).
        unavailabilityService.add(touchingUnavailPilot.id(), new UnavailabilityRequest(
                Instant.parse("2026-12-20T05:00:00Z"), Instant.parse("2026-12-20T07:00:00Z"), "Simulator"));

        // 5. Pilot with overlapping assignment.
        CrewView overlapPilot = crewService.create(new CrewRequest("Overlap Pilot", CrewRole.PILOT, "PM-OP-" + tag, 7, "9100000006"));
        qualificationService.grant(overlapPilot.id(), new QualificationGrantRequest(pilotQual, LocalDate.of(2027, 12, 31)));
        FlightView overlapFlight = flightService.create(new FlightRequest("PM-OV-" + tag.substring(0, 3), del, bom, p2.id(),
                Instant.parse("2026-12-20T09:00:00Z"), Instant.parse("2026-12-20T11:00:00Z")));
        duties.assign(new AssignmentRequest(overlapPilot.id(), overlapFlight.id(), CrewRole.PILOT));

        // 6. Pilot with minimum rest violation (< 10h gap after duty ending at 21:30Z on Dec 19 -> 9h30m rest before 07:00Z).
        CrewView restViolationPilot = crewService.create(new CrewRequest("Rest Pilot", CrewRole.PILOT, "PM-RP-" + tag, 7, "9100000007"));
        qualificationService.grant(restViolationPilot.id(), new QualificationGrantRequest(pilotQual, LocalDate.of(2027, 12, 31)));
        FlightView restFlight = flightService.create(new FlightRequest("PM-RF-" + tag.substring(0, 3), del, bom, p3.id(),
                Instant.parse("2026-12-19T19:00:00Z"), Instant.parse("2026-12-19T21:00:00Z")));
        duties.assign(new AssignmentRequest(restViolationPilot.id(), restFlight.id(), CrewRole.PILOT));

        // 7. Pilot with exact 10h rest boundary (duty ends 21:00Z on Dec 19 -> 10h00m before 07:00Z).
        CrewView restBoundaryPilot = crewService.create(new CrewRequest("Rest OK Pilot", CrewRole.PILOT, "PM-RB-" + tag, 7, "9100000008"));
        qualificationService.grant(restBoundaryPilot.id(), new QualificationGrantRequest(pilotQual, LocalDate.of(2027, 12, 31)));
        AircraftView p4 = aircraftService.register(new AircraftRequest("PM4-" + tag, typeId));
        FlightView restOkFlight = flightService.create(new FlightRequest("PM-RO-" + tag.substring(0, 3), del, bom, p4.id(),
                Instant.parse("2026-12-19T18:30:00Z"), Instant.parse("2026-12-19T20:30:00Z")));
        duties.assign(new AssignmentRequest(restBoundaryPilot.id(), restOkFlight.id(), CrewRole.PILOT));

        // 8. Pilot with rolling 24h duty limit violation (8h existing duty in rolling 24h + 3.5h proposed > 10h cap).
        CrewView dutyLimitPilot = crewService.create(new CrewRequest("Limit Pilot", CrewRole.PILOT, "PM-LP-" + tag, 7, "9100000009"));
        qualificationService.grant(dutyLimitPilot.id(), new QualificationGrantRequest(pilotQual, LocalDate.of(2027, 12, 31)));
        AircraftView p5 = aircraftService.register(new AircraftRequest("PM5-" + tag, typeId));
        FlightView longFlight = flightService.create(new FlightRequest("PM-LF-" + tag.substring(0, 3), del, bom, p5.id(),
                Instant.parse("2026-12-19T14:00:00Z"), Instant.parse("2026-12-19T20:30:00Z")));
        duties.assign(new AssignmentRequest(dutyLimitPilot.id(), longFlight.id(), CrewRole.PILOT));

        // Assert full parity for PILOT.
        CandidateRecommendationsView pilotView = ranking.rankForFlight(target.id(), CrewRole.PILOT);
        assertFullParity(pilotView, target.id(), CrewRole.PILOT);
        assertTrue(pilotView.eligibleCandidates().stream().noneMatch(r -> r.crew().crewId().equals(inactivePilot.id())));
        assertTrue(pilotView.ineligibleCandidates().stream().noneMatch(r -> r.crew().crewId().equals(inactivePilot.id())));
        EligibilityDecision inactiveSingle = eligibility.check(new AssignmentRequest(inactivePilot.id(), target.id(), CrewRole.PILOT));
        assertFalse(inactiveSingle.eligible());
        assertTrue(inactiveSingle.reasons().stream().anyMatch(r -> r.code() == SchedulingReasonCode.CREW_INACTIVE));

        assertTrue(pilotView.eligibleCandidates().stream().anyMatch(r -> r.crew().crewId().equals(boundaryPilot.id())));
        assertTrue(pilotView.eligibleCandidates().stream().anyMatch(r -> r.crew().crewId().equals(touchingUnavailPilot.id())));
        assertTrue(pilotView.eligibleCandidates().stream().anyMatch(r -> r.crew().crewId().equals(restBoundaryPilot.id())));
        assertHasReason(pilotView, expiredPilot.id(), SchedulingReasonCode.QUALIFICATION_EXPIRED);
        assertHasReason(pilotView, unavailPilot.id(), SchedulingReasonCode.CREW_UNAVAILABLE);
        assertHasReason(pilotView, overlapPilot.id(), SchedulingReasonCode.CREW_TIME_CONFLICT);
        assertHasReason(pilotView, restViolationPilot.id(), SchedulingReasonCode.INSUFFICIENT_REST);
        assertHasReason(pilotView, dutyLimitPilot.id(), SchedulingReasonCode.ROLLING_24_HOUR_LIMIT);

        // 9. COPILOT role (filled cockpit role) & CABIN_CREW role (allows multiple).
        CrewView copilot = crewService.create(new CrewRequest("Copilot One", CrewRole.COPILOT, "PM-CP-" + tag, 5, "9100000010"));
        qualificationService.grant(copilot.id(), new QualificationGrantRequest(copilotQual, LocalDate.of(2027, 12, 31)));
        duties.assign(new AssignmentRequest(copilot.id(), target.id(), CrewRole.COPILOT));
        assertFullParity(ranking.rankForFlight(target.id(), CrewRole.COPILOT), target.id(), CrewRole.COPILOT);

        CrewView cabin1 = crewService.create(new CrewRequest("Cabin One", CrewRole.CABIN_CREW, "PM-C1-" + tag, 3, "9100000011"));
        CrewView cabin2 = crewService.create(new CrewRequest("Cabin Two", CrewRole.CABIN_CREW, "PM-C2-" + tag, 3, "9100000012"));
        qualificationService.grant(cabin1.id(), new QualificationGrantRequest(cabinQual, LocalDate.of(2027, 12, 31)));
        qualificationService.grant(cabin2.id(), new QualificationGrantRequest(cabinQual, LocalDate.of(2027, 12, 31)));
        duties.assign(new AssignmentRequest(cabin1.id(), target.id(), CrewRole.CABIN_CREW));
        CandidateRecommendationsView cabinView = ranking.rankForFlight(target.id(), CrewRole.CABIN_CREW);
        assertFullParity(cabinView, target.id(), CrewRole.CABIN_CREW);
        assertTrue(cabinView.eligibleCandidates().stream().anyMatch(r -> r.crew().crewId().equals(cabin2.id())));
        assertHasReason(cabinView, cabin1.id(), SchedulingReasonCode.DUPLICATE_ACTIVE_ASSIGNMENT);

        // 10. Terminal (CANCELLED and COMPLETED) flights.
        FlightView cancelled = flightService.create(new FlightRequest("PM-CN-" + tag.substring(0, 3), del, bom, p2.id(),
                Instant.parse("2026-12-23T08:00:00Z"), Instant.parse("2026-12-23T10:00:00Z")));
        flightService.cancel(cancelled.id());
        assertFullParity(ranking.rankForFlight(cancelled.id(), CrewRole.PILOT), cancelled.id(), CrewRole.PILOT);

        FlightView completed = flightService.create(new FlightRequest("PM-CM-" + tag.substring(0, 3), del, bom, p3.id(),
                Instant.parse("2026-11-18T08:00:00Z"), Instant.parse("2026-11-18T10:00:00Z")));
        flightService.changeStatus(completed.id(), FlightStatus.COMPLETED);
        assertFullParity(ranking.rankForFlight(completed.id(), CrewRole.PILOT), completed.id(), CrewRole.PILOT);

        // 11. Empty active candidate set (rolled back at end of @Transactional test).
        jdbc.update("update crew set active = false where role = 'COPILOT'");
        CandidateRecommendationsView emptyView = ranking.rankForFlight(target.id(), CrewRole.COPILOT);
        assertEquals(0, emptyView.eligibleCount());
        assertEquals(0, emptyView.ineligibleCount());
        assertTrue(emptyView.eligibleCandidates().isEmpty());
        assertTrue(emptyView.ineligibleCandidates().isEmpty());
    }

    private void assertFullParity(CandidateRecommendationsView view, Long flightId, CrewRole role) {
        assertEquals(SchedulingPolicy.NOTICE, view.policyNotice());
        List<CrewCandidateRecommendation> all = new java.util.ArrayList<>(view.eligibleCandidates());
        all.addAll(view.ineligibleCandidates());
        for (CrewCandidateRecommendation rec : all) {
            EligibilityDecision single = eligibility.check(new AssignmentRequest(rec.crew().crewId(), flightId, role));
            assertEquals(single.eligible(), rec.eligible(), "eligible mismatch for crew " + rec.crew().crewId());
            assertEquals(single.dutyWindow(), rec.dutyWindow(), "dutyWindow mismatch for crew " + rec.crew().crewId());
            assertEquals(single.dutyLoad(), rec.projectedDutyLoad(), "projectedDutyLoad mismatch for crew " + rec.crew().crewId());
            assertEquals(single.policyNotice(), view.policyNotice(), "policyNotice mismatch");
            assertEquals(single.reasons(), rec.reasons(), "reasons mismatch for crew " + rec.crew().crewId());
        }
    }

    private void assertHasReason(CandidateRecommendationsView view, Long crewId, SchedulingReasonCode code) {
        CrewCandidateRecommendation rec = view.ineligibleCandidates().stream()
                .filter(r -> r.crew().crewId().equals(crewId)).findFirst().orElseThrow();
        assertTrue(rec.reasons().stream().anyMatch(r -> r.code() == code),
                "Expected reason " + code + " for crew " + crewId + ", got " + rec.reasons());
    }

    @Test
    @Transactional
    void sqlQueryCountRemainsFlatAsCandidatePoolGrows() {
        Statistics stats = emf.unwrap(SessionFactory.class).getStatistics();
        stats.setStatisticsEnabled(true);
        Long flightId = jdbc.queryForObject("select min(id) from flight", Long.class);

        // Warm up once so Flight/Aircraft/AircraftType caching does not skew the small-vs-larger delta.
        ranking.rankForFlight(flightId, CrewRole.PILOT);

        stats.clear();
        CandidateRecommendationsView small = ranking.rankForFlight(flightId, CrewRole.PILOT);
        long smallQueries = stats.getPrepareStatementCount();

        String tag = UUID.randomUUID().toString().substring(0, 6);
        for (int i = 0; i < 12; i++) {
            crewService.create(new CrewRequest("Scale Pilot " + i, CrewRole.PILOT, "SC-" + tag + "-" + i, 5, "9000000000"));
        }

        stats.clear();
        CandidateRecommendationsView larger = ranking.rankForFlight(flightId, CrewRole.PILOT);
        long largerQueries = stats.getPrepareStatementCount();

        System.out.println("RANKING_QUERY_MEASURE: smallPool="
                + (small.eligibleCount() + small.ineligibleCount()) + " queries=" + smallQueries
                + ", largerPool=" + (larger.eligibleCount() + larger.ineligibleCount()) + " queries=" + largerQueries);
        assertTrue(larger.eligibleCount() + larger.ineligibleCount() >= 15);
        assertEquals(smallQueries, largerQueries,
                "Expected constant O(1) SQL query count without N+1 (small=" + smallQueries + ", larger=" + largerQueries + ")");
        assertTrue(largerQueries <= 10, "Expected <= 10 prepared statements, got " + largerQueries);
    }

    @Test
    void httpEndpointReturns200WithoutContactInfoAnd400And404() throws Exception {
        Long flightId = jdbc.queryForObject("select min(id) from flight", Long.class);
        try (HttpClient client = HttpClient.newHttpClient()) {
            HttpResponse<String> ok = client.send(HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + port + "/api/v1/flights/" + flightId + "/candidates?role=PILOT"))
                    .GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, ok.statusCode());
            JsonNode body = json.readTree(ok.body());
            assertEquals(flightId.longValue(), body.get("flightId").asLong());
            assertEquals("PILOT", body.get("role").asString());
            assertFalse(ok.body().contains("contactNo"), "Must not expose crew contact details");

            HttpResponse<String> badRole = client.send(HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + port + "/api/v1/flights/" + flightId + "/candidates?role=INVALID"))
                    .GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(400, badRole.statusCode());

            HttpResponse<String> missingRole = client.send(HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + port + "/api/v1/flights/" + flightId + "/candidates"))
                    .GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(400, missingRole.statusCode());

            HttpResponse<String> notFound = client.send(HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + port + "/api/v1/flights/99999999/candidates?role=PILOT"))
                    .GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(404, notFound.statusCode());
        }
    }
}
