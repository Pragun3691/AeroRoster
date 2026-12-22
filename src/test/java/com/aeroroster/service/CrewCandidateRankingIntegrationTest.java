package com.aeroroster.service;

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
