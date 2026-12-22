import { useState, useMemo, useRef, useEffect, useCallback } from 'react'
import { useParams, useNavigate } from 'react-router-dom'
import { useRemote } from '../../api/useRemote'
import { flightService } from '../../api/services/flightService'
import { assignmentService } from '../../api/services/assignmentService'
import { normalizeApiError } from '../../api/errors'
import type { NormalizedApiError } from '../../api/errors'
import {
  readCrew,
  readFlights,
  readAircraft,
  readReferences,
  utcDisplay,
  roleLabels,
} from '../../api/live'
import type {
  ApiBatchFailure,
  AssignmentRequest,
  AssignmentView,
  BackendCrewRole,
  CandidateRecommendationsView,
  CrewCandidateRecommendation,
  CrewView,
  EligibilityDecision,
  FlightView,
  FlightCrewCoverage,
  AircraftView,
  AircraftTypeView,
} from '../../types/api'
import { Button } from '../../components/common/Controls'
import {
  Cell,
  LiveHeader,
  Panel,
  RecordLink,
  RecordStatus,
  Register,
  RemoteState,
} from '../../components/common/LiveData'

interface PageData {
  flight: FlightView
  coverage: FlightCrewCoverage
  assignments: AssignmentView[]
  crew: CrewView[]
  allFlights: FlightView[]
  aircraft: AircraftView[]
  types: AircraftTypeView[]
}

function formatDuration(iso: string): string {
  const match = /^PT(?:(\d+)H)?(?:(\d+)M)?(?:(\d+(?:\.\d+)?)S)?$/.exec(iso)
  if (!match) return iso
  const hours = Number(match[1] ?? 0)
  const minutes = Number(match[2] ?? 0)
  const seconds = Number(match[3] ?? 0)
  if (hours === 0 && minutes === 0 && seconds === 0) return '0m'
  const parts: string[] = []
  if (hours > 0) parts.push(`${hours}h`)
  if (minutes > 0) parts.push(`${minutes}m`)
  if (seconds > 0) parts.push(`${seconds}s`)
  return parts.join(' ')
}

interface RoleRecommendationState {
  data: CandidateRecommendationsView | null
  loading: boolean
  error: NormalizedApiError | null
}

export function FlightCrewAssignmentPage() {
  const { flightId } = useParams()
  const navigate = useNavigate()
  const id = Number(flightId)
  const [refreshTick, setRefreshTick] = useState(0)
  const [notification, setNotification] = useState<{ type: 'success' | 'error'; message: string } | null>(null)
  const [batchFeedback, setBatchFeedback] = useState<{
    error: NormalizedApiError
    failures: ApiBatchFailure[]
  } | null>(null)

  const load = useMemo(
    () => async (): Promise<PageData> => {
      const [flightRes, coverageRes, assignRes, crewList, allFlights, aircraftList, refs] =
        await Promise.all([
          flightService.get(id),
          flightService.coverage(id),
          flightService.assignments(id, { page: 0, size: 200, activeOnly: false }),
          readCrew(),
          readFlights(),
          readAircraft(),
          readReferences(),
        ])
      return {
        flight: flightRes.data,
        coverage: coverageRes.data,
        assignments: assignRes.data.items,
        crew: crewList,
        allFlights,
        aircraft: aircraftList,
        types: refs.types,
      }
    },
    [id]
  )

  const state = useRemote(load)
  const handleReload = useCallback(() => {
    setRefreshTick(t => t + 1)
    state.reload()
  }, [state])

  return (
    <div className="space-y-6">
      <LiveHeader title="Guided flight crew assignment">
        <div className="flex items-center gap-3">
          <RecordLink to={`/flights/${id}`}>Flight details</RecordLink>
          <RecordLink to="/flights">Flight directory</RecordLink>
          <RecordLink to="/assignments">Assignments</RecordLink>
        </div>
      </LiveHeader>

      {notification && (
        <div
          role="alert"
          className={`rounded-xl border p-4 text-sm flex items-center justify-between ${
            notification.type === 'success'
              ? 'border-emerald-200 bg-emerald-50 text-emerald-900'
              : 'border-red-200 bg-red-50 text-red-900'
          }`}
        >
          <span>{notification.message}</span>
          <button
            type="button"
            className="text-xs font-semibold underline hover:no-underline ml-4"
            onClick={() => setNotification(null)}
          >
            Dismiss
          </button>
        </div>
      )}

      {batchFeedback && (
        <div
          role="alert"
          data-testid="batch-error-alert"
          className="rounded-xl border border-red-200 bg-red-50 p-4 text-xs text-red-900 space-y-2"
        >
          <p className="font-bold text-sm">
            {batchFeedback.error.code === 'BATCH_ASSIGNMENT_REJECTED'
              ? 'Batch rejected — zero assignments were persisted'
              : batchFeedback.error.kind === 'stale-version'
                ? 'Flight changed (stale version) — review again'
                : batchFeedback.error.kind === 'precondition'
                  ? 'Missing version precondition (428)'
                  : batchFeedback.error.kind === 'not-found'
                    ? 'Resource not found (404)'
                    : 'Batch assignment error — no automatic retry was sent'}
          </p>
          <p>{batchFeedback.error.message}</p>
          {batchFeedback.failures.length > 0 && (
            <ul className="space-y-1.5 list-disc list-inside pl-1" data-testid="batch-failure-list">
              {batchFeedback.failures.map(failure => {
                const member = state.data?.crew.find(c => c.id === failure.crewId)
                return (
                  <li key={`${failure.index}-${failure.crewId}`}>
                    <span className="font-semibold">
                      Item #{failure.index + 1} · {member?.name ?? `Crew ${failure.crewId}`} ({roleLabels[failure.assignedRole]}):
                    </span>{' '}
                    {failure.reasons.map(r => `${r.code}: ${r.explanation}`).join('; ')}
                  </li>
                )
              })}
            </ul>
          )}
          <button
            type="button"
            className="text-xs font-semibold underline hover:no-underline"
            onClick={() => setBatchFeedback(null)}
          >
            Dismiss batch error
          </button>
        </div>
      )}

      <RemoteState state={state} />

      {state.data && (
        <AssignmentWorkflow
          data={state.data}
          refreshTick={refreshTick}
          reload={handleReload}
          setNotification={setNotification}
          setBatchFeedback={setBatchFeedback}
          onSwitchFlight={nextId => {
            setNotification(null)
            setBatchFeedback(null)
            navigate(`/flights/${nextId}/assign`)
          }}
        />
      )}
    </div>
  )
}

