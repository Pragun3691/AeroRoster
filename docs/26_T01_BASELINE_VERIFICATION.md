# T01 — Baseline Verification, CI, and Branch Integration Preparation

**Date:** 2026-12-21
**Branch checked:** `feature/interactive-flight-crew-assignment`
**HEAD SHA:** `7e3e1870c418bcb7d718d769c002c9135cb2d647`
**Upstream ref (local):** `origin/feature/interactive-flight-crew-assignment` at `7e3e1870c418bcb7d718d769c002c9135cb2d647`
**Local `main` SHA:** `0fc0b88ae97baaf77a6baf981d699c7b1fac9d99` (`[origin/main: gone]`; no fetch performed)
**Ahead / Behind (`main...HEAD`):** `0` behind, `4` ahead
**Initial working tree:** Clean (no modified, staged, or untracked files)

> **Important:** No GitHub Actions run has executed yet. Do not treat CI as green until the workflow runs and passes on GitHub.

---

## 1. Environment & Toolchain Versions

| Tool / Component | Observed Local Version / State |
|---|---|
| Java JDK | Eclipse Temurin OpenJDK `21.0.13+9-LTS` |
| Apache Maven | `3.10.1` |
| Node.js | `v24.20.0` |
| npm | `11.19.0` |
| Python | `3.13.2` |
| Docker | `29.10.2` (build `57d3ebd`) |
| `psql` | PostgreSQL `17.11` |
| Windows PostgreSQL service | `postgresql-x64-17` — Running (Automatic) |
| Existing artifacts | `target/aeroroster-0.1.0-SNAPSHOT.jar`, `target/aeroroster-0.1.0-SNAPSHOT.jar.original`, `frontend/dist/` |
| `frontend/node_modules` | Restored cleanly via `npm ci` (347 packages added, 348 audited; `package-lock.json` unchanged) |

---

## 2. Database Isolation Preflight

Checked environment variables (values never printed):
- `DB_URL`, `DB_USER`, `DB_PASSWORD`: **UNSET**
- `TEST_DB_URL`, `TEST_DB_USER`, `TEST_DB_PASSWORD`: **UNSET**
- `PGHOST`, `PGPORT`, `PGUSER`, `PGPASSWORD`, `PGDATABASE`: **UNSET**

Verified locally via `psql -h 127.0.0.1 -p 5432 -U postgres -d postgres -w`:
- Both `aeroroster_dev` (OID `792744`) and `aeroroster_test` (OID `792907`) exist as **distinct, separate databases**.
- `aeroroster_test` has Flyway migrations `1` (`initial schema`), `2` (`demo seed`), and `3` (`resource versions`) applied with `success = t`, and all 11 expected tables (`10` domain tables + `flyway_schema_history`).
- All 10 domain table counts match V2 seed **except `flight_audit`**, which has **6 rows instead of 5** due to one pre-existing leftover row (`id=3774`, `flight_id=2247`, `flight_number='E2E-F401'`, `action='DELETE'`, `2026-11-20 14:39:38.629146+05:30`). That row was **not** deleted automatically.
- `PostgresTest.DatabaseGuard` rejects any URL not matching exact regex `jdbc:postgresql://[^/]+/aeroroster_test` (blocks `aeroroster_dev`, `postgres`, query suffixes, and H2 URLs).
- `FreshMigrationVerificationTest` creates a uniquely named schema (`phase25_verify_<uuid>`) inside `aeroroster_test`, applies/validates V1–V3, verifies `public.*` row counts are unchanged, and drops only its own schema in `finally`. Requires schema-creation privileges on `aeroroster_test`.
- **14 test classes** use `@PostgresTest` (including `OpenApiContractTest`, which boots the Spring context against `aeroroster_test`).
- **7 test classes** are strictly no-DB unit/slice tests (`DutyWindowTest`, `DutyRulesTest`, `SchedulingPolicyTest`, `ServiceValidationTest`, `PostgresDatabaseGuardTest`, `ApiControllerTest`, `SpaHistoryControllerTest`).

