package com.aeroroster.service;

import com.aeroroster.domain.scheduling.SchedulingReasonCode;
import com.aeroroster.persistence.entity.AssignmentStatus;
import com.aeroroster.persistence.entity.CrewRole;
import com.aeroroster.persistence.entity.FlightStatus;
import com.aeroroster.persistence.repository.AircraftTypeRepository;
import com.aeroroster.persistence.repository.AirportRepository;
import com.aeroroster.persistence.repository.QualificationRepository;
import com.aeroroster.service.dto.*;
import com.aeroroster.service.exception.BatchAssignmentRejectedException;
import com.aeroroster.service.exception.BusinessConflictException;
import com.aeroroster.service.exception.InvalidInputException;
import com.aeroroster.service.exception.ResourceNotFoundException;
import com.aeroroster.service.exception.StaleVersionException;
import com.aeroroster.support.FixedClockConfiguration;
import com.aeroroster.support.PostgresTest;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.*;

@PostgresTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(FixedClockConfiguration.class)
class BatchAssignmentIntegrationTest {
    @Value("${local.server.port}") int port;
    @Autowired DutyAssignmentService duties;
    @Autowired CrewService crewService;
    @Autowired AircraftService aircraftService;
    @Autowired FlightService flightService;
    @Autowired QualificationService qualificationService;
    @Autowired CrewUnavailabilityService unavailabilityService;
    @Autowired AircraftTypeRepository types;
    @Autowired AirportRepository airports;
    @Autowired QualificationRepository qualifications;
    @Autowired DataSource dataSource;
    @Autowired JdbcTemplate jdbc;
    @Autowired JsonMapper json;

    private record Fixture(FlightView flight, CrewView pilot, CrewView copilot, CrewView cabin1, CrewView cabin2,
                           CrewView unqualCabin, Long typeId, Long del, Long bom, AircraftView plane) {}

    private Fixture createFixture() {
        String tag = UUID.randomUUID().toString().substring(0, 8);
        Long typeId = types.findByModel("Airbus A320").orElseThrow().getId();
        Long pilotQual = qualifications.findByAircraftTypeIdAndRequiredRole(typeId, CrewRole.PILOT).orElseThrow().getId();
        Long copilotQual = qualifications.findByAircraftTypeIdAndRequiredRole(typeId, CrewRole.COPILOT).orElseThrow().getId();
        Long cabinQual = qualifications.findByAircraftTypeIdAndRequiredRole(typeId, CrewRole.CABIN_CREW).orElseThrow().getId();
        Long del = airports.findByIataCode("DEL").orElseThrow().getId();
        Long bom = airports.findByIataCode("BOM").orElseThrow().getId();
        AircraftView plane = aircraftService.register(new AircraftRequest("BT-" + tag, typeId));
        FlightView flight = flightService.create(new FlightRequest("BT-" + tag.substring(0, 5), del, bom, plane.id(),
                Instant.parse("2026-12-25T08:00:00Z"), Instant.parse("2026-12-25T10:00:00Z")));

        CrewView pilot = crewService.create(new CrewRequest("Batch Pilot", CrewRole.PILOT, "BTP-" + tag, 8, "9200000001"));
        CrewView copilot = crewService.create(new CrewRequest("Batch Copilot", CrewRole.COPILOT, "BTC-" + tag, 5, "9200000002"));
        CrewView cabin1 = crewService.create(new CrewRequest("Batch Cabin 1", CrewRole.CABIN_CREW, "BTF1-" + tag, 3, "9200000003"));
        CrewView cabin2 = crewService.create(new CrewRequest("Batch Cabin 2", CrewRole.CABIN_CREW, "BTF2-" + tag, 4, "9200000004"));
        CrewView unqualCabin = crewService.create(new CrewRequest("Unqual Cabin", CrewRole.CABIN_CREW, "BTU-" + tag, 2, "9200000005"));

        qualificationService.grant(pilot.id(), new QualificationGrantRequest(pilotQual, LocalDate.of(2027, 12, 31)));
        qualificationService.grant(copilot.id(), new QualificationGrantRequest(copilotQual, LocalDate.of(2027, 12, 31)));
        qualificationService.grant(cabin1.id(), new QualificationGrantRequest(cabinQual, LocalDate.of(2027, 12, 31)));
        qualificationService.grant(cabin2.id(), new QualificationGrantRequest(cabinQual, LocalDate.of(2027, 12, 31)));
        return new Fixture(flight, pilot, copilot, cabin1, cabin2, unqualCabin, typeId, del, bom, plane);
    }

