package com.aeroroster.service;

import com.aeroroster.persistence.entity.CrewRole;
import com.aeroroster.persistence.repository.AircraftTypeRepository;
import com.aeroroster.persistence.repository.AirportRepository;
import com.aeroroster.persistence.repository.QualificationRepository;
import com.aeroroster.service.dto.*;
import com.aeroroster.service.exception.AssignmentRejectedException;
import com.aeroroster.service.exception.BatchAssignmentRejectedException;
import com.aeroroster.service.exception.BusinessConflictException;
import com.aeroroster.support.FixedClockConfiguration;
import com.aeroroster.support.PostgresTest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.junit.jupiter.api.Assertions.*;

@PostgresTest
@Import(FixedClockConfiguration.class)
class BatchAssignmentConcurrencyTest {
    @Autowired DutyAssignmentService duties;
    @Autowired CrewService crewService;
    @Autowired AircraftService aircraftService;
    @Autowired FlightService flightService;
    @Autowired QualificationService qualificationService;
    @Autowired AircraftTypeRepository types;
    @Autowired AirportRepository airports;
    @Autowired QualificationRepository qualifications;
    @Autowired DataSource dataSource;
    @Autowired JdbcTemplate jdbc;

    private record Fixture(FlightView flight, CrewView pilot, CrewView copilot, CrewView cabin, AircraftView plane) {}

    private Fixture createFixture() {
        String tag = UUID.randomUUID().toString().substring(0, 8);
        Long typeId = types.findByModel("Airbus A320").orElseThrow().getId();
        Long pilotQual = qualifications.findByAircraftTypeIdAndRequiredRole(typeId, CrewRole.PILOT).orElseThrow().getId();
        Long copilotQual = qualifications.findByAircraftTypeIdAndRequiredRole(typeId, CrewRole.COPILOT).orElseThrow().getId();
        Long cabinQual = qualifications.findByAircraftTypeIdAndRequiredRole(typeId, CrewRole.CABIN_CREW).orElseThrow().getId();
        Long del = airports.findByIataCode("DEL").orElseThrow().getId();
        Long bom = airports.findByIataCode("BOM").orElseThrow().getId();
        AircraftView plane = aircraftService.register(new AircraftRequest("BC-" + tag, typeId));
        FlightView flight = flightService.create(new FlightRequest("BC-" + tag.substring(0, 5), del, bom, plane.id(),
                Instant.parse("2026-12-27T08:00:00Z"), Instant.parse("2026-12-27T10:00:00Z")));

        CrewView pilot = crewService.create(new CrewRequest("Race Pilot", CrewRole.PILOT, "BCP-" + tag, 8, "9300000001"));
        CrewView copilot = crewService.create(new CrewRequest("Race Copilot", CrewRole.COPILOT, "BCC-" + tag, 5, "9300000002"));
        CrewView cabin = crewService.create(new CrewRequest("Race Cabin", CrewRole.CABIN_CREW, "BCF-" + tag, 3, "9300000003"));
        qualificationService.grant(pilot.id(), new QualificationGrantRequest(pilotQual, LocalDate.of(2027, 12, 31)));
        qualificationService.grant(copilot.id(), new QualificationGrantRequest(copilotQual, LocalDate.of(2027, 12, 31)));
        qualificationService.grant(cabin.id(), new QualificationGrantRequest(cabinQual, LocalDate.of(2027, 12, 31)));
        return new Fixture(flight, pilot, copilot, cabin, plane);
    }

    private void cleanup(Fixture f) {
        jdbc.update("delete from duty_assignment where flight_id = ?", f.flight().id());
        jdbc.update("delete from flight where id = ?", f.flight().id());
        jdbc.update("delete from flight_audit where flight_id = ? and flight_number = ?",
                f.flight().id(), f.flight().flightNumber());
        jdbc.update("delete from crew_qualification where crew_id in (?, ?, ?)",
                f.pilot().id(), f.copilot().id(), f.cabin().id());
        jdbc.update("delete from crew where id in (?, ?, ?)",
                f.pilot().id(), f.copilot().id(), f.cabin().id());
        jdbc.update("delete from aircraft where id = ?", f.plane().id());
    }