**Preflight Decision:** Isolation of `aeroroster_test` (OID `792907`) from `aeroroster_dev` (OID `792744`) was proven read-only. Full backend test suite was executed against `jdbc:postgresql://localhost:5432/aeroroster_test` with `TEST_DB_USER=postgres` and empty `TEST_DB_PASSWORD`. No database was created, dropped, or cleaned automatically.

### Stale `flight_audit` Row Remediation & Clean Rerun (Final Verification Gate)
After confirming read-only that `current_database() = 'aeroroster_test'`, `E2E-F401` is absent from `V2__demo_seed.sql`, `flight.id = 2247` does not exist, and `duty_assignment.flight_id = 2247` has 0 references, exactly that 1 leftover row (`id=3774, flight_id=2247, flight_number='E2E-F401', action='DELETE'`) was deleted inside a guarded transaction (`DELETED_EXACTLY=1`, `total_audit_after = 5`). No tables were truncated, no sequences reset, and no other rows were modified.
- **Original rerun:** `201/203 PASS, 2 FAILED` (`PersistenceIntegrationTest` only, due to `flight_audit` row `id=3774`).
- **Clean rerun:** `mvn -B -ntp test "-Dexec.skip=true"` → **203/203 PASS, 0 failures, 0 errors, 0 skipped, `BUILD SUCCESS`, 45.026 s, exit `0`.**

---

## 3. Baseline Checks Executed (Fresh T01 Results)

Historical documentation reports are separated from fresh T01 execution below.

| Check | Exact Command | Exit Code | Result |
|---|---|---|---|
| **Frontend `npm ci`** | `cd frontend; npm ci` | `0` | **PASS** (347 packages added, 348 audited; 20 npm audit advisories: 2 low, 9 moderate, 5 high, 4 critical) |
| **Frontend tests** | `cd frontend; npm test` | `0` | **PASS — 181/181** (12/12 files; 25.05 s) |
| **Frontend lint** | `cd frontend; npm run lint` | `0` | **PASS** (`eslint . --max-warnings=0`, 0 warnings/errors) |
| **Frontend build** | `cd frontend; npm run build` | `0` | **PASS** (`tsc -b && vite build`, 4.58 s; JS 300.26 kB, CSS 33.89 kB) |
| **Backend no-DB unit tests (7 classes)** | `mvn test "-Dexec.skip=true" "-Dtest=DutyWindowTest,DutyRulesTest,SchedulingPolicyTest,ServiceValidationTest,PostgresDatabaseGuardTest,ApiControllerTest,SpaHistoryControllerTest"` | `0` | **PASS — 46/46** (0 failures, 0 errors, 0 skipped; 30.020 s) |
| **Backend full `mvn test` (initial, with stale row)** | `mvn -B -ntp test "-Dexec.skip=true"` | `1` | **201/203 PASS, 2 FAILED**, 0 errors, 0 skipped (53.153 s). Both failures in `PersistenceIntegrationTest` caused solely by pre-existing `flight_audit` row `id=3774` (`E2E-F401`). |
| **Backend full `mvn test` (clean rerun after deleting row `id=3774`)** | `mvn -B -ntp test "-Dexec.skip=true"` | `0` | **PASS — 203/203**, 0 failures, 0 errors, 0 skipped (45.026 s, `BUILD SUCCESS`). |
| **OpenAPI 1.1.0 LF-normalized SHA-256** | PowerShell CRLF→LF SHA-256 vs `docs/API_V1_BASELINE.sha256` | `0` | **PASS — Match** (`45d2a626ed957b1372233920a2480e41b1aef22fe67137d57c8714d6929114db`) |
| **`git diff --check`** | `git diff --check` | `0` | **PASS** (no whitespace errors) |

### Full Backend Suite Clean Rerun (`aeroroster_test`)
- **All 21 classes passed (`203/203`, 0 failures, 0 errors, 0 skipped)**, including `PersistenceIntegrationTest` (10/10), `OpenApiContractTest` (4/4), `FreshMigrationVerificationTest` (1/1), `FlightCrewAssignmentWorkflowTest` (13/13), `OptimisticConcurrencyHttpTest` (8/8), `AssignmentConcurrencyIntegrationTest` (13/13), `FlightConcurrencyIntegrationTest` (2/2), `CoreServicesIntegrationTest` (30/30), `SchedulingIntegrationTest` (27/27), `ApiIntegrationTest` (36/36), `BackendWorkflowHttpTest` (5/5), and `LocalApiSecurityRegressionTest` (4/4).