    @Test
    @Transactional
    void commitsPartialAndFullBatchInRequestOrderAndFlightVersionDoesNotIncrement() {
        Fixture f = createFixture();
        long initialFlightVersion = f.flight().version();

        // Partial staffing (PILOT + CABIN_CREW) is allowed; coverage accurately reflects remaining vacancies.
        BatchAssignmentResult partial = duties.assignBatch(f.flight().id(),
                new BatchAssignmentRequest(List.of(
                        new BatchAssignmentItemRequest(f.pilot().id(), CrewRole.PILOT),
                        new BatchAssignmentItemRequest(f.cabin1().id(), CrewRole.CABIN_CREW))),
                new ExpectedVersion(f.flight().id(), initialFlightVersion));

        assertEquals(2, partial.assignments().size());
        assertEquals(List.of(f.pilot().id(), f.cabin1().id()),
                partial.assignments().stream().map(AssignmentView::crewId).toList());
        assertFalse(partial.coverage().minimumStaffingSatisfied());
        // Documented behavior: assignment writes do not increment flight.version.
        assertEquals(initialFlightVersion, flightService.get(f.flight().id()).version());

        // Fill remaining vacant positions using the same flight version (still valid because flight entity did not change).
        BatchAssignmentResult rest = duties.assignBatch(f.flight().id(),
                new BatchAssignmentRequest(List.of(
                        new BatchAssignmentItemRequest(f.copilot().id(), CrewRole.COPILOT),
                        new BatchAssignmentItemRequest(f.cabin2().id(), CrewRole.CABIN_CREW))),
                new ExpectedVersion(f.flight().id(), initialFlightVersion));

        assertEquals(2, rest.assignments().size());
        assertTrue(rest.coverage().minimumStaffingSatisfied());
    }

    @Test
    @Transactional
    void rollsBackEntireBatchWhenFinalItemIsInvalidAndReportsAllFailures() {
        Fixture f = createFixture();
        int before = jdbc.queryForObject("select count(*) from duty_assignment where flight_id = ?",
                Integer.class, f.flight().id());

        BatchAssignmentRejectedException ex = assertThrows(BatchAssignmentRejectedException.class,
                () -> duties.assignBatch(f.flight().id(),
                        new BatchAssignmentRequest(List.of(
                                new BatchAssignmentItemRequest(f.pilot().id(), CrewRole.PILOT),
                                new BatchAssignmentItemRequest(f.copilot().id(), CrewRole.COPILOT),
                                new BatchAssignmentItemRequest(f.unqualCabin().id(), CrewRole.CABIN_CREW))),
                        new ExpectedVersion(f.flight().id(), f.flight().version())));

        assertEquals(1, ex.getFailures().size());
        assertEquals(2, ex.getFailures().getFirst().index());
        assertEquals(f.unqualCabin().id(), ex.getFailures().getFirst().crewId());
        assertEquals(before, jdbc.queryForObject("select count(*) from duty_assignment where flight_id = ?",
                Integer.class, f.flight().id()));
    }

    @Test
    @Transactional
    void collectsMultipleFailuresInStableRequestOrderWithZeroWrites() {
        Fixture f = createFixture();
        String tag = UUID.randomUUID().toString().substring(0, 8);
        CrewView unqualPilot = crewService.create(new CrewRequest("No Qual Pilot", CrewRole.PILOT, "BTNP-" + tag, 6, "9200000077"));

        BatchAssignmentRejectedException ex = assertThrows(BatchAssignmentRejectedException.class,
                () -> duties.assignBatch(f.flight().id(),
                        new BatchAssignmentRequest(List.of(
                                new BatchAssignmentItemRequest(unqualPilot.id(), CrewRole.PILOT),
                                new BatchAssignmentItemRequest(f.copilot().id(), CrewRole.COPILOT),
                                new BatchAssignmentItemRequest(f.unqualCabin().id(), CrewRole.CABIN_CREW))),
                        new ExpectedVersion(f.flight().id(), f.flight().version())));

        assertEquals(List.of(0, 2), ex.getFailures().stream().map(BatchAssignmentRejectedException.ItemFailure::index).toList());
        assertEquals(List.of(unqualPilot.id(), f.unqualCabin().id()),
                ex.getFailures().stream().map(BatchAssignmentRejectedException.ItemFailure::crewId).toList());
        assertEquals(0, jdbc.queryForObject("select count(*) from duty_assignment where flight_id = ?",
                Integer.class, f.flight().id()));
    }