function AssignmentWorkflow({
  data,
  refreshTick,
  reload,
  setNotification,
  setBatchFeedback,
  onSwitchFlight,
}: {
  data: PageData
  refreshTick: number
  reload: () => void
  setNotification: (value: { type: 'success' | 'error'; message: string } | null) => void
  setBatchFeedback: (value: { error: NormalizedApiError; failures: ApiBatchFailure[] } | null) => void
  onSwitchFlight: (id: number) => void
}) {
  const { flight, coverage, assignments, crew, allFlights, aircraft, types } = data

  const selectedAircraft = aircraft.find(a => a.id === flight.aircraftId)
  const selectedType = types.find(t => t.id === flight.aircraftTypeId)
  const activeAssignments = assignments.filter(a => a.status === 'ACTIVE')

  const minCabinCrew = selectedType?.minCabinCrew ?? 2
  const requiredPilots = 1
  const requiredCopilots = 1
  const totalRequired = requiredPilots + requiredCopilots + minCabinCrew

  const activePilots = activeAssignments.filter(a => a.assignedRole === 'PILOT')
  const activeCopilots = activeAssignments.filter(a => a.assignedRole === 'COPILOT')
  const activeCabinCrew = activeAssignments.filter(a => a.assignedRole === 'CABIN_CREW')

  const missingPilots = Math.max(0, requiredPilots - activePilots.length)
  const missingCopilots = Math.max(0, requiredCopilots - activeCopilots.length)
  const missingCabinCrew = Math.max(0, minCabinCrew - activeCabinCrew.length)

  const totalAssigned = activeAssignments.length

  const [cancelBusy, setCancelBusy] = useState<number | null>(null)
  const [nowMs, setNowMs] = useState(() => Date.now())
  const [selectedBySlot, setSelectedBySlot] = useState<Record<string, number>>({})
  const [eligibilityBySlot, setEligibilityBySlot] = useState<
    Record<string, 'idle' | 'checking' | 'eligible' | 'ineligible'>
  >({})
  const [reviewOpen, setReviewOpen] = useState(false)
  const [batchSubmitting, setBatchSubmitting] = useState(false)
  const batchSubmittingRef = useRef(false)
  const [recommendationsByRole, setRecommendationsByRole] = useState<
    Partial<Record<BackendCrewRole, RoleRecommendationState>>
  >({})
  const recGeneration = useRef<Partial<Record<BackendCrewRole, number>>>({})

  useEffect(() => {
    setNowMs(Date.now())
    const depMs = Date.parse(flight.departureTime)
    if (!Number.isFinite(depMs)) return
    const delay = depMs - Date.now()
    if (delay <= 0) return
    // Cap setTimeout delay to signed 32-bit int max (~24.8 days) to prevent immediate overflow firing.
    const timeoutMs = Math.min(delay + 25, 2_147_483_647)
    const timer = window.setTimeout(() => setNowMs(Date.now()), timeoutMs)
    return () => window.clearTimeout(timer)
  }, [flight.departureTime])

  useEffect(() => {
    setSelectedBySlot({})
    setEligibilityBySlot({})
    setReviewOpen(false)
    setRecommendationsByRole({})
    recGeneration.current = {
      PILOT: (recGeneration.current.PILOT ?? 0) + 1,
      COPILOT: (recGeneration.current.COPILOT ?? 0) + 1,
      CABIN_CREW: (recGeneration.current.CABIN_CREW ?? 0) + 1,
    }
  }, [flight.id])

  const departureMs = Date.parse(flight.departureTime)
  const hasDeparted = Number.isFinite(departureMs) && departureMs <= nowMs
  const canAssign = flight.status === 'SCHEDULED' && !hasDeparted

  // Deduplicate role requests: repeated CABIN_CREW slots share a single GET /candidates?role=CABIN_CREW call.
  const vacantRolesKey = useMemo(() => {
    if (!canAssign) return ''
    const roles: BackendCrewRole[] = []
    if (missingPilots > 0) roles.push('PILOT')
    if (missingCopilots > 0) roles.push('COPILOT')
    if (missingCabinCrew > 0) roles.push('CABIN_CREW')
    return roles.join(',')
  }, [canAssign, missingPilots, missingCopilots, missingCabinCrew])

  const fetchRoleRecommendations = useCallback(
    async (role: BackendCrewRole) => {
      const ticket = (recGeneration.current[role] ?? 0) + 1
      recGeneration.current[role] = ticket
      setRecommendationsByRole(prev => ({
        ...prev,
        [role]: { data: prev[role]?.data ?? null, loading: true, error: null },
      }))
      try {
        const res = await flightService.candidates(flight.id, role)
        if (recGeneration.current[role] === ticket) {
          setRecommendationsByRole(prev => ({
            ...prev,
            [role]: { data: res.data, loading: false, error: null },
          }))
        }
      } catch (err) {
        if (recGeneration.current[role] === ticket) {
          setRecommendationsByRole(prev => ({
            ...prev,
            [role]: { data: null, loading: false, error: normalizeApiError(err) },
          }))
        }
      }
    },
    [flight.id]
  )

  useEffect(() => {
    if (!vacantRolesKey) return
    const roles = vacantRolesKey.split(',') as BackendCrewRole[]
    for (const role of roles) {
      void fetchRoleRecommendations(role)
    }
  }, [vacantRolesKey, refreshTick, fetchRoleRecommendations])

  const handleSlotSelectionChange = useCallback((slotKey: string, crewId: number) => {
    setSelectedBySlot(prev => {
      const next = { ...prev }
      if (crewId > 0) {
        next[slotKey] = crewId
      } else {
        delete next[slotKey]
      }
      return next
    })
    if (crewId <= 0) {
      setEligibilityBySlot(prev => {
        if (!(slotKey in prev)) return prev
        const next = { ...prev }
        delete next[slotKey]
        return next
      })
    }
  }, [])

  const handleSlotEligibilityChange = useCallback(
    (slotKey: string, state: 'idle' | 'checking' | 'eligible' | 'ineligible') => {
      setEligibilityBySlot(prev => (prev[slotKey] === state ? prev : { ...prev, [slotKey]: state }))
    },
    []
  )

  const orderedVacantSlots = useMemo(() => {
    if (!canAssign) return [] as Array<{ slotKey: string; slotTitle: string; role: BackendCrewRole }>
    const slots: Array<{ slotKey: string; slotTitle: string; role: BackendCrewRole }> = []
    if (activePilots.length === 0) {
      slots.push({ slotKey: 'PILOT-0', slotTitle: 'Captain / Pilot in Command (PILOT)', role: 'PILOT' })
    }
    if (activeCopilots.length === 0) {
      slots.push({ slotKey: 'COPILOT-0', slotTitle: 'First Officer / Co-Pilot (COPILOT)', role: 'COPILOT' })
    }
    for (let index = 0; index < minCabinCrew; index++) {
      if (!activeCabinCrew[index]) {
        slots.push({
          slotKey: `CABIN_CREW-${index}`,
          slotTitle: `Cabin Crew Position ${index + 1} of ${minCabinCrew} (CABIN_CREW)`,
          role: 'CABIN_CREW',
        })
      }
    }
    return slots
  }, [canAssign, activePilots.length, activeCopilots.length, activeCabinCrew, minCabinCrew])

  const pendingBatchItems = useMemo(() => {
    return orderedVacantSlots
      .map(slot => {
        const crewId = selectedBySlot[slot.slotKey] ?? 0
        if (crewId <= 0) return null
        const member = crew.find(c => c.id === crewId)
        const recMatch = recommendationsByRole[slot.role]?.data?.eligibleCandidates.find(
          r => r.crew.crewId === crewId
        )
        return {
          ...slot,
          crewId,
          crewName: member?.name ?? recMatch?.crew.name ?? `Crew ${crewId}`,
          licenseNo: member?.licenseNo ?? recMatch?.crew.licenseNo ?? 'N/A',
          eligibilityState: eligibilityBySlot[slot.slotKey] ?? 'idle',
        }
      })
      .filter((item): item is NonNullable<typeof item> => item !== null)
  }, [orderedVacantSlots, selectedBySlot, crew, recommendationsByRole, eligibilityBySlot])

  const pendingSelectionSignature = pendingBatchItems
    .map(item => `${item.slotKey}:${item.crewId}:${item.role}:${item.eligibilityState}`)
    .join('|')

  useEffect(() => {
    setReviewOpen(false)
  }, [flight.id, flight.version, canAssign, pendingSelectionSignature])

  const batchValidationError = useMemo(() => {
    if (pendingBatchItems.length === 0) return null
    if (pendingBatchItems.length > 20) {
      return 'A single atomic batch can contain at most 20 assignments.'
    }
    const seen = new Set<number>()
    let pilots = 0
    let copilots = 0
    for (const item of pendingBatchItems) {
      if (seen.has(item.crewId)) {
        return `Duplicate crew selection detected (Crew ID ${item.crewId}). Select distinct crew members.`
      }
      seen.add(item.crewId)
      if (item.role === 'PILOT' && ++pilots > 1) {
        return 'Only one PILOT assignment is allowed per batch.'
      }
      if (item.role === 'COPILOT' && ++copilots > 1) {
        return 'Only one COPILOT assignment is allowed per batch.'
      }
      if (item.eligibilityState === 'checking') {
        return 'Wait for all eligibility checks to finish before reviewing the batch.'
      }
      if (item.eligibilityState !== 'eligible') {
        return `Remove or replace ineligible selection for ${item.crewName} before confirming the batch.`
      }
    }
    return null
  }, [pendingBatchItems])

  async function handleConfirmBatch() {
    if (batchSubmittingRef.current) return
    if (!canAssign || pendingBatchItems.length === 0 || batchValidationError) return
    batchSubmittingRef.current = true
    setBatchSubmitting(true)
    setBatchFeedback(null)
    setNotification(null)
    const count = pendingBatchItems.length
    const requestPayload = {
      assignments: pendingBatchItems.map(item => ({
        crewId: item.crewId,
        assignedRole: item.role,
      })),
    }
    try {
      await flightService.assignBatch(flight, requestPayload)
      setSelectedBySlot({})
      setEligibilityBySlot({})
      setReviewOpen(false)
      setNotification({
        type: 'success',
        message: `All ${count} crew assignment${count === 1 ? '' : 's'} were committed atomically.`,
      })
      reload()
    } catch (err) {
      const norm = normalizeApiError(err)
      setBatchFeedback({
        error: norm,
        failures: norm.code === 'BATCH_ASSIGNMENT_REJECTED' ? (norm.failures ?? []) : [],
      })
      setReviewOpen(false)
      if (norm.code === 'BATCH_ASSIGNMENT_REJECTED') {
        setSelectedBySlot({})
        setEligibilityBySlot({})
        reload()
      } else if (norm.kind === 'stale-version') {
        setNotification({
          type: 'error',
          message: 'Flight information changed before confirmation. Fresh flight data and version have been loaded; review again before confirming.',
        })
        reload()
      } else if (norm.kind === 'not-found') {
        setNotification({
          type: 'error',
          message: norm.message || 'The flight or one of the selected crew members no longer exists. Data has been refreshed.',
        })
        reload()
      } else if (norm.kind === 'precondition') {
        setNotification({
          type: 'error',
          message: norm.message || 'Missing flight version precondition. Reload the page before confirming.',
        })
      } else {
        setNotification({
          type: 'error',
          message: norm.message || 'Batch assignment could not be completed. No automatic retry was sent.',
        })
      }
    } finally {
      batchSubmittingRef.current = false
      setBatchSubmitting(false)
    }
  }

  async function handleCancel(assignment: AssignmentView) {
    setCancelBusy(assignment.id)
    setNotification(null)
    try {
      await assignmentService.cancel(assignment)
      setNotification({
        type: 'success',
        message: `Assignment for Crew ID ${assignment.crewId} (${roleLabels[assignment.assignedRole]}) was cancelled. Vacancy reopened.`,
      })
      reload()
    } catch (err) {
      const norm = normalizeApiError(err)
      setNotification({
        type: 'error',
        message: norm.message || 'Failed to cancel assignment',
      })
    } finally {
      setCancelBusy(null)
    }
  }

  return (
    <div className="space-y-6">
      {/* Flight Selector Switcher */}
      <section
        className="rounded-xl border border-line bg-white p-4 shadow-card flex flex-wrap items-center justify-between gap-4"
        aria-label="Flight switcher"
      >
        <div className="flex items-center gap-3 flex-1 min-w-[280px]">
          <span className="text-xs font-semibold text-muted uppercase tracking-wider">
            Active Flight:
          </span>
          <select
            aria-label="Select active flight"
            className="control font-medium text-ink flex-1"
            value={flight.id}
            onChange={e => onSwitchFlight(Number(e.target.value))}
          >
            {allFlights.map(f => (
              <option key={f.id} value={f.id}>
                {f.flightNumber} ({f.sourceIataCode} → {f.destinationIataCode}) · {f.status} · Aircraft {f.aircraftRegistration}
              </option>
            ))}
          </select>
        </div>
        <div className="text-xs text-muted">
          Flight ID: <span className="font-semibold text-ink">{flight.id}</span>
        </div>
      </section>

      {/* Flight Information Panel */}
      <Panel title="Flight identity & aircraft specifications">
        <div className="grid gap-4 sm:grid-cols-2 lg:grid-cols-4">
          <div className="space-y-1">
            <span className="text-xs font-medium text-muted">Flight & Route</span>
            <p className="text-base font-bold text-ink">
              {flight.flightNumber} ({flight.sourceIataCode} → {flight.destinationIataCode})
            </p>
            <RecordStatus value={flight.status} />
          </div>
          <div className="space-y-1">
            <span className="text-xs font-medium text-muted">Schedule (UTC)</span>
            <p className="text-sm text-ink">
              <span className="font-semibold">Dep:</span> {utcDisplay(flight.departureTime)}
            </p>
            <p className="text-sm text-ink">
              <span className="font-semibold">Arr:</span> {utcDisplay(flight.arrivalTime)}
            </p>
          </div>
          <div className="space-y-1">
            <span className="text-xs font-medium text-muted">Assigned Aircraft</span>
            <p className="text-base font-bold text-ink">
              {flight.aircraftRegistration} ({selectedAircraft?.model ?? 'A320'})
            </p>
            <p className="text-xs text-muted">
              {selectedType?.model ?? 'Type'} · {selectedType?.manufacturer ?? 'Manufacturer'}
            </p>
          </div>
          <div className="space-y-1">
            <span className="text-xs font-medium text-muted">Seating & Staffing Baseline</span>
            <p className="text-sm text-ink">
              Capacity: <span className="font-semibold">{selectedType?.capacity ?? 'N/A'} pax</span>
            </p>
            <p className="text-xs text-muted">
              Standard: 1 Pilot · 1 Co-pilot · {minCabinCrew} Cabin crew ({totalRequired} total)
            </p>
          </div>
        </div>
      </Panel>

      {/* Staffing Requirements & Live Coverage Summary Table (Feature E) */}
      <Panel title="Flight crew staffing requirements & coverage">
        <div className="space-y-4">
          <div className="flex flex-wrap items-center justify-between gap-3 pb-3 border-b border-line">
            <div className="flex items-center gap-3">
              <span className="text-sm font-semibold text-ink">Coverage Status:</span>
              {coverage.minimumStaffingSatisfied ? (
                <span className="inline-flex items-center gap-1.5 px-3 py-1 rounded-full text-xs font-bold bg-emerald-100 text-emerald-800 border border-emerald-300">
                  <span className="h-2 w-2 rounded-full bg-emerald-600 animate-pulse" />
                  MINIMUM STAFFING SATISFIED
                </span>
              ) : (
                <span className="inline-flex items-center gap-1.5 px-3 py-1 rounded-full text-xs font-bold bg-amber-100 text-amber-800 border border-amber-300">
                  <span className="h-2 w-2 rounded-full bg-amber-600" />
                  INCOMPLETE STAFFING ({totalAssigned} / {totalRequired} assigned)
                </span>
              )}
            </div>
            <div className="text-xs text-muted">
              Progress: <span className="font-bold text-ink">{totalAssigned}</span> of{' '}
              <span className="font-bold text-ink">{totalRequired}</span> crew positions filled
            </div>
          </div>

          {/* Progress Bar */}
          <div className="w-full bg-slate-100 rounded-full h-2.5 overflow-hidden border border-line">
            <div
              className={`h-2.5 rounded-full transition-all duration-300 ${
                coverage.minimumStaffingSatisfied ? 'bg-emerald-600' : 'bg-teal'
              }`}
              style={{ width: `${Math.min(100, Math.round((totalAssigned / totalRequired) * 100))}%` }}
            />
          </div>

          {/* Requirements Table */}
          <div className="overflow-x-auto rounded-lg border border-line bg-white">
            <table className="w-full text-left text-sm" aria-label="Crew requirements table">
              <thead className="bg-sand/40 border-b border-line text-xs font-semibold text-muted uppercase tracking-wider">
                <tr>
                  <th className="p-3">Role</th>
                  <th className="p-3 text-right">Required</th>
                  <th className="p-3 text-right">Assigned</th>
                  <th className="p-3 text-right">Missing</th>
                  <th className="p-3 text-center">Status</th>
                </tr>
              </thead>
              <tbody className="divide-y divide-line">
                <tr className="hover:bg-sand/20">
                  <td className="p-3 font-medium text-ink">Captain / Pilot in Command (PILOT)</td>
                  <td className="p-3 text-right font-semibold">{requiredPilots}</td>
                  <td className="p-3 text-right font-semibold text-teal">{activePilots.length}</td>
                  <td className="p-3 text-right font-semibold text-amber-700">{missingPilots}</td>
                  <td className="p-3 text-center">
                    {missingPilots === 0 ? (
                      <span className="text-xs font-semibold text-emerald-700 bg-emerald-50 px-2 py-0.5 rounded border border-emerald-200">
                        Satisfied
                      </span>
                    ) : (
                      <span className="text-xs font-semibold text-amber-700 bg-amber-50 px-2 py-0.5 rounded border border-amber-200">
                        1 Needed
                      </span>
                    )}
                  </td>
                </tr>
                <tr className="hover:bg-sand/20">
                  <td className="p-3 font-medium text-ink">First Officer / Co-Pilot (COPILOT)</td>
                  <td className="p-3 text-right font-semibold">{requiredCopilots}</td>
                  <td className="p-3 text-right font-semibold text-teal">{activeCopilots.length}</td>
                  <td className="p-3 text-right font-semibold text-amber-700">{missingCopilots}</td>
                  <td className="p-3 text-center">
                    {missingCopilots === 0 ? (
                      <span className="text-xs font-semibold text-emerald-700 bg-emerald-50 px-2 py-0.5 rounded border border-emerald-200">
                        Satisfied
                      </span>
                    ) : (
                      <span className="text-xs font-semibold text-amber-700 bg-amber-50 px-2 py-0.5 rounded border border-amber-200">
                        1 Needed
                      </span>
                    )}
                  </td>
                </tr>
                <tr className="hover:bg-sand/20">
                  <td className="p-3 font-medium text-ink">Cabin Crew (CABIN_CREW)</td>
                  <td className="p-3 text-right font-semibold">{minCabinCrew}</td>
                  <td className="p-3 text-right font-semibold text-teal">{activeCabinCrew.length}</td>
                  <td className="p-3 text-right font-semibold text-amber-700">{missingCabinCrew}</td>
                  <td className="p-3 text-center">
                    {missingCabinCrew === 0 ? (
                      <span className="text-xs font-semibold text-emerald-700 bg-emerald-50 px-2 py-0.5 rounded border border-emerald-200">
                        Satisfied
                      </span>
                    ) : (
                      <span className="text-xs font-semibold text-amber-700 bg-amber-50 px-2 py-0.5 rounded border border-amber-200">
                        {missingCabinCrew} Needed
                      </span>
                    )}
                  </td>
                </tr>
              </tbody>
            </table>
          </div>

          {coverage.reasons.length > 0 && (
            <div className="rounded-lg border border-amber-200 bg-amber-50/60 p-3 text-xs text-amber-900 space-y-1">
              <span className="font-bold">Pending Scheduling Requirements:</span>
              <ul className="list-disc list-inside space-y-0.5 pl-1">
                {coverage.reasons.map((r, i) => (
                  <li key={i}>{r.explanation}</li>
                ))}
              </ul>
            </div>
          )}
        </div>
      </Panel>

      {/* Active Assignments List (Feature F) */}
      <Panel title={`Currently assigned flight crew (${activeAssignments.length} active)`}>
        {activeAssignments.length === 0 ? (
          <div className="rounded-lg border border-dashed border-line p-6 text-center text-sm text-muted">
            {canAssign
              ? 'No crew members are currently assigned to this flight. Use the guided slots below to assign eligible crew.'
              : 'No crew members are currently assigned to this flight.'}
          </div>
        ) : (
          <div className="grid gap-3 sm:grid-cols-2 lg:grid-cols-4">
            {activeAssignments.map(a => {
              const member = crew.find(c => c.id === a.crewId)
              return (
                <div
                  key={a.id}
                  className="rounded-xl border border-line bg-white p-4 shadow-sm space-y-2 flex flex-col justify-between"
                >
                  <div className="space-y-1">
                    <div className="flex items-center justify-between">
                      <span className="text-xs font-semibold text-teal uppercase tracking-wider">
                        {roleLabels[a.assignedRole]}
                      </span>
                      <span className="text-xs font-medium text-emerald-700 bg-emerald-50 px-2 py-0.5 rounded">
                        Active
                      </span>
                    </div>
                    <p className="text-sm font-bold text-ink">{member?.name ?? `Crew ${a.crewId}`}</p>
                    <p className="text-xs text-muted">Licence: {member?.licenseNo ?? 'N/A'}</p>
                    <p className="text-xs text-muted">
                      Duty: {utcDisplay(a.dutyStartTime)} to {utcDisplay(a.dutyEndTime)}
                    </p>
                  </div>
                  <div className="pt-2 border-t border-line flex items-center justify-between">
                    <span className="text-xs text-muted">ID: {a.id}</span>
                    {flight.status === 'COMPLETED' ? (
                      <span className="text-xs text-muted">Flight completed (read-only)</span>
                    ) : (
                      <Button
                        secondary
                        className="text-xs py-1 px-2 text-red-600 hover:text-red-700"
                        disabled={cancelBusy === a.id}
                        onClick={() => handleCancel(a)}
                      >
                        {cancelBusy === a.id ? 'Cancelling...' : 'Cancel assignment'}
                      </Button>
                    )}
                  </div>
                </div>
              )
            })}
          </div>
        )}
      </Panel>

      {/* Guided Role-Specific Assignment Section (Feature C & D) */}
      <Panel title="Guided role-specific crew assignment">
        {!canAssign ? (
          <div
            role="status"
            data-testid={flight.status !== 'SCHEDULED' ? 'terminal-flight-notice' : 'departed-flight-notice'}
            className="rounded-xl border border-slate-200 bg-slate-50 p-4 text-sm text-slate-700"
          >
            <p className="font-semibold text-ink">
              {flight.status !== 'SCHEDULED'
                ? `Flight ${flight.flightNumber} is ${flight.status.toLowerCase()} (read-only).`
                : `Flight ${flight.flightNumber} has reached or passed its scheduled departure time (${utcDisplay(flight.departureTime)}).`}
            </p>
            <p className="mt-1 text-xs text-muted">
              {flight.status === 'COMPLETED'
                ? 'Only scheduled flights before their departure time can receive new crew assignments, and completed-flight assignments cannot be cancelled. Historical records remain visible below.'
                : flight.status !== 'SCHEDULED'
                  ? 'Only scheduled flights before their departure time can receive new crew assignments. Existing assignment records remain visible below for audit history.'
                  : 'New assignments and reassignments are blocked at or after scheduled departure. Existing assignment history remains visible below, and cancellation of active assignments stays available while the flight is not completed.'}
            </p>
          </div>
        ) : (
          <>
            <p className="text-xs text-muted mb-4">
              Select eligible candidates from ranked recommendations or role-specific dropdowns. Recommendations are advisory read-only snapshots. You can assign a single slot individually or review and submit all selected slots atomically in one transaction.
            </p>

            {/* Atomic Multi-Crew Batch Review & Confirmation */}
            {pendingBatchItems.length > 0 && (
              <section
                aria-label="Atomic roster review"
                data-testid="batch-review-panel"
                className="mb-6 rounded-xl border border-teal/30 bg-teal/5 p-4 space-y-3"
              >
                <div className="flex flex-wrap items-center justify-between gap-3">
                  <div>
                    <h4 className="text-sm font-bold text-ink">
                      Atomic multi-crew assignment ({pendingBatchItems.length} selected)
                    </h4>
                    <p className="text-xs text-muted">
                      All selected assignments succeed together or none are persisted. Flight version {flight.id}:{flight.version} protects against flight edits; the server revalidates all scheduling rules under database locks.
                    </p>
                  </div>
                  {!reviewOpen && (
                    <Button
                      type="button"
                      className="w-full sm:w-auto"
                      disabled={Boolean(batchValidationError) || batchSubmitting}
                      onClick={() => {
                        setBatchFeedback(null)
                        setReviewOpen(true)
                      }}
                    >
                      Review selected crew ({pendingBatchItems.length})
                    </Button>
                  )}
                </div>

                {batchValidationError && (
                  <p role="alert" className="text-xs font-medium text-amber-800 bg-amber-50 border border-amber-200 rounded-lg p-2.5">
                    {batchValidationError}
                  </p>
                )}

                {reviewOpen && (
                  <div
                    data-testid="batch-review-summary"
                    className="rounded-lg border border-line bg-white p-4 space-y-3"
                  >
                    <div className="space-y-1">
                      <p className="text-sm font-bold text-ink">
                        Review roster for {flight.flightNumber} ({flight.sourceIataCode} → {flight.destinationIataCode})
                      </p>
                      <p className="text-xs text-muted">
                        Departure: {utcDisplay(flight.departureTime)} · Total assignments: {pendingBatchItems.length}
                      </p>
                      <p className="text-xs font-medium text-amber-900 bg-amber-50 border border-amber-200 rounded p-2">
                        All {pendingBatchItems.length} assignments succeed together or none are persisted. Rankings and eligibility previews are advisory until server confirmation.
                      </p>
                    </div>
                    <ul className="divide-y divide-line border border-line rounded-lg text-xs">
                      {pendingBatchItems.map((item, idx) => (
                        <li key={item.slotKey} className="p-2.5 flex flex-wrap items-center justify-between gap-2">
                          <div>
                            <span className="font-bold text-ink">#{idx + 1} {item.crewName}</span>{' '}
                            <span className="text-muted">({item.licenseNo} · ID {item.crewId})</span>
                          </div>
                          <span className="font-semibold text-teal">{roleLabels[item.role]}</span>
                        </li>
                      ))}
                    </ul>
                    <div className="flex flex-wrap items-center justify-end gap-2 pt-1">
                      <Button
                        type="button"
                        secondary
                        disabled={batchSubmitting}
                        onClick={() => setReviewOpen(false)}
                      >
                        Cancel / Back
                      </Button>
                      <Button
                        type="button"
                        disabled={batchSubmitting || Boolean(batchValidationError)}
                        onClick={() => void handleConfirmBatch()}
                      >
                        {batchSubmitting
                          ? 'Confirming...'
                          : `Confirm all ${pendingBatchItems.length} assignments`}
                      </Button>
                    </div>
                  </div>
                )}
              </section>
            )}

            <div className="space-y-6">
              {/* Slot: Pilot in Command */}
              <RoleAssignmentSlot
                slotKey="PILOT-0"
                slotTitle="Captain / Pilot in Command (PILOT)"
                role="PILOT"
                flight={flight}
                crewList={crew}
                activeAssignments={activeAssignments}
                recommendations={recommendationsByRole.PILOT}
                onRetryRecommendations={() => void fetchRoleRecommendations('PILOT')}
                selectedCrewId={selectedBySlot['PILOT-0'] ?? 0}
                blockedCrewIds={new Set(
                  Object.entries(selectedBySlot)
                    .filter(([key]) => key !== 'PILOT-0')
                    .map(([, crewId]) => crewId)
                )}
                onSelectionChange={handleSlotSelectionChange}
                onEligibilityChange={handleSlotEligibilityChange}
                onConflictRefresh={message => {
                  reload()
                  setNotification({ type: 'error', message })
                }}
                onAssigned={() => {
                  reload()
                  setNotification({ type: 'success', message: 'Captain / Pilot successfully assigned.' })
                }}
              />

              {/* Slot: First Officer / Co-Pilot */}
              <RoleAssignmentSlot
                slotKey="COPILOT-0"
                slotTitle="First Officer / Co-Pilot (COPILOT)"
                role="COPILOT"
                flight={flight}
                crewList={crew}
                activeAssignments={activeAssignments}
                recommendations={recommendationsByRole.COPILOT}
                onRetryRecommendations={() => void fetchRoleRecommendations('COPILOT')}
                selectedCrewId={selectedBySlot['COPILOT-0'] ?? 0}
                blockedCrewIds={new Set(
                  Object.entries(selectedBySlot)
                    .filter(([key]) => key !== 'COPILOT-0')
                    .map(([, crewId]) => crewId)
                )}
                onSelectionChange={handleSlotSelectionChange}
                onEligibilityChange={handleSlotEligibilityChange}
                onConflictRefresh={message => {
                  reload()
                  setNotification({ type: 'error', message })
                }}
                onAssigned={() => {
                  reload()
                  setNotification({ type: 'success', message: 'First Officer / Co-Pilot successfully assigned.' })
                }}
              />

              {/* Slots: Cabin Crew (Dynamic based on minCabinCrew) */}
              {Array.from({ length: minCabinCrew }).map((_, index) => {
                const slotKey = `CABIN_CREW-${index}`
                return (
                  <RoleAssignmentSlot
                    key={`cabin-${index}`}
                    slotKey={slotKey}
                    slotTitle={`Cabin Crew Position ${index + 1} of ${minCabinCrew} (CABIN_CREW)`}
                    role="CABIN_CREW"
                    slotIndex={index}
                    flight={flight}
                    crewList={crew}
                    activeAssignments={activeAssignments}
                    recommendations={recommendationsByRole.CABIN_CREW}
                    onRetryRecommendations={() => void fetchRoleRecommendations('CABIN_CREW')}
                    selectedCrewId={selectedBySlot[slotKey] ?? 0}
                    blockedCrewIds={new Set(
                      Object.entries(selectedBySlot)
                        .filter(([key]) => key !== slotKey)
                        .map(([, crewId]) => crewId)
                    )}
                    onSelectionChange={handleSlotSelectionChange}
                    onEligibilityChange={handleSlotEligibilityChange}
                    onConflictRefresh={message => {
                      reload()
                      setNotification({ type: 'error', message })
                    }}
                    onAssigned={() => {
                      reload()
                      setNotification({
                        type: 'success',
                        message: `Cabin Crew Position ${index + 1} successfully assigned.`,
                      })
                    }}
                  />
                )
              })}
            </div>
          </>
        )}
      </Panel>

      {/* Assignment History Audit Log (Feature F) */}
      <Panel title="Flight assignment audit history">
        <p className="text-xs text-muted mb-3">
          Historical and active assignments for this flight. Cancelled assignments preserve historical records and audit versions.
        </p>
        <Register
          headings={['Assignment ID', 'Crew Member', 'Role', 'Duty Window', 'Status', 'Created']}
          empty={!assignments.length}
        >
          {assignments.map(a => {
            const member = crew.find(c => c.id === a.crewId)
            return (
              <tr key={a.id} className="border-b border-line transition-colors hover:bg-sand/30">
                <Cell>
                  <RecordLink to={`/assignments/${a.id}`}>Assignment {a.id}</RecordLink>
                </Cell>
                <Cell>{member?.name ?? `Crew ${a.crewId}`}</Cell>
                <Cell>{roleLabels[a.assignedRole]}</Cell>
                <Cell>
                  {utcDisplay(a.dutyStartTime)} to {utcDisplay(a.dutyEndTime)}
                </Cell>
                <Cell>
                  <RecordStatus value={a.status} />
                </Cell>
                <Cell>{utcDisplay(a.createdAt)}</Cell>
              </tr>
            )
          })}
        </Register>
      </Panel>
    </div>
  )
}