    @Test
    void reversedCrewOrderBatchesSerializeWithoutDeadlockAndOnlyOneWins() throws Exception {
        Fixture f = createFixture();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch go = new CountDownLatch(1);
            ExpectedVersion ev = new ExpectedVersion(f.flight().id(), f.flight().version());

            Future<Boolean> first = pool.submit(() -> {
                ready.countDown();
                go.await(5, TimeUnit.SECONDS);
                try {
                    duties.assignBatch(f.flight().id(), new BatchAssignmentRequest(List.of(
                            new BatchAssignmentItemRequest(f.pilot().id(), CrewRole.PILOT),
                            new BatchAssignmentItemRequest(f.copilot().id(), CrewRole.COPILOT))), ev);
                    return true;
                } catch (BatchAssignmentRejectedException ex) {
                    return false;
                }
            });
            Future<Boolean> second = pool.submit(() -> {
                ready.countDown();
                go.await(5, TimeUnit.SECONDS);
                try {
                    duties.assignBatch(f.flight().id(), new BatchAssignmentRequest(List.of(
                            new BatchAssignmentItemRequest(f.copilot().id(), CrewRole.COPILOT),
                            new BatchAssignmentItemRequest(f.pilot().id(), CrewRole.PILOT))), ev);
                    return true;
                } catch (BatchAssignmentRejectedException ex) {
                    return false;
                }
            });

            assertTrue(ready.await(5, TimeUnit.SECONDS));
            go.countDown();
            boolean a = first.get(15, TimeUnit.SECONDS);
            boolean b = second.get(15, TimeUnit.SECONDS);
            assertNotEquals(a, b, "Exactly one reversed-order batch must succeed");
            assertEquals(2, jdbc.queryForObject(
                    "select count(*) from duty_assignment where flight_id = ? and status = 'ACTIVE'",
                    Integer.class, f.flight().id()));
        } finally {
            pool.shutdownNow();
            cleanup(f);
        }
    }

    @Test
    void batchVersusSingleAssignAndFlightCancelSerializeCleanly() throws Exception {
        Fixture f = createFixture();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            // 1. Batch (PILOT + CABIN) vs single PILOT assign
            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch go = new CountDownLatch(1);
            ExpectedVersion ev = new ExpectedVersion(f.flight().id(), f.flight().version());
            Future<Boolean> batchWin = pool.submit(() -> {
                ready.countDown();
                go.await(5, TimeUnit.SECONDS);
                try {
                    duties.assignBatch(f.flight().id(), new BatchAssignmentRequest(List.of(
                            new BatchAssignmentItemRequest(f.pilot().id(), CrewRole.PILOT),
                            new BatchAssignmentItemRequest(f.cabin().id(), CrewRole.CABIN_CREW))), ev);
                    return true;
                } catch (BatchAssignmentRejectedException ex) {
                    return false;
                }
            });
            Future<Boolean> singleWin = pool.submit(() -> {
                ready.countDown();
                go.await(5, TimeUnit.SECONDS);
                try {
                    duties.assign(new AssignmentRequest(f.pilot().id(), f.flight().id(), CrewRole.PILOT));
                    return true;
                } catch (AssignmentRejectedException ex) {
                    return false;
                }
            });
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            go.countDown();
            boolean bWon = batchWin.get(15, TimeUnit.SECONDS);
            boolean sWon = singleWin.get(15, TimeUnit.SECONDS);
            assertNotEquals(bWon, sWon, "Exactly one of batch vs single assign must win");
            int activeCount = jdbc.queryForObject(
                    "select count(*) from duty_assignment where flight_id = ? and status = 'ACTIVE'",
                    Integer.class, f.flight().id());
            assertEquals(bWon ? 2 : 1, activeCount);

            // 2. Batch (COPILOT) vs flight cancel
            CountDownLatch r2 = new CountDownLatch(2);
            CountDownLatch g2 = new CountDownLatch(1);
            Future<Boolean> batchCopilot = pool.submit(() -> {
                r2.countDown();
                g2.await(5, TimeUnit.SECONDS);
                try {
                    duties.assignBatch(f.flight().id(), new BatchAssignmentRequest(List.of(
                            new BatchAssignmentItemRequest(f.copilot().id(), CrewRole.COPILOT))), ev);
                    return true;
                } catch (BusinessConflictException ex) {
                    return false;
                }
            });
            Future<Boolean> cancelFlight = pool.submit(() -> {
                r2.countDown();
                g2.await(5, TimeUnit.SECONDS);
                try {
                    flightService.cancel(f.flight().id(), ev);
                    return true;
                } catch (BusinessConflictException ex) {
                    return false;
                }
            });
            assertTrue(r2.await(5, TimeUnit.SECONDS));
            g2.countDown();
            batchCopilot.get(15, TimeUnit.SECONDS);
            // Flight already has active assignment(s), so cancel must never succeed.
            assertFalse(cancelFlight.get(15, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
            cleanup(f);
        }
    }

    @Test
    void batchVersusReassignmentCancelAndFlightUpdateSerializeCleanly() throws Exception {
        Fixture f = createFixture();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            // Seed and cancel a PILOT assignment so reassignment competes with assignBatch for PILOT.
            AssignmentView active = duties.assign(new AssignmentRequest(f.pilot().id(), f.flight().id(), CrewRole.PILOT));
            AssignmentView cancelled = duties.cancel(active.id(), new ExpectedVersion(active.id(), active.version()));
            ExpectedVersion flightEv = new ExpectedVersion(f.flight().id(), f.flight().version());
            ExpectedVersion assignEv = new ExpectedVersion(cancelled.id(), cancelled.version());

            CountDownLatch r1 = new CountDownLatch(2);
            CountDownLatch g1 = new CountDownLatch(1);
            Future<Boolean> batchPilot = pool.submit(() -> {
                r1.countDown();
                g1.await(5, TimeUnit.SECONDS);
                try {
                    duties.assignBatch(f.flight().id(), new BatchAssignmentRequest(List.of(
                            new BatchAssignmentItemRequest(f.pilot().id(), CrewRole.PILOT))), flightEv);
                    return true;
                } catch (BatchAssignmentRejectedException ex) {
                    return false;
                }
            });
            Future<Boolean> reassignPilot = pool.submit(() -> {
                r1.countDown();
                g1.await(5, TimeUnit.SECONDS);
                try {
                    duties.reassign(cancelled.id(), assignEv);
                    return true;
                } catch (AssignmentRejectedException ex) {
                    return false;
                }
            });
            assertTrue(r1.await(5, TimeUnit.SECONDS));
            g1.countDown();
            assertNotEquals(batchPilot.get(15, TimeUnit.SECONDS), reassignPilot.get(15, TimeUnit.SECONDS),
                    "Exactly one of batch assign or reassign must win");
            assertEquals(1, jdbc.queryForObject(
                    "select count(*) from duty_assignment where flight_id = ? and status = 'ACTIVE'",
                    Integer.class, f.flight().id()));

            // Batch (CABIN) vs cancel of active PILOT on same flight: both serialize cleanly without deadlock.
            Long activePilotId = jdbc.queryForObject(
                    "select id from duty_assignment where flight_id = ? and status = 'ACTIVE' and assigned_role = 'PILOT'",
                    Long.class, f.flight().id());
            AssignmentView currentPilot = duties.get(activePilotId);
            CountDownLatch r2 = new CountDownLatch(2);
            CountDownLatch g2 = new CountDownLatch(1);
            Future<Boolean> batchCabin = pool.submit(() -> {
                r2.countDown();
                g2.await(5, TimeUnit.SECONDS);
                duties.assignBatch(f.flight().id(), new BatchAssignmentRequest(List.of(
                        new BatchAssignmentItemRequest(f.cabin().id(), CrewRole.CABIN_CREW))), flightEv);
                return true;
            });
            Future<Boolean> cancelPilot = pool.submit(() -> {
                r2.countDown();
                g2.await(5, TimeUnit.SECONDS);
                duties.cancel(currentPilot.id(), new ExpectedVersion(currentPilot.id(), currentPilot.version()));
                return true;
            });
            assertTrue(r2.await(5, TimeUnit.SECONDS));
            g2.countDown();
            assertTrue(batchCabin.get(15, TimeUnit.SECONDS));
            assertTrue(cancelPilot.get(15, TimeUnit.SECONDS));
            assertEquals(1, jdbc.queryForObject(
                    "select count(*) from duty_assignment where flight_id = ? and status = 'ACTIVE' and assigned_role = 'CABIN_CREW'",
                    Integer.class, f.flight().id()));
        } finally {
            pool.shutdownNow();
            cleanup(f);
        }
    }

    @Test
    void batchVersusFlightScheduleUpdateRejectsStaleFlightVersionWhenUpdateWins() throws Exception {
        Fixture f = createFixture();
        FlightView emptyFlight = null;
        try {
            // Create a second flight with no active assignments so flightService.update can legally modify it.
            String tag = UUID.randomUUID().toString().substring(0, 5);
            Long del = airports.findByIataCode("DEL").orElseThrow().getId();
            Long bom = airports.findByIataCode("BOM").orElseThrow().getId();
            emptyFlight = flightService.create(new FlightRequest("BU-" + tag, del, bom, f.plane().id(),
                    Instant.parse("2026-12-29T08:00:00Z"), Instant.parse("2026-12-29T10:00:00Z")));
            ExpectedVersion ev = new ExpectedVersion(emptyFlight.id(), emptyFlight.version());

            // Flight entity update increments flight.version, so a batch holding the old X-Expected-Version must reject.
            flightService.update(emptyFlight.id(), new FlightRequest(emptyFlight.flightNumber(), del, bom, f.plane().id(),
                    Instant.parse("2026-12-29T09:00:00Z"), Instant.parse("2026-12-29T11:00:00Z")), ev);
            Long emptyFlightId = emptyFlight.id();
            assertThrows(com.aeroroster.service.exception.StaleVersionException.class,
                    () -> duties.assignBatch(emptyFlightId, new BatchAssignmentRequest(List.of(
                            new BatchAssignmentItemRequest(f.pilot().id(), CrewRole.PILOT))), ev));
            assertEquals(0, jdbc.queryForObject(
                    "select count(*) from duty_assignment where flight_id = ?", Integer.class, emptyFlightId));
        } finally {
            if (emptyFlight != null) {
                jdbc.update("delete from duty_assignment where flight_id = ?", emptyFlight.id());
                jdbc.update("delete from flight where id = ?", emptyFlight.id());
                jdbc.update("delete from flight_audit where flight_id = ? and flight_number = ?",
                        emptyFlight.id(), emptyFlight.flightNumber());
            }
            cleanup(f);
        }
    }

    @Test
    void lockOrderAcquiresAscendingCrewIdsBeforeHigherCrewId() throws Exception {
        Fixture f = createFixture();
        Long lowerCrewId = Math.min(f.pilot().id(), f.copilot().id());
        Long higherCrewId = Math.max(f.pilot().id(), f.copilot().id());
        CrewRole lowerRole = lowerCrewId.equals(f.pilot().id()) ? CrewRole.PILOT : CrewRole.COPILOT;
        CrewRole higherRole = higherCrewId.equals(f.pilot().id()) ? CrewRole.PILOT : CrewRole.COPILOT;

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try (Connection holder = dataSource.getConnection();
             Connection probe = dataSource.getConnection()) {
            holder.setAutoCommit(false);
            int holderPid;
            try (PreparedStatement pidStmt = holder.prepareStatement("select pg_backend_pid()");
                 ResultSet pidRs = pidStmt.executeQuery()) {
                assertTrue(pidRs.next());
                holderPid = pidRs.getInt(1);
            }
            try (PreparedStatement lockLower = holder.prepareStatement("select id from crew where id = ? for update")) {
                lockLower.setLong(1, lowerCrewId);
                try (ResultSet rs = lockLower.executeQuery()) {
                    assertTrue(rs.next());
                }
            }

            // Submit request in DESCENDING crew ID order: [higherCrewId, lowerCrewId].
            ExpectedVersion ev = new ExpectedVersion(f.flight().id(), f.flight().version());
            Future<BatchAssignmentResult> pending = pool.submit(() -> duties.assignBatch(f.flight().id(),
                    new BatchAssignmentRequest(List.of(
                            new BatchAssignmentItemRequest(higherCrewId, higherRole),
                            new BatchAssignmentItemRequest(lowerCrewId, lowerRole))), ev));

            // Wait deterministically until a session is blocked specifically by holderPid.
            boolean sawExactBlocker = false;
            long deadline = System.currentTimeMillis() + 10_000L;
            while (System.currentTimeMillis() < deadline) {
                Integer waiting = jdbc.queryForObject("""
                        select count(*) from pg_stat_activity
                        where datname = current_database()
                          and ? = any(pg_blocking_pids(pid))
                          and wait_event_type = 'Lock'
                          and state = 'active'
                        """, Integer.class, holderPid);
                if (waiting != null && waiting > 0) {
                    sawExactBlocker = true;
                    break;
                }
                Thread.sleep(20);
            }
            assertTrue(sawExactBlocker, "Expected assignBatch to block specifically on holderPid=" + holderPid);

            // While assignBatch is blocked on lowerCrewId, higherCrewId MUST still be lockable with NOWAIT.
            probe.setAutoCommit(false);
            try (PreparedStatement nowaitHigher = probe.prepareStatement("select id from crew where id = ? for update nowait")) {
                nowaitHigher.setLong(1, higherCrewId);
                try (ResultSet rs = nowaitHigher.executeQuery()) {
                    assertTrue(rs.next(), "higherCrewId must not be locked before lowerCrewId");
                }
            } finally {
                probe.rollback();
            }

            // Release lowerCrewId lock and verify batch completes cleanly.
            holder.commit();
            BatchAssignmentResult result = pending.get(15, TimeUnit.SECONDS);
            assertEquals(2, result.assignments().size());
        } finally {
            pool.shutdownNow();
            cleanup(f);
        }
    }
}