    @Test
    void rollsBackFirstInsertedRowWhenDatabaseConstraintFailsOnSecondRow() throws Exception {
        Fixture f = createFixture();
        String fn = "t04b_fail_second_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        String trg = "trg_" + fn;
        try {
            jdbc.execute("create function " + fn + "() returns trigger as $$ begin "
                    + "if new.flight_id = " + f.flight().id() + " and new.assigned_role = 'COPILOT' then "
                    + "raise exception 'simulated constraint violation on second row' using errcode = '23514'; "
                    + "end if; return new; end; $$ language plpgsql");
            jdbc.execute("create trigger " + trg + " before insert on duty_assignment "
                    + "for each row execute function " + fn + "()");

            BusinessConflictException ex = assertThrows(BusinessConflictException.class,
                    () -> duties.assignBatch(f.flight().id(),
                            new BatchAssignmentRequest(List.of(
                                    new BatchAssignmentItemRequest(f.pilot().id(), CrewRole.PILOT),
                                    new BatchAssignmentItemRequest(f.copilot().id(), CrewRole.COPILOT))),
                            new ExpectedVersion(f.flight().id(), f.flight().version())));
            assertFalse(ex instanceof BatchAssignmentRejectedException,
                    "Expected mid-flush DB constraint failure, not pre-write eligibility rejection");

            boolean found23514 = false;
            for (Throwable cause = ex; cause != null; cause = cause.getCause()) {
                if (cause instanceof SQLException sql
                        && "23514".equals(sql.getSQLState())
                        && sql.getMessage().contains("simulated constraint violation on second row")) {
                    found23514 = true;
                    break;
                }
            }
            assertTrue(found23514, "Expected SQLSTATE 23514 with test trigger message in cause chain");

            // Confirm zero rows persisted from a brand-new independent JDBC connection.
            try (Connection fresh = dataSource.getConnection();
                 PreparedStatement ps = fresh.prepareStatement("select count(*) from duty_assignment where flight_id = ?")) {
                ps.setLong(1, f.flight().id());
                try (ResultSet rs = ps.executeQuery()) {
                    assertTrue(rs.next());
                    assertEquals(0, rs.getInt(1), "First row (PILOT) must have been rolled back");
                }
            }
        } finally {
            jdbc.execute("drop trigger if exists " + trg + " on duty_assignment");
            jdbc.execute("drop function if exists " + fn + "()");
            jdbc.update("delete from duty_assignment where flight_id = ?", f.flight().id());
            jdbc.update("delete from flight where id = ?", f.flight().id());
            jdbc.update("delete from flight_audit where flight_id = ? and flight_number = ?",
                    f.flight().id(), f.flight().flightNumber());
            jdbc.update("delete from crew_qualification where crew_id in (?, ?, ?, ?, ?)",
                    f.pilot().id(), f.copilot().id(), f.cabin1().id(), f.cabin2().id(), f.unqualCabin().id());
            jdbc.update("delete from crew where id in (?, ?, ?, ?, ?)",
                    f.pilot().id(), f.copilot().id(), f.cabin1().id(), f.cabin2().id(), f.unqualCabin().id());
            jdbc.update("delete from aircraft where id = ?", f.plane().id());
        }
    }