### Frontend `npm audit --json` Summary (Read-Only, No Packages Changed)
- **All dependencies:** `20 total` (`4 critical`, `5 high`, `9 moderate`, `2 low`).
- **Production dependencies (`--omit=dev`):** `7 total` (`1 critical`, `5 high`, `1 moderate`, `0 low`).
- **Critical / High advisories (all have non-breaking semver-minor/patch fixes available):**
  - **CRITICAL (PROD):** `vite` (direct, `<=6.4.5`) → `vite@5.4.21` (`major=False`)
  - **CRITICAL (DEV):** `cross-spawn` (transitive, `7.0.0–7.1.0`) → `fixAvailable=true`; `tinypool` (transitive, `<=2.1.1`) → `vitest@2.1.9` (`major=False`); `vitest` (direct, `<=4.1.10`) → `vitest@2.1.9` (`major=False`)
  - **HIGH (PROD):** `axios` (direct, `1.0.0–1.19.0`) → `axios@1.22.0` (`major=False`); `postcss` (direct, `<=8.5.22`) → `postcss@8.5.35` (`major=False`); `react-router-dom` (direct, `6.0.0-alpha.0–6.30.2`) → `react-router-dom@6.30.6` (`major=False`); `react-router` (transitive, `6.0.0–7.18.2`) → `react-router-dom@6.30.6` (`major=False`); `@remix-run/router` (transitive, `<=1.23.2`) → `react-router-dom@6.30.6` (`major=False`)

### Note on `pom.xml` Frontend Lifecycle Hook
`exec-maven-plugin` binds `frontend-npm-ci` and `frontend-production-build` to `generate-resources`. Running `mvn test` without `-Dexec.skip=true` triggers `npm ci` and `npm run build` into `target/classes/static`. T01 passed `-Dexec.skip=true` to avoid mutating `frontend/node_modules` and to avoid redundant installs in CI.

### Historical Results (Not Re-Executed in T01)
- `README.md` reports 203 backend / 181 frontend tests.
- `docs/24_PHASE311_END_TO_END_TESTING.md` and `docs/25_PHASE312_FRONTEND_POLISH.md` report 190 backend / 171 frontend tests.
- Fresh `frontend` `npm ci` and DB-backed `mvn test` are required to replace these historical claims with current verified counts.

---

## 4. GitHub Actions CI Workflow (`.github/workflows/ci.yml`)

Added a minimal, least-privilege (`permissions: contents: read`) workflow triggering on `push` (`main`, `feature/**`), `pull_request` (`main`), and `workflow_dispatch`:
1. **`contract`** (5 min timeout): Verifies LF-normalized OpenAPI 1.1.0 SHA-256 against `docs/API_V1_BASELINE.sha256`.
2. **`frontend`** (15 min timeout): Node 22 LTS, deterministic `npm ci`, `npm test` (Vitest), `npm run lint` (ESLint), `npm run build` (`tsc -b && vite build`).
3. **`backend`** (25 min timeout): Temurin Java 21 + disposable PostgreSQL 17 service container (`POSTGRES_DB: aeroroster_test`, `POSTGRES_USER: aeroroster_ci`, `POSTGRES_HOST_AUTH_METHOD: trust`, bound to `127.0.0.1:5432`). Runs `mvn -B -ntp test -Dexec.skip=true` and uploads `target/surefire-reports/` on failure. No plaintext password literals are stored.

Live E2E Python/Selenium scripts are intentionally excluded from CI until server/browser prerequisites are explicitly configured.

---

## 5. Known Issues Deferred to Later Phases (Not Changed in T01)