function RoleAssignmentSlot({
  slotKey,
  slotTitle,
  role,
  slotIndex = 0,
  flight,
  crewList,
  activeAssignments,
  recommendations,
  onRetryRecommendations,
  selectedCrewId,
  blockedCrewIds,
  onSelectionChange,
  onEligibilityChange,
  onConflictRefresh,
  onAssigned,
}: {
  slotKey: string
  slotTitle: string
  role: BackendCrewRole
  slotIndex?: number
  flight: FlightView
  crewList: CrewView[]
  activeAssignments: AssignmentView[]
  recommendations?: RoleRecommendationState
  onRetryRecommendations: () => void
  selectedCrewId: number
  blockedCrewIds: Set<number>
  onSelectionChange: (slotKey: string, crewId: number) => void
  onEligibilityChange: (slotKey: string, state: 'idle' | 'checking' | 'eligible' | 'ineligible') => void
  onConflictRefresh: (message: string) => void
  onAssigned: () => void
}) {
  const roleAssignments = activeAssignments.filter(a => a.assignedRole === role)
  const currentAssigned = roleAssignments[slotIndex]

  const assignedCrewIds = new Set(activeAssignments.map(a => a.crewId))
  const candidateCrew = crewList
    .filter(c => c.role === role)
    .filter(c => !assignedCrewIds.has(c.id))

  const [preview, setPreview] = useState<{
    decision: EligibilityDecision
    request: AssignmentRequest
  } | null>(null)
  const [error, setError] = useState<NormalizedApiError | null>(null)
  const [checking, setChecking] = useState(false)
  const [submitting, setSubmitting] = useState(false)
  const generation = useRef(0)

  useEffect(() => {
    onSelectionChange(slotKey, 0)
    onEligibilityChange(slotKey, 'idle')
    setPreview(null)
    setError(null)
  }, [currentAssigned?.id, flight.id, slotKey, onSelectionChange, onEligibilityChange])

  async function handleCandidateChange(crewId: number) {
    if (crewId > 0 && blockedCrewIds.has(crewId)) {
      setError({
        kind: 'validation',
        status: null,
        code: 'DUPLICATE_SELECTION',
        message: 'This crew member is already selected in another open position on this page.',
        fieldErrors: [],
        eligibility: null,
        failures: null,
      })
      return
    }
    onSelectionChange(slotKey, crewId)
    setPreview(null)
    setError(null)
    if (!crewId) {
      onEligibilityChange(slotKey, 'idle')
      return
    }

    const ticket = ++generation.current
    setChecking(true)
    onEligibilityChange(slotKey, 'checking')
    const request: AssignmentRequest = {
      crewId,
      flightId: flight.id,
      assignedRole: role,
    }

    try {
      const response = await assignmentService.eligibility(request)
      if (ticket === generation.current) {
        setPreview({ decision: response.data, request })
        onEligibilityChange(slotKey, response.data.eligible ? 'eligible' : 'ineligible')
      }
    } catch (err) {
      if (ticket === generation.current) {
        setError(normalizeApiError(err))
        onEligibilityChange(slotKey, 'ineligible')
      }
    } finally {
      if (ticket === generation.current) {
        setChecking(false)
      }
    }
  }

  async function handleAssign() {
    if (!preview || !preview.decision.eligible) return
    setSubmitting(true)
    setError(null)
    try {
      await assignmentService.create(preview.request)
      onSelectionChange(slotKey, 0)
      setPreview(null)
      onAssigned()
    } catch (err) {
      const norm = normalizeApiError(err)
      setError(norm)
      if (norm.kind === 'conflict' || norm.kind === 'stale-version') {
        // Refresh coverage, assignments, and recommendations; never silently retry.
        onSelectionChange(slotKey, 0)
        setPreview(null)
        onConflictRefresh(
          norm.message ||
            'Assignment could not be completed because scheduling state changed. Recommendations and coverage have been refreshed.'
        )
      }
    } finally {
      setSubmitting(false)
    }
  }

  // Already filled slot view
  if (currentAssigned) {
    const member = crewList.find(c => c.id === currentAssigned.crewId)
    return (
      <div className="rounded-xl border border-emerald-200 bg-emerald-50/40 p-4 space-y-2">
        <div className="flex flex-wrap items-center justify-between gap-2">
          <span className="text-xs font-bold text-ink uppercase tracking-wider">{slotTitle}</span>
          <span className="text-xs font-semibold text-emerald-800 bg-emerald-100 px-2 py-0.5 rounded-full">
            ✓ Position Filled
          </span>
        </div>
        <p className="text-sm font-semibold text-ink">
          {member?.name ?? `Crew ${currentAssigned.crewId}`} ({member?.licenseNo ?? 'N/A'})
        </p>
        <p className="text-xs text-muted">
          Active duty window: {utcDisplay(currentAssigned.dutyStartTime)} to{' '}
          {utcDisplay(currentAssigned.dutyEndTime)}
        </p>
      </div>
    )
  }

  const recData = recommendations?.data ?? null
  const recLoading = recommendations?.loading ?? false
  const recError = recommendations?.error ?? null

  // Vacant slot view with ranked recommendations, role-specific dropdown & live validation
  return (
    <div
      data-testid={`slot-${slotKey}`}
      className="rounded-xl border border-line bg-white p-4 shadow-sm space-y-4"
    >
      <div className="flex flex-wrap items-center justify-between gap-2">
        <span className="text-xs font-bold text-ink uppercase tracking-wider">{slotTitle}</span>
        <span className="text-xs font-semibold text-amber-700 bg-amber-50 px-2 py-0.5 rounded-full border border-amber-200">
          Position Vacant
        </span>
      </div>

      {/* Explainable Ranked Recommendations */}
      <section
        aria-label={`Ranked recommendations for ${slotTitle}`}
        className="rounded-lg border border-line bg-sand/20 p-3 space-y-3"
      >
        <div className="flex flex-wrap items-center justify-between gap-2">
          <div>
            <h4 className="text-xs font-bold text-ink">
              Ranked eligible recommendations ({roleLabels[role]})
            </h4>
            {recData && (
              <p className="text-[11px] text-muted">
                Advisory snapshot evaluated at {utcDisplay(recData.evaluatedAt)} · Not a reservation · Inactive crew are excluded
              </p>
            )}
          </div>
          {recError && (
            <Button
              type="button"
              secondary
              className="text-xs py-1 px-2.5"
              onClick={onRetryRecommendations}
            >
              Retry recommendations
            </Button>
          )}
        </div>

        {recLoading && (
          <p role="status" className="text-xs text-teal animate-pulse">
            Loading ranked crew recommendations...
          </p>
        )}

        {recError && (
          <div role="alert" className="rounded-lg border border-red-200 bg-red-50 p-2.5 text-xs text-red-800">
            Could not load recommendations: {recError.message}
          </div>
        )}

        {recData && !recLoading && !recError && (
          <div className="space-y-2.5">
            {recData.eligibleCandidates.length === 0 ? (
              <p
                data-testid={`empty-eligible-${slotKey}`}
                className="rounded-lg border border-dashed border-line bg-white p-3 text-xs text-muted"
              >
                {recData.ineligibleCount === 0
                  ? `No active ${roleLabels[role]} candidates exist in the roster (inactive crew are excluded from recommendations).`
                  : `No eligible ${roleLabels[role]} candidates are currently available. Expand ineligible active candidates below to review blocking reasons.`}
              </p>
            ) : (
              <ul className="space-y-2" data-testid={`ranked-list-${slotKey}`}>
                {recData.eligibleCandidates.map((rec: CrewCandidateRecommendation) => {
                  const isSelectedHere = selectedCrewId === rec.crew.crewId
                  const isBlockedBySibling = blockedCrewIds.has(rec.crew.crewId)
                  return (
                    <li
                      key={rec.crew.crewId}
                      data-testid={`candidate-card-${slotKey}-${rec.crew.crewId}`}
                      className={`rounded-lg border p-3 bg-white flex flex-col sm:flex-row sm:items-center sm:justify-between gap-3 ${
                        isSelectedHere ? 'border-teal ring-1 ring-teal/40' : 'border-line'
                      }`}
                    >
                      <div className="space-y-1 min-w-0">
                        <div className="flex flex-wrap items-center gap-2">
                          <span className="inline-flex items-center px-2 py-0.5 rounded text-[11px] font-bold bg-teal/10 text-teal border border-teal/20">
                            Rank #{rec.rank ?? '—'}
                          </span>
                          <span className="text-sm font-semibold text-ink">{rec.crew.name}</span>
                          <span className="text-xs text-muted">
                            {rec.crew.licenseNo} · {rec.crew.experienceYears} yrs exp
                          </span>
                        </div>
                        <p className="text-xs text-slate-700">{rec.explanation}</p>
                        <div className="flex flex-wrap gap-x-4 gap-y-1 text-[11px] text-muted">
                          {rec.existingDutyLoad && (
                            <span>
                              <strong className="text-ink">Existing duty load:</strong>{' '}
                              7d {formatDuration(rec.existingDutyLoad.maximumRolling7Days)} · 24h{' '}
                              {formatDuration(rec.existingDutyLoad.maximumRolling24Hours)} · UTC day{' '}
                              {formatDuration(rec.existingDutyLoad.maximumUtcDay)}
                            </span>
                          )}
                          {rec.projectedDutyLoad && (
                            <span>
                              <strong className="text-ink">Projected duty load:</strong>{' '}
                              7d {formatDuration(rec.projectedDutyLoad.maximumRolling7Days)} · 24h{' '}
                              {formatDuration(rec.projectedDutyLoad.maximumRolling24Hours)} · UTC day{' '}
                              {formatDuration(rec.projectedDutyLoad.maximumUtcDay)}
                            </span>
                          )}
                        </div>
                      </div>
                      <div className="shrink-0">
                        <Button
                          type="button"
                          secondary={!isSelectedHere}
                          className="w-full sm:w-auto text-xs py-1.5 px-3"
                          aria-label={`Select ${rec.crew.name} (Rank #${rec.rank ?? '—'}) for ${slotTitle}`}
                          aria-pressed={isSelectedHere}
                          disabled={isBlockedBySibling || checking || submitting}
                          onClick={() => void handleCandidateChange(rec.crew.crewId)}
                        >
                          {isBlockedBySibling
                            ? 'Selected elsewhere'
                            : isSelectedHere
                              ? 'Selected'
                              : 'Select'}
                        </Button>
                      </div>
                    </li>
                  )
                })}
              </ul>
            )}

            {/* Separate collapsible section for ineligible active candidates */}
            {recData.ineligibleCandidates.length > 0 && (
              <details
                data-testid={`ineligible-section-${slotKey}`}
                className="rounded-lg border border-amber-200 bg-amber-50/50 p-2.5 text-xs text-amber-950"
              >
                <summary className="cursor-pointer font-semibold select-none focus:outline-none focus-visible:ring-2 focus-visible:ring-teal rounded">
                  Ineligible active candidates ({recData.ineligibleCandidates.length}) — not selectable
                </summary>
                <p className="mt-1.5 text-[11px] text-amber-900/80">
                  Inactive crew are intentionally excluded from recommendation results.
                </p>
                <ul className="mt-2 space-y-2">
                  {recData.ineligibleCandidates.map((rec: CrewCandidateRecommendation) => (
                    <li
                      key={rec.crew.crewId}
                      data-testid={`ineligible-card-${slotKey}-${rec.crew.crewId}`}
                      className="rounded border border-amber-200 bg-white p-2.5 space-y-1"
                    >
                      <div className="flex flex-wrap items-center gap-2">
                        <span className="font-semibold text-ink">{rec.crew.name}</span>
                        <span className="text-[11px] text-muted">{rec.crew.licenseNo}</span>
                        <span className="text-[10px] font-semibold uppercase tracking-wide text-amber-800 bg-amber-100 px-1.5 py-0.5 rounded">
                          Ineligible
                        </span>
                      </div>
                      <p className="text-[11px] text-amber-900">{rec.explanation}</p>
                      {rec.reasons.length > 0 && (
                        <ul className="list-disc list-inside space-y-0.5 pl-1 text-[11px] text-amber-900">
                          {rec.reasons.map((r, i) => (
                            <li key={i}>
                              <span className="font-semibold">{r.code}:</span> {r.explanation}
                            </li>
                          ))}
                        </ul>
                      )}
                    </li>
                  ))}
                </ul>
              </details>
            )}

            <p className="text-[11px] text-muted">{recData.policyNotice}</p>
          </div>
        )}
      </section>

      <div className="grid gap-3 sm:grid-cols-3 items-end">
        <div className="sm:col-span-2">
          <label className="text-xs font-medium text-slate-700 block mb-1">
            Select candidate ({roleLabels[role]} roster)
          </label>
          <select
            aria-label={`Select candidate for ${slotTitle}`}
            className="control w-full"
            value={selectedCrewId || ''}
            onChange={e => handleCandidateChange(Number(e.target.value))}
            disabled={checking || submitting}
          >
            <option value="">-- Choose {roleLabels[role]} candidate --</option>
            {candidateCrew.map(c => {
              const blocked = blockedCrewIds.has(c.id)
              return (
                <option key={c.id} value={c.id} disabled={blocked}>
                  {c.name} ({c.licenseNo}) · {c.experienceYears} yrs exp · {c.active ? 'Active' : 'Inactive'}
                  {blocked ? ' · Selected in another slot' : ''}
                </option>
              )
            })}
          </select>
        </div>

        <div>
          <Button
            type="button"
            className="w-full"
            disabled={!preview?.decision.eligible || submitting || checking}
            onClick={handleAssign}
          >
            {submitting ? 'Assigning...' : checking ? 'Checking...' : `Assign ${roleLabels[role]}`}
          </Button>
        </div>
      </div>

      {checking && (
        <p className="text-xs text-teal animate-pulse">
          Evaluating backend scheduling rules, aircraft qualifications & duty windows...
        </p>
      )}

      {error && (
        <div role="alert" className="rounded-lg border border-red-200 bg-red-50 p-3 text-xs text-red-800 space-y-1">
          <span className="font-bold">Backend Scheduling Conflict / Error:</span>
          <p>{error.message}</p>
        </div>
      )}

      {preview && (
        <div className="space-y-2 pt-2">
          {preview.decision.eligible ? (
            <div
              data-testid="eligibility-eligible"
              className="rounded-lg border border-emerald-200 bg-emerald-50/70 p-3 text-xs text-emerald-900 space-y-1.5"
            >
              <div className="flex items-center gap-2 font-bold text-emerald-800">
                <span className="h-2 w-2 rounded-full bg-emerald-600" />
                <span>Backend Eligibility Check Passed — Ready to Assign</span>
              </div>
              {preview.decision.dutyWindow && (
                <p className="text-emerald-800">
                  Calculated Duty Window: {utcDisplay(preview.decision.dutyWindow.start)} to{' '}
                  {utcDisplay(preview.decision.dutyWindow.end)}
                </p>
              )}
              {preview.decision.dutyLoad && (
                <p className="text-emerald-900/80 text-[11px]">
                  Projected Duty Load: 24h {formatDuration(preview.decision.dutyLoad.maximumRolling24Hours)} · 7d{' '}
                  {formatDuration(preview.decision.dutyLoad.maximumRolling7Days)} · UTC day{' '}
                  {formatDuration(preview.decision.dutyLoad.maximumUtcDay)}
                </p>
              )}
              <p className="text-[11px] text-emerald-800/80">{preview.decision.policyNotice}</p>
            </div>
          ) : (
            <div
              data-testid="eligibility-ineligible"
              className="rounded-lg border border-amber-200 bg-amber-50 p-3 text-xs text-amber-900 space-y-1.5"
            >
              <div className="flex items-center gap-2 font-bold text-amber-800">
                <span className="h-2 w-2 rounded-full bg-amber-600" />
                <span>Candidate Ineligible for this Flight</span>
              </div>
              <ul className="list-disc list-inside space-y-1 pl-1">
                {preview.decision.reasons.map((r, i) => (
                  <li key={i}>
                    <span className="font-semibold">{r.code}:</span> {r.explanation}
                  </li>
                ))}
              </ul>
              <p className="text-[11px] text-amber-800/80">{preview.decision.policyNotice}</p>
            </div>
          )}
        </div>
      )}
    </div>
  )
}