    @Test
    @Transactional
    void rejectsDuplicatesFilledCockpitRolesMissingResourcesStaleVersionAndLifecycleStates() {
        Fixture f = createFixture();
        ExpectedVersion ev = new ExpectedVersion(f.flight().id(), f.flight().version());

        // Duplicate crewId -> 400 InvalidInputException
        assertThrows(InvalidInputException.class, () -> duties.assignBatch(f.flight().id(),
                new BatchAssignmentRequest(List.of(
                        new BatchAssignmentItemRequest(f.cabin1().id(), CrewRole.CABIN_CREW),
                        new BatchAssignmentItemRequest(f.cabin1().id(), CrewRole.CABIN_CREW))), ev));

        // Duplicate cockpit role -> 400 InvalidInputException
        assertThrows(InvalidInputException.class, () -> duties.assignBatch(f.flight().id(),
                new BatchAssignmentRequest(List.of(
                        new BatchAssignmentItemRequest(f.pilot().id(), CrewRole.PILOT),
                        new BatchAssignmentItemRequest(f.copilot().id(), CrewRole.PILOT))), ev));

        // Missing crew -> 404 ResourceNotFoundException
        assertThrows(ResourceNotFoundException.class, () -> duties.assignBatch(f.flight().id(),
                new BatchAssignmentRequest(List.of(
                        new BatchAssignmentItemRequest(99999999L, CrewRole.PILOT))), ev));

        // Missing flight -> 404 ResourceNotFoundException
        assertThrows(ResourceNotFoundException.class, () -> duties.assignBatch(99999999L,
                new BatchAssignmentRequest(List.of(
                        new BatchAssignmentItemRequest(f.pilot().id(), CrewRole.PILOT))),
                new ExpectedVersion(99999999L, 0)));

        // Stale flight version -> 409 StaleVersionException
        assertThrows(StaleVersionException.class, () -> duties.assignBatch(f.flight().id(),
                new BatchAssignmentRequest(List.of(
                        new BatchAssignmentItemRequest(f.pilot().id(), CrewRole.PILOT))),
                new ExpectedVersion(f.flight().id(), f.flight().version() + 99)));

        // Existing filled cockpit role -> structured rejection without persisting cabin1
        duties.assign(new AssignmentRequest(f.pilot().id(), f.flight().id(), CrewRole.PILOT));
        assertThrows(BatchAssignmentRejectedException.class, () -> duties.assignBatch(f.flight().id(),
                new BatchAssignmentRequest(List.of(
                        new BatchAssignmentItemRequest(f.cabin1().id(), CrewRole.CABIN_CREW),
                        new BatchAssignmentItemRequest(f.pilot().id(), CrewRole.PILOT))), ev));
        assertEquals(1, jdbc.queryForObject("select count(*) from duty_assignment where flight_id = ? and status = 'ACTIVE'",
                Integer.class, f.flight().id()));

        // Departed flight -> rejected
        FlightView departed = flightService.create(new FlightRequest("BT-D-" + UUID.randomUUID().toString().substring(0, 4),
                f.del(), f.bom(), f.plane().id(),
                Instant.parse("2026-11-18T12:00:00Z"), Instant.parse("2026-11-18T14:00:00Z")));
        assertThrows(BatchAssignmentRejectedException.class, () -> duties.assignBatch(departed.id(),
                new BatchAssignmentRequest(List.of(new BatchAssignmentItemRequest(f.copilot().id(), CrewRole.COPILOT))),
                new ExpectedVersion(departed.id(), departed.version())));

        // Cancelled flight -> rejected
        FlightView cancelled = flightService.create(new FlightRequest("BT-X-" + UUID.randomUUID().toString().substring(0, 4),
                f.del(), f.bom(), f.plane().id(),
                Instant.parse("2026-12-26T08:00:00Z"), Instant.parse("2026-12-26T10:00:00Z")));
        FlightView cancelledNow = flightService.cancel(cancelled.id());
        assertThrows(BatchAssignmentRejectedException.class, () -> duties.assignBatch(cancelledNow.id(),
                new BatchAssignmentRequest(List.of(new BatchAssignmentItemRequest(f.copilot().id(), CrewRole.COPILOT))),
                new ExpectedVersion(cancelledNow.id(), cancelledNow.version())));

        // Completed flight -> rejected
        FlightView completed = flightService.create(new FlightRequest("BT-M-" + UUID.randomUUID().toString().substring(0, 4),
                f.del(), f.bom(), f.plane().id(),
                Instant.parse("2026-11-18T08:00:00Z"), Instant.parse("2026-11-18T10:00:00Z")));
        FlightView completedNow = flightService.changeStatus(completed.id(), FlightStatus.COMPLETED);
        assertThrows(BatchAssignmentRejectedException.class, () -> duties.assignBatch(completedNow.id(),
                new BatchAssignmentRequest(List.of(new BatchAssignmentItemRequest(f.copilot().id(), CrewRole.COPILOT))),
                new ExpectedVersion(completedNow.id(), completedNow.version())));
    }