- Hardcoded `"DGCA CAR Compliant"` sidebar badge (`Sidebar.tsx`) conflicts with illustrative academic policy.
- Hardcoded `"API Online · Same-Origin"` status dot (`Sidebar.tsx`) lacks a live health check.
- `README.md` falsely claims atomic multi-crew assignment submission with optimistic version tokens (`FlightCrewAssignmentPage.tsx` submits one `POST /api/v1/assignments` per crew member).
- `docs/24_PHASE311_END_TO_END_TESTING.md` states `12h` rest (`PT12H`) instead of `10h` (`PT10H`) and references nonexistent `docs/openapi.yaml` (actual file: `src/main/resources/static/api/v1/openapi.json`).
- `FlightCrewAssignmentPage.tsx` omits `policyNotice` and `maximumUtcDay`, uses `'A320'` fallback, truncates assignments at `size: 200`, lacks cancel confirmation dialog and `409 STALE_VERSION` recovery prompt, and can retain stale sibling cabin previews.
- `DashboardPage.tsx` uses sequential N+1 API requests (`2F + 2C`).
- API is unauthenticated and loopback-only (`ApiCorsFilter`).
- Maven emitted two non-fatal `401` prefix-metadata warnings from `flyway-community-db-support` and `MavenFeed` repositories (did not block compilation or tests).

---

## 6. Branch Integration Assessment (`feature/interactive-flight-crew-assignment` vs `main`)

- **Local `main`:** `0fc0b88ae97baaf77a6baf981d699c7b1fac9d99`
- **Feature branch `HEAD`:** `7e3e1870c418bcb7d718d769c002c9135cb2d647`
- **Divergence:** `0` behind, `4` ahead (`197295b`, `ded6c8a`, `f3796ba`, `7e3e187`).
- **Scope:** 18 files changed (`+1996 / -92`) adding `/flights/:flightId/assign` route, `FlightCrewAssignmentPage.tsx`, `Assign crew` toolbar links, `utcInstant()` normalization, and unit/E2E tests. Zero Flyway migrations and zero OpenAPI contract changes.
- **Merge risk:** **Low** (clean linear fast-forward ahead of `main`, no contract/schema changes). Main caveat is that `origin/main` is not fetched locally, so re-confirm remote `main` before opening/merging the PR.

### Recommended Safe Integration Sequence
1. Run `git fetch origin` (owner-authorized) to confirm remote `main` is still `0fc0b88`.
2. Run `cd frontend; npm ci; npm test; npm run lint; npm run build` locally (or via CI after pushing).
3. Run full `mvn test -Dexec.skip=true` against isolated `aeroroster_test`.
4. Commit the two T01 files (`.github/workflows/ci.yml`, `docs/26_T01_BASELINE_VERIFICATION.md`) on the feature branch, push, and verify GitHub Actions turns green.
5. Open and review a PR from `feature/interactive-flight-crew-assignment` into `main` (do not force-push or direct-commit to `main`).

---

## 7. UI Action Visibility Audit (Read-Only Code Inspection)

> **Browser Verification Status:** **NOT TESTED** at 1440px, 768px, or 375px. Live browser execution is blocked because `frontend/node_modules` is incomplete (`vitest`/`eslint`/`tsc` missing) and `TEST_DB_*` env vars are unset (cannot safely launch an isolated local DB-backed server). No screenshot evidence was captured in this run. All findings below are **verified directly in code**.

