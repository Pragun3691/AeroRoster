-- Additive defense-in-depth: at most one ACTIVE PILOT and one ACTIVE COPILOT per flight.
-- Cancelled historical rows and multiple CABIN_CREW rows remain valid.
CREATE UNIQUE INDEX uq_active_flight_cockpit_role
  ON duty_assignment (flight_id, assigned_role)
  WHERE status = 'ACTIVE' AND assigned_role IN ('PILOT', 'COPILOT');