    @Test
    @Transactional
    void v4PartialUniqueIndexBlocksDuplicateActiveCockpitRoleWhileAllowingCancelledHistory() {
        Fixture f = createFixture();
        String tag = UUID.randomUUID().toString().substring(0, 8);
        CrewView secondPilot = crewService.create(new CrewRequest("Second Pilot", CrewRole.PILOT, "BTP2-" + tag, 7, "9200000099"));

        // Direct insert of a CANCELLED historical PILOT row is allowed alongside an ACTIVE PILOT row.
        AssignmentView active = duties.assign(new AssignmentRequest(f.pilot().id(), f.flight().id(), CrewRole.PILOT));
        assertEquals(AssignmentStatus.ACTIVE, active.status());
        jdbc.update("""
                insert into duty_assignment (crew_id, flight_id, assigned_role, duty_start_time, duty_end_time, status)
                values (?, ?, 'PILOT', '2026-12-25T07:00:00Z', '2026-12-25T10:30:00Z', 'CANCELLED')
                """, secondPilot.id(), f.flight().id());

        // Direct insert of a second ACTIVE PILOT on the same flight must fail V4 partial unique index (23505).
        assertThrows(DataIntegrityViolationException.class, () -> jdbc.update("""
                insert into duty_assignment (crew_id, flight_id, assigned_role, duty_start_time, duty_end_time, status)
                values (?, ?, 'PILOT', '2026-12-25T07:00:00Z', '2026-12-25T10:30:00Z', 'ACTIVE')
                """, secondPilot.id(), f.flight().id()));
    }

