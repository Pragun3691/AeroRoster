import { render, screen } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { MemoryRouter, Route, Routes } from 'react-router-dom'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { FlightCrewAssignmentPage } from './FlightCrewAssignmentPage'
import { eligible, mockApi } from '../../test/liveApi'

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
    expect(screen.getByText(eligible.policyNotice)).toBeInTheDocument()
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
})