### Confirmed High-Signal Visibility / Discoverability Bugs
1. **Unstyled button (`Guided flight assignment`) in `AssignmentsManagementPage.tsx:104-111`:** Uses `className="button primary inline-flex items-center"`, which **does not exist** in `frontend/src/styles/index.css` (real classes are `.btn-primary` / `.btn-secondary`). Because `RecordLink` replaces its default styling when `className` is passed, the link renders as unstyled plain text. It also always navigates to `data.flights[0].id`, even if that flight is `COMPLETED` or `CANCELLED`.
2. **Off-screen action column on narrow viewports:** `FlightManagementPage` (7 cols), `CrewManagementPage` (8 cols), `AircraftManagementPage` (9 cols), `QualificationsManagementPage` (6 cols), and `UnavailabilityManagementPage` (5 cols) render `Actions`/`Edit`/`Assign crew` in the rightmost table column inside a horizontally scrolling table. On tablet (768px) and mobile (375px), primary row actions scroll off-screen to the right.
3. **Hidden/below-the-fold `Review operation` & `Confirm operation` (`LiveData.tsx:356-391`):** Every Add/Edit/Status form uses `MutationForm` inline as a full-page replacement (not a modal). `Review operation` renders below all fields; clicking it renders `Confirm operation` inline below the form where it can sit off-screen on mobile/tablet/short viewports. On `AssignmentsManagementPage`, `Create assignment`'s `Review operation` renders below the full `Eligibility` policy panel.
4. **Control width mismatch (`index.css:29`):** `.control` applies `sm:w-auto` inside `@layer components`, which can conflict with `w-full` in multi-column filter grids at `>=640px`.
5. **Silent absence of actions on terminal flights (`FlightManagementPage.tsx:393-411`):** On `COMPLETED`/`CANCELLED` flights, `Assign crew`, `Edit`, `Review cancellation`, and `Review completion` are completely hidden with no explanatory text.
6. **Weak cross-navigation:** `CrewManagementPage` profile has no links to manage that crew member's qualifications or unavailability. `FlightManagementPage` `Coverage` card has no shortcut to `/flights/:flightId/assign`.
7. **Inconsistent loading guard:** `Add crew` (`CrewManagementPage.tsx:56`) is not disabled while `!state.data`, unlike `Add flight` and `Add aircraft`.

### Primary Action Inventory