    @Test
    void httpBatchEndpointEnforces428And409And201WithCleanup() throws Exception {
        Fixture f = createFixture();
        try (HttpClient client = HttpClient.newHttpClient()) {
            String url = "http://127.0.0.1:" + port + "/api/v1/flights/" + f.flight().id() + "/assignments/batch";
            String payload = "{\"assignments\":[{\"crewId\":" + f.pilot().id() + ",\"assignedRole\":\"PILOT\"},"
                    + "{\"crewId\":" + f.unqualCabin().id() + ",\"assignedRole\":\"CABIN_CREW\"}]}";

            // Missing X-Expected-Version -> 428
            HttpResponse<String> missing = client.send(HttpRequest.newBuilder(URI.create(url))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(payload)).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(428, missing.statusCode());

            // Stale X-Expected-Version -> 409 STALE_VERSION
            HttpResponse<String> stale = client.send(HttpRequest.newBuilder(URI.create(url))
                    .header("Content-Type", "application/json")
                    .header("X-Expected-Version", f.flight().id() + ":99")
                    .POST(HttpRequest.BodyPublishers.ofString(payload)).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(409, stale.statusCode());
            assertEquals("STALE_VERSION", json.readTree(stale.body()).get("code").asString());

            // Policy rejection -> 409 BATCH_ASSIGNMENT_REJECTED with structured failures + fieldErrors + eligibility
            HttpResponse<String> rejected = client.send(HttpRequest.newBuilder(URI.create(url))
                    .header("Content-Type", "application/json")
                    .header("X-Expected-Version", f.flight().id() + ":" + f.flight().version())
                    .POST(HttpRequest.BodyPublishers.ofString(payload)).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(409, rejected.statusCode());
            JsonNode err = json.readTree(rejected.body());
            assertEquals("BATCH_ASSIGNMENT_REJECTED", err.get("code").asString());
            assertEquals(1, err.get("fieldErrors").size());
            assertEquals("assignments[1]", err.get("fieldErrors").get(0).get("field").asString());
            assertEquals(1, err.get("failures").size());
            JsonNode failureNode = err.get("failures").get(0);
            assertEquals(1, failureNode.get("index").asInt());
            assertEquals(f.unqualCabin().id().longValue(), failureNode.get("crewId").asLong());
            assertEquals("CABIN_CREW", failureNode.get("assignedRole").asString());
            assertTrue(failureNode.get("reasons").size() >= 1);
            assertEquals("MISSING_QUALIFICATION", failureNode.get("reasons").get(0).get("code").asString());
            assertNotNull(err.get("eligibility"));
            assertEquals(0, jdbc.queryForObject("select count(*) from duty_assignment where flight_id = ?",
                    Integer.class, f.flight().id()));

            // Multiple rejected items preserve request order in structured failures array.
            String multiFailPayload = "{\"assignments\":["
                    + "{\"crewId\":" + f.pilot().id() + ",\"assignedRole\":\"COPILOT\"},"
                    + "{\"crewId\":" + f.unqualCabin().id() + ",\"assignedRole\":\"CABIN_CREW\"}]}";
            HttpResponse<String> multiRejected = client.send(HttpRequest.newBuilder(URI.create(url))
                    .header("Content-Type", "application/json")
                    .header("X-Expected-Version", f.flight().id() + ":" + f.flight().version())
                    .POST(HttpRequest.BodyPublishers.ofString(multiFailPayload)).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(409, multiRejected.statusCode());
            JsonNode multiErr = json.readTree(multiRejected.body());
            assertEquals("BATCH_ASSIGNMENT_REJECTED", multiErr.get("code").asString());
            assertEquals(2, multiErr.get("failures").size());
            assertEquals(0, multiErr.get("failures").get(0).get("index").asInt());
            assertEquals(f.pilot().id().longValue(), multiErr.get("failures").get(0).get("crewId").asLong());
            assertEquals(1, multiErr.get("failures").get(1).get("index").asInt());
            assertEquals(f.unqualCabin().id().longValue(), multiErr.get("failures").get(1).get("crewId").asLong());
            assertEquals(0, jdbc.queryForObject("select count(*) from duty_assignment where flight_id = ?",
                    Integer.class, f.flight().id()));

            // 21-item batch -> 400 VALIDATION_ERROR.
            StringBuilder tooManyJson = new StringBuilder("{\"assignments\":[");
            for (int i = 1; i <= 21; i++) {
                if (i > 1) tooManyJson.append(',');
                tooManyJson.append("{\"crewId\":").append(i).append(",\"assignedRole\":\"CABIN_CREW\"}");
            }
            tooManyJson.append("]}");
            HttpResponse<String> oversized = client.send(HttpRequest.newBuilder(URI.create(url))
                    .header("Content-Type", "application/json")
                    .header("X-Expected-Version", f.flight().id() + ":" + f.flight().version())
                    .POST(HttpRequest.BodyPublishers.ofString(tooManyJson.toString())).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(400, oversized.statusCode());
            assertEquals("VALIDATION_ERROR", json.readTree(oversized.body()).get("code").asString());

            // Valid batch -> 201 Created
            String okPayload = "{\"assignments\":[{\"crewId\":" + f.pilot().id() + ",\"assignedRole\":\"PILOT\"},"
                    + "{\"crewId\":" + f.copilot().id() + ",\"assignedRole\":\"COPILOT\"}]}";
            HttpResponse<String> ok = client.send(HttpRequest.newBuilder(URI.create(url))
                    .header("Content-Type", "application/json")
                    .header("X-Expected-Version", f.flight().id() + ":" + f.flight().version())
                    .POST(HttpRequest.BodyPublishers.ofString(okPayload)).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(201, ok.statusCode());
            assertEquals(2, json.readTree(ok.body()).get("assignments").size());
        } finally {
            // Strictly test-owned cleanup only.
            jdbc.update("delete from duty_assignment where flight_id = ?", f.flight().id());
            jdbc.update("delete from flight where id = ?", f.flight().id());
            jdbc.update("delete from flight_audit where flight_id = ? and flight_number = ?",
                    f.flight().id(), f.flight().flightNumber());
            jdbc.update("delete from crew_qualification where crew_id in (?, ?, ?, ?, ?)",
                    f.pilot().id(), f.copilot().id(), f.cabin1().id(), f.cabin2().id(), f.unqualCabin().id());
            jdbc.update("delete from crew where id in (?, ?, ?, ?, ?)",
                    f.pilot().id(), f.copilot().id(), f.cabin1().id(), f.cabin2().id(), f.unqualCabin().id());
            jdbc.update("delete from aircraft where id = ?", f.plane().id());
        }
    }

    @Test
    @Transactional
    void batchCanExceedMinimumCabinCrewStaffingWithTruthfulCoverage() {
        Fixture f = createFixture();
        String tag = UUID.randomUUID().toString().substring(0, 8);
        Long cabinQual = qualifications.findByAircraftTypeIdAndRequiredRole(f.typeId(), CrewRole.CABIN_CREW).orElseThrow().getId();
        CrewView cabin3 = crewService.create(new CrewRequest("Batch Cabin 3", CrewRole.CABIN_CREW, "BTF3-" + tag, 5, "9200000006"));
        qualificationService.grant(cabin3.id(), new QualificationGrantRequest(cabinQual, LocalDate.of(2027, 12, 31)));

        BatchAssignmentResult result = duties.assignBatch(f.flight().id(),
                new BatchAssignmentRequest(List.of(
                        new BatchAssignmentItemRequest(f.pilot().id(), CrewRole.PILOT),
                        new BatchAssignmentItemRequest(f.copilot().id(), CrewRole.COPILOT),
                        new BatchAssignmentItemRequest(f.cabin1().id(), CrewRole.CABIN_CREW),
                        new BatchAssignmentItemRequest(f.cabin2().id(), CrewRole.CABIN_CREW),
                        new BatchAssignmentItemRequest(cabin3.id(), CrewRole.CABIN_CREW))),
                new ExpectedVersion(f.flight().id(), f.flight().version()));

        assertEquals(5, result.assignments().size());
        assertTrue(result.coverage().minimumStaffingSatisfied());
        RoleCoverage cabinCov = result.coverage().roles().stream()
                .filter(r -> r.role() == CrewRole.CABIN_CREW).findFirst().orElseThrow();
        assertEquals(2, cabinCov.required());
        assertEquals(3, cabinCov.active());
        assertEquals(0, cabinCov.missing());
    }

    @Test
    @Transactional
    void batchRejectsKeyEligibilityFailuresAndOversizedRequest() {
        Fixture f = createFixture();
        String tag = UUID.randomUUID().toString().substring(0, 6);
        Long pilotQual = qualifications.findByAircraftTypeIdAndRequiredRole(f.typeId(), CrewRole.PILOT).orElseThrow().getId();
        Long cabinQual = qualifications.findByAircraftTypeIdAndRequiredRole(f.typeId(), CrewRole.CABIN_CREW).orElseThrow().getId();
        ExpectedVersion ev = new ExpectedVersion(f.flight().id(), f.flight().version());

        // > 20 items -> InvalidInputException
        List<BatchAssignmentItemRequest> tooMany = new ArrayList<>();
        for (int i = 1; i <= 21; i++) {
            tooMany.add(new BatchAssignmentItemRequest((long) i, CrewRole.CABIN_CREW));
        }
        assertThrows(InvalidInputException.class,
                () -> duties.assignBatch(f.flight().id(), new BatchAssignmentRequest(tooMany), ev));

        // 1. Inactive crew, 2. Role mismatch, 3. Expired qualification, 4. Unavailability
        CrewView inactive = crewService.create(new CrewRequest("Inactive C", CrewRole.CABIN_CREW, "BI-" + tag, 2, "9200000011"));
        qualificationService.grant(inactive.id(), new QualificationGrantRequest(cabinQual, LocalDate.of(2027, 12, 31)));
        crewService.setActive(inactive.id(), false);

        CrewView expired = crewService.create(new CrewRequest("Expired C", CrewRole.CABIN_CREW, "BE-" + tag, 2, "9200000012"));
        qualificationService.grant(expired.id(), new QualificationGrantRequest(cabinQual, LocalDate.of(2026, 12, 24)));

        CrewView absent = crewService.create(new CrewRequest("Absent C", CrewRole.CABIN_CREW, "BA-" + tag, 2, "9200000013"));
        qualificationService.grant(absent.id(), new QualificationGrantRequest(cabinQual, LocalDate.of(2027, 12, 31)));
        unavailabilityService.add(absent.id(), new UnavailabilityRequest(
                Instant.parse("2026-12-25T07:30:00Z"), Instant.parse("2026-12-25T09:00:00Z"), "Leave"));

        // 5. Overlapping duty, 6. Rest violation, 7. Rolling 24h duty limit
        AircraftView p2 = aircraftService.register(new AircraftRequest("BP2-" + tag, f.typeId()));
        AircraftView p3 = aircraftService.register(new AircraftRequest("BP3-" + tag, f.typeId()));
        AircraftView p4 = aircraftService.register(new AircraftRequest("BP4-" + tag, f.typeId()));

        CrewView overlap = crewService.create(new CrewRequest("Overlap C", CrewRole.CABIN_CREW, "BO-" + tag, 2, "9200000014"));
        qualificationService.grant(overlap.id(), new QualificationGrantRequest(cabinQual, LocalDate.of(2027, 12, 31)));
        FlightView ovFlight = flightService.create(new FlightRequest("BOV-" + tag, f.del(), f.bom(), p2.id(),
                Instant.parse("2026-12-25T09:00:00Z"), Instant.parse("2026-12-25T11:00:00Z")));
        duties.assign(new AssignmentRequest(overlap.id(), ovFlight.id(), CrewRole.CABIN_CREW));

        CrewView restFail = crewService.create(new CrewRequest("Rest C", CrewRole.CABIN_CREW, "BR-" + tag, 2, "9200000015"));
        qualificationService.grant(restFail.id(), new QualificationGrantRequest(cabinQual, LocalDate.of(2027, 12, 31)));
        FlightView restFlight = flightService.create(new FlightRequest("BRF-" + tag, f.del(), f.bom(), p3.id(),
                Instant.parse("2026-12-24T19:00:00Z"), Instant.parse("2026-12-24T21:00:00Z")));
        duties.assign(new AssignmentRequest(restFail.id(), restFlight.id(), CrewRole.CABIN_CREW));

        CrewView limitFail = crewService.create(new CrewRequest("Limit C", CrewRole.CABIN_CREW, "BL-" + tag, 2, "9200000016"));
        qualificationService.grant(limitFail.id(), new QualificationGrantRequest(cabinQual, LocalDate.of(2027, 12, 31)));
        FlightView longFlight = flightService.create(new FlightRequest("BLF-" + tag, f.del(), f.bom(), p4.id(),
                Instant.parse("2026-12-24T14:00:00Z"), Instant.parse("2026-12-24T20:30:00Z")));
        duties.assign(new AssignmentRequest(limitFail.id(), longFlight.id(), CrewRole.CABIN_CREW));

        // 8. Existing filled cockpit role
        duties.assign(new AssignmentRequest(f.pilot().id(), f.flight().id(), CrewRole.PILOT));
        CrewView secondPilot = crewService.create(new CrewRequest("Role/Filled", CrewRole.PILOT, "BSP-" + tag, 6, "9200000017"));
        qualificationService.grant(secondPilot.id(), new QualificationGrantRequest(pilotQual, LocalDate.of(2027, 12, 31)));

        BatchAssignmentRejectedException ex = assertThrows(BatchAssignmentRejectedException.class,
                () -> duties.assignBatch(f.flight().id(), new BatchAssignmentRequest(List.of(
                        new BatchAssignmentItemRequest(inactive.id(), CrewRole.CABIN_CREW),
                        new BatchAssignmentItemRequest(f.copilot().id(), CrewRole.CABIN_CREW), // role mismatch
                        new BatchAssignmentItemRequest(expired.id(), CrewRole.CABIN_CREW),
                        new BatchAssignmentItemRequest(absent.id(), CrewRole.CABIN_CREW),
                        new BatchAssignmentItemRequest(overlap.id(), CrewRole.CABIN_CREW),
                        new BatchAssignmentItemRequest(restFail.id(), CrewRole.CABIN_CREW),
                        new BatchAssignmentItemRequest(limitFail.id(), CrewRole.CABIN_CREW),
                        new BatchAssignmentItemRequest(secondPilot.id(), CrewRole.PILOT))), ev));

        assertEquals(8, ex.getFailures().size());
        assertTrue(ex.getFailures().get(0).decision().reasons().stream().anyMatch(r -> r.code() == SchedulingReasonCode.CREW_INACTIVE));
        assertTrue(ex.getFailures().get(1).decision().reasons().stream().anyMatch(r -> r.code() == SchedulingReasonCode.ROLE_MISMATCH));
        assertTrue(ex.getFailures().get(2).decision().reasons().stream().anyMatch(r -> r.code() == SchedulingReasonCode.QUALIFICATION_EXPIRED));
        assertTrue(ex.getFailures().get(3).decision().reasons().stream().anyMatch(r -> r.code() == SchedulingReasonCode.CREW_UNAVAILABLE));
        assertTrue(ex.getFailures().get(4).decision().reasons().stream().anyMatch(r -> r.code() == SchedulingReasonCode.CREW_TIME_CONFLICT));
        assertTrue(ex.getFailures().get(5).decision().reasons().stream().anyMatch(r -> r.code() == SchedulingReasonCode.INSUFFICIENT_REST));
        assertTrue(ex.getFailures().get(6).decision().reasons().stream().anyMatch(r -> r.code() == SchedulingReasonCode.ROLLING_24_HOUR_LIMIT));
        assertTrue(ex.getFailures().get(7).decision().reasons().stream().anyMatch(r -> r.code() == SchedulingReasonCode.FLIGHT_ROLE_FILLED));
    }
}
