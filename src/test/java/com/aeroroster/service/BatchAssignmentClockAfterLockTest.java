package com.aeroroster.service;

import com.aeroroster.domain.scheduling.SchedulingReasonCode;
import com.aeroroster.persistence.entity.CrewRole;
import com.aeroroster.persistence.repository.AircraftTypeRepository;
import com.aeroroster.persistence.repository.AirportRepository;
import com.aeroroster.persistence.repository.QualificationRepository;
import com.aeroroster.service.dto.*;
import com.aeroroster.service.exception.BatchAssignmentRejectedException;
import com.aeroroster.support.PostgresTest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.junit.jupiter.api.Assertions.*;

/** Verifies assignBatch captures evaluatedAt strictly after acquiring parent row locks. */
@PostgresTest
@Import(BatchAssignmentClockAfterLockTest.MutableClockConfig.class)
class BatchAssignmentClockAfterLockTest {
    @TestConfiguration
    static class MutableClockConfig {
        static final AtomicReference<Instant> NOW = new AtomicReference<>(Instant.parse("2026-12-28T07:00:00Z"));

        @Bean
        @Primary
        Clock mutableClock() {
            return new Clock() {
                @Override
                public ZoneId getZone() {
                    return ZoneOffset.UTC;
                }

                @Override
                public Clock withZone(ZoneId zone) {
                    return this;
                }

                @Override
                public Instant instant() {
                    return NOW.get();
                }
            };
        }
    }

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

    @Test
    void rejectsBatchWhenClockAdvancesPastDepartureWhileWaitingForFlightLock() throws Exception {
        String tag = UUID.randomUUID().toString().substring(0, 8);
        Long typeId = types.findByModel("Airbus A320").orElseThrow().getId();
        Long pilotQual = qualifications.findByAircraftTypeIdAndRequiredRole(typeId, CrewRole.PILOT).orElseThrow().getId();
        Long del = airports.findByIataCode("DEL").orElseThrow().getId();
        Long bom = airports.findByIataCode("BOM").orElseThrow().getId();

        Instant beforeDeparture = Instant.parse("2026-12-28T07:00:00Z");
        Instant departure = Instant.parse("2026-12-28T08:00:00Z");
        Instant afterDeparture = Instant.parse("2026-12-28T08:00:01Z");
        MutableClockConfig.NOW.set(beforeDeparture);

        AircraftView plane = aircraftService.register(new AircraftRequest("CK-" + tag, typeId));
        FlightView flight = flightService.create(new FlightRequest("CK-" + tag.substring(0, 5), del, bom, plane.id(),
                departure, Instant.parse("2026-12-28T10:00:00Z")));
        CrewView pilot = crewService.create(new CrewRequest("Clock Pilot", CrewRole.PILOT, "CKP-" + tag, 8, "9400000001"));
        qualificationService.grant(pilot.id(), new QualificationGrantRequest(pilotQual, LocalDate.of(2027, 12, 31)));

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try (Connection holder = dataSource.getConnection()) {
            holder.setAutoCommit(false);
            int holderPid;
            try (PreparedStatement pidStmt = holder.prepareStatement("select pg_backend_pid()");
                 ResultSet pidRs = pidStmt.executeQuery()) {
                assertTrue(pidRs.next());
                holderPid = pidRs.getInt(1);
            }
            try (PreparedStatement lockFlight = holder.prepareStatement("select id from flight where id = ? for update")) {
                lockFlight.setLong(1, flight.id());
                try (ResultSet rs = lockFlight.executeQuery()) {
                    assertTrue(rs.next());
                }
            }

            ExpectedVersion ev = new ExpectedVersion(flight.id(), flight.version());
            Future<BatchAssignmentRejectedException> outcome = pool.submit(() -> {
                try {
                    duties.assignBatch(flight.id(),
                            new BatchAssignmentRequest(List.of(new BatchAssignmentItemRequest(pilot.id(), CrewRole.PILOT))), ev);
                    return null;
                } catch (BatchAssignmentRejectedException ex) {
                    return ex;
                }
            });

            // Wait deterministically until assignBatch is blocked specifically by holderPid.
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

            // Advance the clock past departure BEFORE releasing the flight lock.
            MutableClockConfig.NOW.set(afterDeparture);
            holder.commit();

            BatchAssignmentRejectedException rejected = outcome.get(15, TimeUnit.SECONDS);
            assertNotNull(rejected, "Batch must be rejected when evaluatedAt (post-lock) is after departure");
            assertTrue(rejected.getFailures().getFirst().decision().reasons().stream()
                    .anyMatch(r -> r.code() == SchedulingReasonCode.FLIGHT_NOT_SCHEDULED));
            assertEquals(0, jdbc.queryForObject(
                    "select count(*) from duty_assignment where flight_id = ?", Integer.class, flight.id()));
        } finally {
            MutableClockConfig.NOW.set(beforeDeparture);
            pool.shutdownNow();
            jdbc.update("delete from duty_assignment where flight_id = ?", flight.id());
            jdbc.update("delete from flight where id = ?", flight.id());
            jdbc.update("delete from flight_audit where flight_id = ? and flight_number = ?",
                    flight.id(), flight.flightNumber());
            jdbc.update("delete from crew_qualification where crew_id = ?", pilot.id());
            jdbc.update("delete from crew where id = ?", pilot.id());
            jdbc.update("delete from aircraft where id = ?", plane.id());
        }
    }
}