| Route / Screen | Action | Component & Location | Visibility Conditions | Reachability | Layout / Obscuring Risk | Click Handler / Behavior | Browser Verified |
|---|---|---|---|---|---|---|---|
| `/flights` | `Add flight` | `FlightManagementPage.tsx:86` | Disabled when `!state.data` | Header action | Good on desktop; wraps in header on mobile | Opens `FlightForm` (replaces page) | Not tested |
| `/flights` | `Assign crew` | `FlightManagementPage.tsx:169-176` | Only when `x.status === 'SCHEDULED'` | Rightmost `Actions` column | High on 768px/375px (horizontal scroll) | Navigates to `/flights/:id/assign` | Not tested |
| `/flights` | `Edit` | `FlightManagementPage.tsx:177-184` | Disabled when `x.status !== 'SCHEDULED'` | Rightmost `Actions` column | High on 768px/375px (horizontal scroll) | Opens `FlightForm` with `original` | Not tested |
| `/flights` (Form) | `Review operation` / `Confirm operation` | `LiveData.tsx:356-381` | Hidden if saved; disabled while busy or `stale-version` | Below all form fields | Medium/High (below fold, especially with aircraft card) | Two-step review then `create`/`update` | Not tested |
| `/flights/:flightId` | `Assign crew` | `FlightManagementPage.tsx:395-400` | Only when `x.status === 'SCHEDULED'` | Identity panel toolbar | Low when loaded; hidden silently if terminal | Navigates to `/flights/:id/assign` | Not tested |
| `/flights/:flightId` | `Edit`, `Review cancellation`, `Review completion` | `FlightManagementPage.tsx:401-409` | Only when `x.status === 'SCHEDULED'` | Identity panel toolbar | Low when loaded; hidden silently if terminal | Opens `FlightForm` or inline `MutationForm` | Not tested |
| `/flights/:flightId` | Staffing coverage panel | `FlightManagementPage.tsx:426` (`LiveData.tsx:447`) | Always when loaded | Below action toolbar | Low; lacks direct `Assign crew` shortcut | Display only | Not tested |
| `/flights/:flightId/assign` | Active flight switcher | `FlightCrewAssignmentPage.tsx:168-179` | Always when loaded | Top switcher bar | Low (`min-w-[280px]`) | Navigates to `/flights/:nextId/assign` | Not tested |
| `/flights/:flightId/assign` | Candidate select (triggers eligibility check) | `FlightCrewAssignmentPage.tsx:623-636` | Only in vacant slots; disabled while checking/submitting | Role slot cards | Low; **remains active on terminal flights** | Calls `POST /api/v1/assignments/eligibility` | Not tested |
| `/flights/:flightId/assign` | `Assign <Role>` | `FlightCrewAssignmentPage.tsx:640-647` | Disabled unless `preview?.decision.eligible` | Role slot cards | Low | Calls `POST /api/v1/assignments` (single crew) | Not tested |
| `/flights/:flightId/assign` | `Cancel assignment` | `FlightCrewAssignmentPage.tsx:394-401` | Shown on active assignment cards; disabled while busy | Active crew grid | Medium (`text-red-600` vs `.btn-secondary` `text-ink`) | **Immediate** `PUT .../cancellation` (no confirm dialog) | Not tested |
| `/crew` | `Add crew` | `CrewManagementPage.tsx:56` | Always enabled (even while loading) | Header action | Low | Opens `CrewForm` | Not tested |
| `/crew` | `Edit` | `CrewManagementPage.tsx:117-119` | Always enabled | Rightmost column | High on 768px/375px (8-col scroll) | Opens `CrewForm` | Not tested |
| `/crew/:crewId` | `Edit`, `Review deactivation` / `activation` | `CrewManagementPage.tsx:257-262` | Always when loaded | Personnel panel | Low; no link to qualifications/unavailability | Opens `CrewForm` or inline `MutationForm` | Not tested |
| `/aircraft` | `Add aircraft`, `Edit` | `AircraftManagementPage.tsx:61,134` | `Add` disabled when `!state.data` | Header / rightmost col | High on 768px/375px (9-col scroll) | Opens `AircraftForm` | Not tested |
| `/aircraft/:aircraftId` | `Edit`, `Review deactivation` / `activation` | `AircraftManagementPage.tsx:243-248` | Always when loaded | Details panel | Low | Opens `AircraftForm` or inline `MutationForm` | Not tested |
| `/qualifications` | `Grant qualification` | `QualificationsManagementPage.tsx:98` | Disabled when `!data` | Header action | Low | Opens `QualificationForm` | Not tested |
| `/qualifications` | `Update expiry`, `Review revocation` | `QualificationsManagementPage.tsx:213-224` | Always when loaded | Rightmost `Actions` column | High on 768px/375px (horizontal scroll) | Opens `QualificationForm` | Not tested |
| `/unavailability` | `Add unavailability`, `Edit`, `Review removal` | `UnavailabilityManagementPage.tsx:101,222-233` | `Add` disabled when `!data` | Header / rightmost col | Medium/High on 375px (horizontal scroll) | Opens `PeriodForm` | Not tested |
| `/unavailability` (Form/Detail) | `Check period overlap` | `UnavailabilityManagementPage.tsx:279-285` | Disabled if busy or missing crew/start/end | Below `MutationForm` | Medium (below fold) | Calls unavailability conflicts endpoint | Not tested |
| `/assignments` | `Review assignment` | `AssignmentsManagementPage.tsx:101-103` | Disabled when `!data` | Header action | Low | Opens `AssignForm` | Not tested |
| `/assignments` | `Guided flight assignment` | `AssignmentsManagementPage.tsx:104-111` | Shown if `data.flights.length > 0` | Header action | **HIGH — broken CSS (`button primary` undefined)** | Links to `data.flights[0].id` (may be terminal) | Not tested |
| `/assignments` (Form) | `Check eligibility` | `AssignmentsManagementPage.tsx:308-310` | Disabled while busy | Below 3-col form | Low | Calls `POST /api/v1/assignments/eligibility` | Not tested |
| `/assignments` (Form) | `Create assignment` (`Review operation`) | `AssignmentsManagementPage.tsx:321-329` | Only when `preview.decision.eligible` | Below full `Eligibility` panel | High (requires scrolling past policy limits) | `MutationForm` → `POST /api/v1/assignments` | Not tested |
| `/assignments/:id` | `Review cancellation` / `Review reassignment` | `AssignmentsManagementPage.tsx:377-382` | Always when loaded | Details panel | Low | Opens inline `MutationForm` | Not tested |
