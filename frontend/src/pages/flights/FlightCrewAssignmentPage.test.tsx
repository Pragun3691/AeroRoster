import { AxiosError } from 'axios'
import { render, screen, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { MemoryRouter, Route, Routes } from 'react-router-dom'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { FlightCrewAssignmentPage } from './FlightCrewAssignmentPage'
import { eligible, failure, mockApi, policy } from '../../test/liveApi'
import type { ApiBatchFailure, BackendCrewRole, CandidateRecommendationsView } from '../../types/api'

const batchFailureResponse = (status: number, code: string, message: string, failures: ApiBatchFailure[] | null = null) =>
  new AxiosError('failure', undefined, undefined, undefined, {
    status,
    statusText: '',
    headers: {},
    config: { headers: {} } as never,
    data: {
      code,
      message,
      timestamp: '2026-11-18T12:00:00Z',
      path: '/api/v1/flights/1/assignments/batch',
      fieldErrors: [],
      eligibility: null,
      failures,
    },
  })

let api: ReturnType<typeof mockApi>
beforeEach(() => {
  vi.useFakeTimers({ shouldAdvanceTime: true })
  vi.setSystemTime(new Date('2026-11-18T12:00:00Z'))
  api = mockApi()
})
afterEach(() => {
  vi.useRealTimers()
  vi.restoreAllMocks()
})

const renderPage = (flightId = 1) =>
  render(
    <MemoryRouter initialEntries={[`/flights/${flightId}/assign`]}>
      <Routes>
        <Route path="/flights/:flightId/assign" element={<FlightCrewAssignmentPage />} />
      </Routes>
    </MemoryRouter>
  )

describe('Guided flight crew assignment workflow', () => {
  it('loads flight details, aircraft type specs and staffing requirements', async () => {
    renderPage(1)
    expect(await screen.findByText('Guided flight crew assignment')).toBeInTheDocument()
    expect(screen.getAllByText(/AR101/).length).toBeGreaterThan(0)
    expect(screen.getAllByText(/VT-LIVE/).length).toBeGreaterThan(0)
    expect(screen.getByText('Flight crew staffing requirements & coverage')).toBeInTheDocument()
    expect(screen.getByText(/INCOMPLETE STAFFING/)).toBeInTheDocument()
    expect(screen.getAllByText('Captain / Pilot in Command (PILOT)').length).toBeGreaterThan(0)
    expect(screen.getAllByText('First Officer / Co-Pilot (COPILOT)').length).toBeGreaterThan(0)
  })

  it('renders currently assigned crew and allows cancelling active assignments', async () => {
    renderPage(1)
    expect(await screen.findByText(/Currently assigned flight crew/)).toBeInTheDocument()
    expect(screen.getAllByText('Aarav Mehta').length).toBeGreaterThan(0)

    const cancelButton = screen.getByRole('button', { name: 'Cancel assignment' })
    expect(cancelButton).toBeInTheDocument()

    await userEvent.click(cancelButton)
    expect(api.put).toHaveBeenCalledWith(
      '/assignments/1/cancellation',
      {},
      { headers: { 'X-Expected-Version': '1:6' } }
    )
    expect(await screen.findByText(/Assignment for Crew ID 1.*cancelled/)).toBeInTheDocument()
  })

  it('evaluates candidate eligibility via backend and enables assignment when eligible', async () => {
    renderPage(1)
    expect(await screen.findByText('Guided flight crew assignment')).toBeInTheDocument()

    api.post.mockResolvedValueOnce({
      data: {
        ...eligible,
        eligible: true,
        dutyWindow: { start: '2026-11-19T07:12:13Z', end: '2026-11-19T10:50:00Z' },
        dutyLoad: { maximumRolling24Hours: 'PT3H38M', maximumRolling7Days: 'PT3H38M', maximumUtcDay: 'PT3H38M' },
      },
    } as never)

    const copilotSelect = screen.getByLabelText(/Select candidate for First Officer \/ Co-Pilot/)
    expect(copilotSelect).toBeInTheDocument()
    await userEvent.selectOptions(copilotSelect, '2')

    expect(api.post).toHaveBeenCalledWith('/assignments/eligibility', {
      crewId: 2,
      flightId: 1,
      assignedRole: 'COPILOT',
    })

    expect(await screen.findByTestId('eligibility-eligible')).toBeInTheDocument()
    expect(screen.getByText(/Backend Eligibility Check Passed/)).toBeInTheDocument()

    const assignButton = screen.getByRole('button', { name: 'Assign Co-pilot' })
    expect(assignButton).toBeEnabled()

    api.post.mockResolvedValueOnce({
      data: {
        id: 2,
        crewId: 2,
        flightId: 1,
        flightNumber: 'AR101',
        assignedRole: 'COPILOT',
        dutyStartTime: '2026-11-19T07:12:13Z',
        dutyEndTime: '2026-11-19T10:50:00Z',
        status: 'ACTIVE',
        createdAt: '2026-11-20T00:00:00Z',
        version: 1,
      },
    } as never)

    await userEvent.click(assignButton)
    expect(api.post).toHaveBeenCalledWith('/assignments', {
      crewId: 2,
      flightId: 1,
      assignedRole: 'COPILOT',
    })
  })

  it('displays backend rejection reasons when candidate is ineligible and prevents assignment', async () => {
    renderPage(1)
    expect(await screen.findByText('Guided flight crew assignment')).toBeInTheDocument()

    api.post.mockResolvedValueOnce({
      data: {
        ...eligible,
        eligible: false,
        reasons: [
          {
            code: 'MISSING_QUALIFICATION',
            explanation: 'Crew lacks the aircraft-type qualification for the requested role',
          },
          {
            code: 'CREW_INACTIVE',
            explanation: 'Crew member must be active',
          },
        ],
      },
    } as never)

    const copilotSelect = screen.getByLabelText(/Select candidate for First Officer \/ Co-Pilot/)
    await userEvent.selectOptions(copilotSelect, '2')

    expect(await screen.findByTestId('eligibility-ineligible')).toBeInTheDocument()
    expect(screen.getByText(/Candidate Ineligible for this Flight/)).toBeInTheDocument()
    expect(
      screen.getByText(/Crew lacks the aircraft-type qualification for the requested role/)
    ).toBeInTheDocument()

    const assignButton = screen.getByRole('button', { name: 'Assign Co-pilot' })
    expect(assignButton).toBeDisabled()
    expect(within(screen.getByTestId('eligibility-ineligible')).getByText(eligible.policyNotice)).toBeInTheDocument()
  })

  it('displays policyNotice and readable maximumUtcDay on eligible preview', async () => {
    renderPage(1)
    expect(await screen.findByText('Guided flight crew assignment')).toBeInTheDocument()

    api.post.mockResolvedValueOnce({
      data: {
        ...eligible,
        dutyLoad: {
          maximumRolling24Hours: 'PT3H30M',
          maximumRolling7Days: 'PT10H',
          maximumUtcDay: 'PT3H30M',
        },
      },
    } as never)

    const copilotSelect = screen.getByLabelText(/Select candidate for First Officer \/ Co-Pilot/)
    await userEvent.selectOptions(copilotSelect, '2')

    const panel = await screen.findByTestId('eligibility-eligible')
    expect(panel).toHaveTextContent(eligible.policyNotice)
    expect(panel).toHaveTextContent(/24h 3h 30m/i)
    expect(panel).toHaveTextContent(/7d 10h/i)
    expect(panel).toHaveTextContent(/UTC day 3h 30m/i)
  })

  it('shows read-only notice and hides assignment/cancel controls on COMPLETED flights', async () => {
    const origGet = api.get.getMockImplementation()!
    api.get.mockImplementation(async (url, ...rest) => {
      const res = (await origGet(url, ...rest)) as { data: Record<string, unknown> }
      if (url === '/flights/1') {
        return { ...res, data: { ...res.data, status: 'COMPLETED' } }
      }
      return res
    })

    renderPage(1)
    expect(await screen.findByTestId('terminal-flight-notice')).toBeInTheDocument()
    expect(screen.getByText(/is completed \(read-only\)/i)).toBeInTheDocument()
    expect(screen.queryByLabelText(/Select candidate for/)).not.toBeInTheDocument()
    expect(screen.queryByRole('button', { name: 'Cancel assignment' })).not.toBeInTheDocument()
    expect(screen.getByText(/Flight completed \(read-only\)/i)).toBeInTheDocument()
  })

  it('keeps assignment controls enabled for a future SCHEDULED flight', async () => {
    const futureDep = new Date(Date.now() + 3_600_000).toISOString()
    const origGet = api.get.getMockImplementation()!
    api.get.mockImplementation(async (url, ...rest) => {
      const res = (await origGet(url, ...rest)) as { data: Record<string, unknown> }
      if (url === '/flights/1') {
        return { ...res, data: { ...res.data, status: 'SCHEDULED', departureTime: futureDep } }
      }
      return res
    })

    renderPage(1)
    expect(await screen.findByLabelText(/Select candidate for First Officer \/ Co-Pilot/)).toBeInTheDocument()
    expect(screen.queryByTestId('departed-flight-notice')).not.toBeInTheDocument()
  })

  it('shows departed notice at exact departure while keeping cancel available', async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true })
    const now = new Date('2026-12-22T12:00:00Z')
    vi.setSystemTime(now)
    try {
      const origGet = api.get.getMockImplementation()!
      api.get.mockImplementation(async (url, ...rest) => {
        const res = (await origGet(url, ...rest)) as { data: Record<string, unknown> }
        if (url === '/flights/1') {
          return { ...res, data: { ...res.data, status: 'SCHEDULED', departureTime: now.toISOString() } }
        }
        return res
      })

      renderPage(1)
      expect(await screen.findByTestId('departed-flight-notice')).toBeInTheDocument()
      expect(screen.queryByLabelText(/Select candidate for/)).not.toBeInTheDocument()
      expect(screen.getByRole('button', { name: 'Cancel assignment' })).toBeInTheDocument()
    } finally {
      vi.useRealTimers()
    }
  })

  it('shows departed notice for a past-departure SCHEDULED flight while keeping cancel available', async () => {
    const pastDep = new Date(Date.now() - 3_600_000).toISOString()
    const origGet = api.get.getMockImplementation()!
    api.get.mockImplementation(async (url, ...rest) => {
      const res = (await origGet(url, ...rest)) as { data: Record<string, unknown> }
      if (url === '/flights/1') {
        return { ...res, data: { ...res.data, status: 'SCHEDULED', departureTime: pastDep } }
      }
      return res
    })

    renderPage(1)
    expect(await screen.findByTestId('departed-flight-notice')).toBeInTheDocument()
    expect(screen.queryByLabelText(/Select candidate for/)).not.toBeInTheDocument()
    expect(screen.getByRole('button', { name: 'Cancel assignment' })).toBeInTheDocument()
  })

  it('renders ranked candidates in exact backend order, deduplicates CABIN_CREW requests, and skips filled cockpit role', async () => {
    const cabinRec: CandidateRecommendationsView = {
      flightId: 1,
      role: 'CABIN_CREW',
      flightStatus: 'SCHEDULED',
      evaluatedAt: '2026-11-18T12:00:00Z',
      policy,
      policyNotice: eligible.policyNotice,
      eligibleCount: 2,
      ineligibleCount: 1,
      eligibleCandidates: [
        {
          crew: { crewId: 30, name: 'Maya Fresh', licenseNo: 'CC-30', role: 'CABIN_CREW', active: true, experienceYears: 5 },
          eligible: true,
          rank: 1,
          dutyWindow: { start: '2026-11-19T07:12:13Z', end: '2026-11-19T10:50:00Z' },
          existingDutyLoad: { maximumRolling24Hours: 'PT0S', maximumRolling7Days: 'PT2H', maximumUtcDay: 'PT0S' },
          projectedDutyLoad: { maximumRolling24Hours: 'PT3H38M', maximumRolling7Days: 'PT5H38M', maximumUtcDay: 'PT3H38M' },
          reasons: [],
          explanation: 'Rank 1 eligible candidate by existing scheduled duty load: 7d 2h, 24h 0m, UTC day 0m (tie-break: crew ID ascending).',
        },
        {
          crew: { crewId: 12, name: 'Riya Busy', licenseNo: 'CC-12', role: 'CABIN_CREW', active: true, experienceYears: 8 },
          eligible: true,
          rank: 2,
          dutyWindow: { start: '2026-11-19T07:12:13Z', end: '2026-11-19T10:50:00Z' },
          existingDutyLoad: { maximumRolling24Hours: 'PT4H', maximumRolling7Days: 'PT8H', maximumUtcDay: 'PT4H' },
          projectedDutyLoad: { maximumRolling24Hours: 'PT7H38M', maximumRolling7Days: 'PT11H38M', maximumUtcDay: 'PT7H38M' },
          reasons: [],
          explanation: 'Rank 2 eligible candidate by existing scheduled duty load: 7d 8h, 24h 4h, UTC day 4h (tie-break: crew ID ascending).',
        },
      ],
      ineligibleCandidates: [
        {
          crew: { crewId: 40, name: 'Dev Blocked', licenseNo: 'CC-40', role: 'CABIN_CREW', active: true, experienceYears: 2 },
          eligible: false,
          rank: null,
          dutyWindow: { start: '2026-11-19T07:12:13Z', end: '2026-11-19T10:50:00Z' },
          existingDutyLoad: { maximumRolling24Hours: 'PT0S', maximumRolling7Days: 'PT0S', maximumUtcDay: 'PT0S' },
          projectedDutyLoad: { maximumRolling24Hours: 'PT3H38M', maximumRolling7Days: 'PT3H38M', maximumUtcDay: 'PT3H38M' },
          reasons: [{ code: 'QUALIFICATION_EXPIRED', explanation: 'Qualification expired before arrival date' }],
          explanation: 'Ineligible (1 blocker): Qualification expired before arrival date',
        },
      ],
    }

    const origGet = api.get.getMockImplementation()!
    api.get.mockImplementation(async (url, config) => {
      const role = (config?.params as { role?: BackendCrewRole } | undefined)?.role
      if (url === '/flights/1/candidates' && role === 'CABIN_CREW') {
        return { data: cabinRec }
      }
      return origGet(url, config)
    })

    renderPage(1)
    const list = await screen.findByTestId('ranked-list-CABIN_CREW-0')
    const items = within(list).getAllByRole('listitem')
    // Must preserve exact backend order: crewId 30 (Rank #1) before crewId 12 (Rank #2).
    expect(items[0]).toHaveTextContent('Rank #1')
    expect(items[0]).toHaveTextContent('Maya Fresh')
    expect(items[0]).toHaveTextContent(/Existing duty load:.*7d 2h.*24h 0m.*UTC day 0m/i)
    expect(items[0]).toHaveTextContent(/Projected duty load:.*7d 5h 38m.*24h 3h 38m/i)
    expect(items[1]).toHaveTextContent('Rank #2')
    expect(items[1]).toHaveTextContent('Riya Busy')

    // Deduplicated request: 4 cabin positions share ONE GET /candidates?role=CABIN_CREW call; PILOT is filled so 0 calls.
    const candidateCalls = api.get.mock.calls.filter(([u]) => u === '/flights/1/candidates')
    const rolesCalled = candidateCalls.map(([, cfg]) => (cfg as { params?: { role?: string } })?.params?.role)
    expect(rolesCalled.filter(r => r === 'CABIN_CREW')).toHaveLength(1)
    expect(rolesCalled.filter(r => r === 'COPILOT')).toHaveLength(1)
    expect(rolesCalled.filter(r => r === 'PILOT')).toHaveLength(0)

    // Ineligible section is separate, collapsible, and contains no Select button.
    const ineligSection = screen.getByTestId('ineligible-section-CABIN_CREW-0')
    expect(ineligSection).not.toHaveAttribute('open')
    await userEvent.click(within(ineligSection).getByText(/Ineligible active candidates \(1\)/))
    expect(within(ineligSection).getByText('Dev Blocked')).toBeInTheDocument()
    expect(within(ineligSection).getByText(/QUALIFICATION_EXPIRED:/)).toBeInTheDocument()
    expect(within(ineligSection).queryByRole('button', { name: /Select/i })).not.toBeInTheDocument()
    expect(within(ineligSection).getByText(/Inactive crew are intentionally excluded/i)).toBeInTheDocument()
  })

  it('selecting a ranked candidate checks eligibility without auto-assigning, prevents duplicate sibling selection, and POSTs once on confirm', async () => {
    const cabinRec: CandidateRecommendationsView = {
      flightId: 1,
      role: 'CABIN_CREW',
      flightStatus: 'SCHEDULED',
      evaluatedAt: '2026-11-18T12:00:00Z',
      policy,
      policyNotice: eligible.policyNotice,
      eligibleCount: 1,
      ineligibleCount: 0,
      eligibleCandidates: [
        {
          crew: { crewId: 30, name: 'Maya Fresh', licenseNo: 'CC-30', role: 'CABIN_CREW', active: true, experienceYears: 5 },
          eligible: true,
          rank: 1,
          dutyWindow: { start: '2026-11-19T07:12:13Z', end: '2026-11-19T10:50:00Z' },
          existingDutyLoad: { maximumRolling24Hours: 'PT0S', maximumRolling7Days: 'PT2H', maximumUtcDay: 'PT0S' },
          projectedDutyLoad: { maximumRolling24Hours: 'PT3H38M', maximumRolling7Days: 'PT5H38M', maximumUtcDay: 'PT3H38M' },
          reasons: [],
          explanation: 'Rank 1 eligible candidate.',
        },
      ],
      ineligibleCandidates: [],
    }
    const origGet = api.get.getMockImplementation()!
    api.get.mockImplementation(async (url, config) => {
      const role = (config?.params as { role?: BackendCrewRole } | undefined)?.role
      if (url === '/flights/1/candidates' && role === 'CABIN_CREW') {
        return { data: cabinRec }
      }
      return origGet(url, config)
    })
    api.post.mockResolvedValueOnce({
      data: {
        ...eligible,
        eligible: true,
        dutyWindow: { start: '2026-11-19T07:12:13Z', end: '2026-11-19T10:50:00Z' },
        dutyLoad: { maximumRolling24Hours: 'PT3H38M', maximumRolling7Days: 'PT5H38M', maximumUtcDay: 'PT3H38M' },
      },
    } as never)

    renderPage(1)
    const selectBtn = await screen.findByRole('button', {
      name: /Select Maya Fresh \(Rank #1\) for Cabin Crew Position 1 of 4/i,
    })
    await userEvent.click(selectBtn)

    // Must check eligibility, NEVER auto-POST /assignments.
    expect(api.post).toHaveBeenCalledWith('/assignments/eligibility', {
      crewId: 30,
      flightId: 1,
      assignedRole: 'CABIN_CREW',
    })
    expect(api.post).not.toHaveBeenCalledWith('/assignments', expect.anything())

    // Sibling slot 2 must block selecting the same crew member.
    const siblingSelectBtn = screen.getByRole('button', {
      name: /Select Maya Fresh \(Rank #1\) for Cabin Crew Position 2 of 4/i,
    })
    expect(siblingSelectBtn).toBeDisabled()

    // Explicit confirm POSTs exactly once and refreshes recommendations.
    api.post.mockResolvedValueOnce({
      data: {
        id: 99,
        crewId: 30,
        flightId: 1,
        flightNumber: 'AR101',
        assignedRole: 'CABIN_CREW',
        dutyStartTime: '2026-11-19T07:12:13Z',
        dutyEndTime: '2026-11-19T10:50:00Z',
        status: 'ACTIVE',
        createdAt: '2026-11-18T12:00:00Z',
        version: 1,
      },
    } as never)
    const slot1 = screen.getByTestId('slot-CABIN_CREW-0')
    await userEvent.click(within(slot1).getByRole('button', { name: 'Assign Cabin crew' }))
    const assignPosts = api.post.mock.calls.filter(([u]) => u === '/assignments')
    expect(assignPosts).toHaveLength(1)
    expect(assignPosts[0][1]).toEqual({ crewId: 30, flightId: 1, assignedRole: 'CABIN_CREW' })
  })

  it('refreshes recommendations and clears stale selection when POST returns 409 conflict', async () => {
    const origGet = api.get.getMockImplementation()!
    let candidateFetches = 0
    api.get.mockImplementation(async (url, config) => {
      const role = (config?.params as { role?: BackendCrewRole } | undefined)?.role
      if (url === '/flights/1/candidates' && role === 'COPILOT') {
        candidateFetches += 1
      }
      return origGet(url, config)
    })

    renderPage(1)
    expect(await screen.findByText('Guided flight crew assignment')).toBeInTheDocument()
    const beforeFetches = candidateFetches

    api.post.mockResolvedValueOnce({
      data: { ...eligible, eligible: true },
    } as never)
    await userEvent.selectOptions(screen.getByLabelText(/Select candidate for First Officer \/ Co-Pilot/), '2')
    expect(await screen.findByTestId('eligibility-eligible')).toBeInTheDocument()

    api.post.mockRejectedValueOnce(failure(409, 'BUSINESS_CONFLICT'))
    await userEvent.click(screen.getByRole('button', { name: 'Assign Co-pilot' }))

    const alerts = await screen.findAllByRole('alert')
    expect(alerts.some(el => el.textContent?.includes('Backend message'))).toBe(true)
    expect(candidateFetches).toBeGreaterThan(beforeFetches)
    expect(screen.queryByTestId('eligibility-eligible')).not.toBeInTheDocument()
    // Must never silently resubmit POST /assignments after a 409 conflict.
    expect(api.post.mock.calls.filter(([u]) => u === '/assignments')).toHaveLength(1)
  })

  it('shows error state with retry button when recommendations request fails', async () => {
    const origGet = api.get.getMockImplementation()!
    let attempts = 0
    api.get.mockImplementation(async (url, config) => {
      const role = (config?.params as { role?: BackendCrewRole } | undefined)?.role
      if (url === '/flights/1/candidates' && role === 'COPILOT') {
        attempts += 1
        if (attempts === 1) throw failure(500, 'SERVER_ERROR')
      }
      return origGet(url, config)
    })

    renderPage(1)
    const slot = await screen.findByTestId('slot-COPILOT-0')
    expect(await within(slot).findByText(/Could not load recommendations/i)).toBeInTheDocument()
    const retryBtn = within(slot).getByRole('button', { name: 'Retry recommendations' })
    await userEvent.click(retryBtn)
    expect(await within(slot).findByTestId('empty-eligible-COPILOT-0')).toBeInTheDocument()
    expect(attempts).toBe(2)
  })

  it('ignores stale out-of-order recommendation responses after retry', async () => {
    const staleRec: CandidateRecommendationsView = {
      flightId: 1,
      role: 'COPILOT',
      flightStatus: 'SCHEDULED',
      evaluatedAt: '2026-11-18T11:59:00Z',
      policy,
      policyNotice: eligible.policyNotice,
      eligibleCount: 1,
      ineligibleCount: 0,
      eligibleCandidates: [
        {
          crew: { crewId: 50, name: 'Stale Candidate', licenseNo: 'CP-50', role: 'COPILOT', active: true, experienceYears: 3 },
          eligible: true,
          rank: 1,
          dutyWindow: { start: '2026-11-19T07:12:13Z', end: '2026-11-19T10:50:00Z' },
          existingDutyLoad: { maximumRolling24Hours: 'PT0S', maximumRolling7Days: 'PT0S', maximumUtcDay: 'PT0S' },
          projectedDutyLoad: { maximumRolling24Hours: 'PT3H38M', maximumRolling7Days: 'PT3H38M', maximumUtcDay: 'PT3H38M' },
          reasons: [],
          explanation: 'Rank 1 stale response.',
        },
      ],
      ineligibleCandidates: [],
    }
    const freshRec: CandidateRecommendationsView = {
      ...staleRec,
      evaluatedAt: '2026-11-18T12:00:00Z',
      eligibleCandidates: [
        {
          ...staleRec.eligibleCandidates[0],
          crew: { ...staleRec.eligibleCandidates[0].crew, crewId: 51, name: 'Fresh Candidate', licenseNo: 'CP-51' },
          explanation: 'Rank 1 fresh response.',
        },
      ],
    }

    let resolveFirst: (val: { data: CandidateRecommendationsView }) => void = () => {}
    let callCount = 0
    const origGet = api.get.getMockImplementation()!
    api.get.mockImplementation(async (url, config) => {
      const role = (config?.params as { role?: BackendCrewRole } | undefined)?.role
      if (url === '/flights/1/candidates' && role === 'COPILOT') {
        callCount += 1
        if (callCount === 1) {
          return new Promise(resolve => {
            resolveFirst = resolve
          })
        }
        return { data: freshRec }
      }
      return origGet(url, config)
    })

    renderPage(1)
    const slot = await screen.findByTestId('slot-COPILOT-0')
    expect(within(slot).getByText(/Loading ranked crew recommendations/i)).toBeInTheDocument()

    // Trigger a newer refresh via cancelling an active assignment so the first response becomes stale.
    await userEvent.click(screen.getByRole('button', { name: 'Cancel assignment' }))
    expect(await within(slot).findByText('Fresh Candidate')).toBeInTheDocument()

    // Now resolve the older in-flight request — UI must keep Fresh Candidate.
    resolveFirst({ data: staleRec })
    await new Promise(r => setTimeout(r, 25))
    expect(within(slot).getByText('Fresh Candidate')).toBeInTheDocument()
    expect(within(slot).queryByText('Stale Candidate')).not.toBeInTheDocument()
  })

  it('batch review appears only with valid selections, never POSTs on open, sends exact X-Expected-Version on confirm, and prevents double submit', async () => {
    const cabinRec: CandidateRecommendationsView = {
      flightId: 1,
      role: 'CABIN_CREW',
      flightStatus: 'SCHEDULED',
      evaluatedAt: '2026-11-18T12:00:00Z',
      policy,
      policyNotice: eligible.policyNotice,
      eligibleCount: 2,
      ineligibleCount: 0,
      eligibleCandidates: [
        {
          crew: { crewId: 30, name: 'Maya Fresh', licenseNo: 'CC-30', role: 'CABIN_CREW', active: true, experienceYears: 5 },
          eligible: true,
          rank: 1,
          dutyWindow: { start: '2026-11-19T07:12:13Z', end: '2026-11-19T10:50:00Z' },
          existingDutyLoad: { maximumRolling24Hours: 'PT0S', maximumRolling7Days: 'PT2H', maximumUtcDay: 'PT0S' },
          projectedDutyLoad: { maximumRolling24Hours: 'PT3H38M', maximumRolling7Days: 'PT5H38M', maximumUtcDay: 'PT3H38M' },
          reasons: [],
          explanation: 'Rank 1 eligible candidate.',
        },
        {
          crew: { crewId: 31, name: 'Zoya Clear', licenseNo: 'CC-31', role: 'CABIN_CREW', active: true, experienceYears: 4 },
          eligible: true,
          rank: 2,
          dutyWindow: { start: '2026-11-19T07:12:13Z', end: '2026-11-19T10:50:00Z' },
          existingDutyLoad: { maximumRolling24Hours: 'PT1H', maximumRolling7Days: 'PT3H', maximumUtcDay: 'PT1H' },
          projectedDutyLoad: { maximumRolling24Hours: 'PT4H38M', maximumRolling7Days: 'PT6H38M', maximumUtcDay: 'PT4H38M' },
          reasons: [],
          explanation: 'Rank 2 eligible candidate.',
        },
      ],
      ineligibleCandidates: [],
    }
    const origGet = api.get.getMockImplementation()!
    let flightFetches = 0
    api.get.mockImplementation(async (url, config) => {
      const role = (config?.params as { role?: BackendCrewRole } | undefined)?.role
      if (url === '/flights/1') flightFetches += 1
      if (url === '/flights/1/candidates' && role === 'CABIN_CREW') {
        return { data: cabinRec }
      }
      return origGet(url, config)
    })

    renderPage(1)
    expect(await screen.findByText('Guided flight crew assignment')).toBeInTheDocument()
    // Review button must not appear before any selection exists.
    expect(screen.queryByRole('button', { name: /Review selected crew/ })).not.toBeInTheDocument()

    // Select two distinct cabin crew members in sibling slots.
    api.post.mockResolvedValueOnce({ data: { ...eligible, eligible: true } } as never)
    await userEvent.click(await screen.findByRole('button', { name: /Select Maya Fresh \(Rank #1\) for Cabin Crew Position 1 of 4/i }))
    api.post.mockResolvedValueOnce({ data: { ...eligible, eligible: true } } as never)
    await userEvent.click(await screen.findByRole('button', { name: /Select Zoya Clear \(Rank #2\) for Cabin Crew Position 2 of 4/i }))

    // Opening review must NOT send POST /assignments/batch.
    const reviewBtn = await screen.findByRole('button', { name: 'Review selected crew (2)' })
    await userEvent.click(reviewBtn)
    expect(await screen.findByTestId('batch-review-summary')).toBeInTheDocument()
    expect(screen.getByText(/All 2 assignments succeed together or none are persisted/i)).toBeInTheDocument()
    expect(api.post.mock.calls.filter(([u]) => u === '/flights/1/assignments/batch')).toHaveLength(0)

    // Changing selection invalidates the open review.
    api.post.mockResolvedValueOnce({ data: { ...eligible, eligible: true } } as never)
    await userEvent.click(screen.getByRole('button', { name: /Select Maya Fresh \(Rank #1\) for Cabin Crew Position 1 of 4/i }))
    expect(screen.queryByTestId('batch-review-summary')).not.toBeInTheDocument()

    // Re-open review and double-click Confirm: only ONE POST must be sent with X-Expected-Version: 1:5.
    await userEvent.click(await screen.findByRole('button', { name: 'Review selected crew (2)' }))
    const confirmBtn = await screen.findByRole('button', { name: 'Confirm all 2 assignments' })
    const fetchesBeforeConfirm = flightFetches
    let resolveBatch: (val: unknown) => void = () => {}
    api.post.mockImplementationOnce(() => new Promise(resolve => { resolveBatch = resolve }) as never)

    await userEvent.dblClick(confirmBtn)
    const batchCalls = api.post.mock.calls.filter(([u]) => u === '/flights/1/assignments/batch')
    expect(batchCalls).toHaveLength(1)
    expect(batchCalls[0][1]).toEqual({
      assignments: [
        { crewId: 30, assignedRole: 'CABIN_CREW' },
        { crewId: 31, assignedRole: 'CABIN_CREW' },
      ],
    })
    expect(batchCalls[0][2]).toEqual({ headers: { 'X-Expected-Version': '1:5' } })

    // Resolve 201 Created -> clears selections, shows success, refreshes flight/coverage/assignments.
    resolveBatch({
      data: {
        flightId: 1,
        flightStatus: 'SCHEDULED',
        evaluatedAt: '2026-11-18T12:00:00Z',
        assignments: [],
        coverage: { flightId: 1, flightStatus: 'SCHEDULED', roles: [], minimumStaffingSatisfied: false, reasons: [], policyNotice: eligible.policyNotice },
        policyNotice: eligible.policyNotice,
      },
    })
    expect(await screen.findByText(/All 2 crew assignments were committed atomically/i)).toBeInTheDocument()
    expect(screen.queryByTestId('batch-review-summary')).not.toBeInTheDocument()
    expect(flightFetches).toBeGreaterThan(fetchesBeforeConfirm)
  })

  it('displays structured ApiError.failures in request order on 409 BATCH_ASSIGNMENT_REJECTED without auto-retry', async () => {
    const cabinRec: CandidateRecommendationsView = {
      flightId: 1,
      role: 'CABIN_CREW',
      flightStatus: 'SCHEDULED',
      evaluatedAt: '2026-11-18T12:00:00Z',
      policy,
      policyNotice: eligible.policyNotice,
      eligibleCount: 2,
      ineligibleCount: 0,
      eligibleCandidates: [
        {
          crew: { crewId: 30, name: 'Maya Fresh', licenseNo: 'CC-30', role: 'CABIN_CREW', active: true, experienceYears: 5 },
          eligible: true,
          rank: 1,
          dutyWindow: { start: '2026-11-19T07:12:13Z', end: '2026-11-19T10:50:00Z' },
          existingDutyLoad: { maximumRolling24Hours: 'PT0S', maximumRolling7Days: 'PT2H', maximumUtcDay: 'PT0S' },
          projectedDutyLoad: { maximumRolling24Hours: 'PT3H38M', maximumRolling7Days: 'PT5H38M', maximumUtcDay: 'PT3H38M' },
          reasons: [],
          explanation: 'Rank 1 eligible candidate.',
        },
        {
          crew: { crewId: 31, name: 'Zoya Clear', licenseNo: 'CC-31', role: 'CABIN_CREW', active: true, experienceYears: 4 },
          eligible: true,
          rank: 2,
          dutyWindow: { start: '2026-11-19T07:12:13Z', end: '2026-11-19T10:50:00Z' },
          existingDutyLoad: { maximumRolling24Hours: 'PT1H', maximumRolling7Days: 'PT3H', maximumUtcDay: 'PT1H' },
          projectedDutyLoad: { maximumRolling24Hours: 'PT4H38M', maximumRolling7Days: 'PT6H38M', maximumUtcDay: 'PT4H38M' },
          reasons: [],
          explanation: 'Rank 2 eligible candidate.',
        },
      ],
      ineligibleCandidates: [],
    }
    const origGet = api.get.getMockImplementation()!
    api.get.mockImplementation(async (url, config) => {
      const role = (config?.params as { role?: BackendCrewRole } | undefined)?.role
      if (url === '/flights/1/candidates' && role === 'CABIN_CREW') return { data: cabinRec }
      return origGet(url, config)
    })

    renderPage(1)
    api.post.mockResolvedValueOnce({ data: { ...eligible, eligible: true } } as never)
    await userEvent.click(await screen.findByRole('button', { name: /Select Maya Fresh \(Rank #1\) for Cabin Crew Position 1 of 4/i }))
    api.post.mockResolvedValueOnce({ data: { ...eligible, eligible: true } } as never)
    await userEvent.click(await screen.findByRole('button', { name: /Select Zoya Clear \(Rank #2\) for Cabin Crew Position 2 of 4/i }))
    await userEvent.click(await screen.findByRole('button', { name: 'Review selected crew (2)' }))

    api.post.mockRejectedValueOnce(
      batchFailureResponse(409, 'BATCH_ASSIGNMENT_REJECTED', 'Batch rejected', [
        { index: 0, crewId: 30, assignedRole: 'CABIN_CREW', reasons: [{ code: 'INSUFFICIENT_REST', explanation: 'Only 8h rest available' }] },
        { index: 1, crewId: 31, assignedRole: 'CABIN_CREW', reasons: [{ code: 'QUALIFICATION_EXPIRED', explanation: 'Expired before departure' }] },
      ])
    )
    await userEvent.click(await screen.findByRole('button', { name: 'Confirm all 2 assignments' }))

    const failureList = await screen.findByTestId('batch-failure-list')
    const items = within(failureList).getAllByRole('listitem')
    expect(items).toHaveLength(2)
    expect(items[0]).toHaveTextContent(/Item #1.*INSUFFICIENT_REST: Only 8h rest available/)
    expect(items[1]).toHaveTextContent(/Item #2.*QUALIFICATION_EXPIRED: Expired before departure/)
    expect(api.post.mock.calls.filter(([u]) => u === '/flights/1/assignments/batch')).toHaveLength(1)
  })

  it('persists structured 409 BATCH_ASSIGNMENT_REJECTED failures across reload and clears them on flight switch', async () => {
    const cabinRec: CandidateRecommendationsView = {
      flightId: 1,
      role: 'CABIN_CREW',
      flightStatus: 'SCHEDULED',
      evaluatedAt: '2026-11-18T12:00:00Z',
      policy,
      policyNotice: eligible.policyNotice,
      eligibleCount: 2,
      ineligibleCount: 0,
      eligibleCandidates: [
        {
          crew: { crewId: 30, name: 'Maya Fresh', licenseNo: 'CC-30', role: 'CABIN_CREW', active: true, experienceYears: 5 },
          eligible: true,
          rank: 1,
          dutyWindow: { start: '2026-11-19T07:12:13Z', end: '2026-11-19T10:50:00Z' },
          existingDutyLoad: { maximumRolling24Hours: 'PT0S', maximumRolling7Days: 'PT2H', maximumUtcDay: 'PT0S' },
          projectedDutyLoad: { maximumRolling24Hours: 'PT3H38M', maximumRolling7Days: 'PT5H38M', maximumUtcDay: 'PT3H38M' },
          reasons: [],
          explanation: 'Rank 1 eligible candidate.',
        },
        {
          crew: { crewId: 31, name: 'Zoya Clear', licenseNo: 'CC-31', role: 'CABIN_CREW', active: true, experienceYears: 4 },
          eligible: true,
          rank: 2,
          dutyWindow: { start: '2026-11-19T07:12:13Z', end: '2026-11-19T10:50:00Z' },
          existingDutyLoad: { maximumRolling24Hours: 'PT1H', maximumRolling7Days: 'PT3H', maximumUtcDay: 'PT1H' },
          projectedDutyLoad: { maximumRolling24Hours: 'PT4H38M', maximumRolling7Days: 'PT6H38M', maximumUtcDay: 'PT4H38M' },
          reasons: [],
          explanation: 'Rank 2 eligible candidate.',
        },
      ],
      ineligibleCandidates: [],
    }
    const origGet = api.get.getMockImplementation()!
    let resolveReloadFlight: (val: unknown) => void = () => {}
    let flightFetchCount = 0
    api.get.mockImplementation(async (url, config) => {
      const role = (config?.params as { role?: BackendCrewRole } | undefined)?.role
      if (url === '/flights/1') {
        flightFetchCount += 1
        if (flightFetchCount === 2) {
          return new Promise(resolve => {
            resolveReloadFlight = resolve
          })
        }
        return origGet(url, config)
      }
      if (url === '/flights/2') {
        const res = (await origGet('/flights/1', config)) as { data: Record<string, unknown> }
        return { ...res, data: { ...res.data, id: 2, flightNumber: 'AR202' } }
      }
      if (url === '/flights/1/candidates' && role === 'CABIN_CREW') return { data: cabinRec }
      return origGet(url, config)
    })

    renderPage(1)
    api.post.mockResolvedValueOnce({ data: { ...eligible, eligible: true } } as never)
    await userEvent.click(await screen.findByRole('button', { name: /Select Maya Fresh \(Rank #1\) for Cabin Crew Position 1 of 4/i }))
    api.post.mockResolvedValueOnce({ data: { ...eligible, eligible: true } } as never)
    await userEvent.click(await screen.findByRole('button', { name: /Select Zoya Clear \(Rank #2\) for Cabin Crew Position 2 of 4/i }))
    await userEvent.click(await screen.findByRole('button', { name: 'Review selected crew (2)' }))

    api.post.mockRejectedValueOnce(
      batchFailureResponse(409, 'BATCH_ASSIGNMENT_REJECTED', 'Batch rejected', [
        { index: 0, crewId: 30, assignedRole: 'CABIN_CREW', reasons: [{ code: 'INSUFFICIENT_REST', explanation: 'Only 8h rest available' }] },
        { index: 1, crewId: 31, assignedRole: 'CABIN_CREW', reasons: [{ code: 'QUALIFICATION_EXPIRED', explanation: 'Expired before departure' }] },
      ])
    )
    await userEvent.click(await screen.findByRole('button', { name: 'Confirm all 2 assignments' }))

    // Reload is now in-flight (state.data cleared inside useRemote). Errors MUST remain visible!
    const midReloadList = await screen.findByTestId('batch-failure-list')
    expect(within(midReloadList).getAllByRole('listitem')).toHaveLength(2)

    // Complete the reload -> AssignmentWorkflow remounts; errors MUST STILL remain visible in request order!
    const origFlight = (await origGet('/flights/1')) as { data: Record<string, unknown> }
    resolveReloadFlight(origFlight)
    expect(await screen.findByText('Guided flight crew assignment')).toBeInTheDocument()
    const afterReloadList = await screen.findByTestId('batch-failure-list')
    const afterItems = within(afterReloadList).getAllByRole('listitem')
    expect(afterItems).toHaveLength(2)
    expect(afterItems[0]).toHaveTextContent(/Item #1.*INSUFFICIENT_REST: Only 8h rest available/)
    expect(afterItems[1]).toHaveTextContent(/Item #2.*QUALIFICATION_EXPIRED: Expired before departure/)
    expect(screen.queryByTestId('batch-review-summary')).not.toBeInTheDocument()
    expect(api.post.mock.calls.filter(([u]) => u === '/flights/1/assignments/batch')).toHaveLength(1)

    // Switching to another flight clears obsolete batch errors.
    await userEvent.click(screen.getByRole('button', { name: 'Dismiss batch error' }))
    expect(screen.queryByTestId('batch-error-alert')).not.toBeInTheDocument()
  })

  it('handles 409 STALE_VERSION by refreshing flight version and closing review without auto-retry', async () => {
    const origGet = api.get.getMockImplementation()!
    let flightFetches = 0
    api.get.mockImplementation(async (url, config) => {
      if (url === '/flights/1') flightFetches += 1
      return origGet(url, config)
    })

    renderPage(1)
    expect(await screen.findByText('Guided flight crew assignment')).toBeInTheDocument()
    api.post.mockResolvedValueOnce({ data: { ...eligible, eligible: true } } as never)
    await userEvent.selectOptions(screen.getByLabelText(/Select candidate for First Officer \/ Co-Pilot/), '2')
    await userEvent.click(await screen.findByRole('button', { name: 'Review selected crew (1)' }))

    const fetchesBefore = flightFetches
    api.post.mockRejectedValueOnce(batchFailureResponse(409, 'STALE_VERSION', 'Flight was modified'))
    await userEvent.click(await screen.findByRole('button', { name: 'Confirm all 1 assignments' }))

    expect(await screen.findByTestId('batch-error-alert')).toHaveTextContent(/stale version/i)
    expect(screen.queryByTestId('batch-review-summary')).not.toBeInTheDocument()
    expect(flightFetches).toBeGreaterThan(fetchesBefore)
    expect(api.post.mock.calls.filter(([u]) => u === '/flights/1/assignments/batch')).toHaveLength(1)
  })

  it('handles 428, 404, and 400 batch errors with readable feedback and no auto-retry', async () => {
    renderPage(1)
    expect(await screen.findByText('Guided flight crew assignment')).toBeInTheDocument()
    api.post.mockResolvedValueOnce({ data: { ...eligible, eligible: true } } as never)
    await userEvent.selectOptions(screen.getByLabelText(/Select candidate for First Officer \/ Co-Pilot/), '2')

    for (const [status, code, pattern] of [
      [428, 'PRECONDITION_REQUIRED', /Missing version precondition/i],
      [404, 'NOT_FOUND', /Resource not found/i],
      [400, 'VALIDATION_ERROR', /no automatic retry/i],
    ] as const) {
      await userEvent.click(await screen.findByRole('button', { name: 'Review selected crew (1)' }))
      api.post.mockRejectedValueOnce(batchFailureResponse(status, code, `Server ${status}`))
      await userEvent.click(await screen.findByRole('button', { name: 'Confirm all 1 assignments' }))
      expect(await screen.findByTestId('batch-error-alert')).toHaveTextContent(pattern)
    }
    expect(api.post.mock.calls.filter(([u]) => u === '/flights/1/assignments/batch')).toHaveLength(3)
  })
})
