# Core Platform & Admin

Spring Boot REST backend for the SDT-213 university platform, with the original React prototype.
Requirements and implementation coverage: [BACKEND_DESIGN.md](BACKEND_DESIGN.md).

## Stack and local start

Java 17+ **JDK**, Maven 3.6.3+, MySQL 8.4; React 19 / Vite 7 with Node 20.19+ or 22.12+.

### Windows: one-command local start

From the repository root in PowerShell:

```powershell
.\dev.cmd
```

Install Docker Desktop, a JDK 17+, Node.js 22.12+ and Maven first. The launcher also detects
JDKs in `%USERPROFILE%\.jdks` and an existing Maven in `.tools\apache-maven-3.9.9`.
It adds Docker and its credential helper to its own PATH, starts Docker Desktop if necessary,
and waits for a successful MySQL SQL query before starting the backend. The launcher builds the
backend when needed, installs frontend dependencies when the lockfile changes, and starts both
servers in the background. Repeated starts reuse this project's running servers.

The launcher configures the local Compose database and enables Mailpit by default.
It temporarily overrides database/SMTP environment variables for the launched processes only.
The initial run may take several minutes to download Docker images and build dependencies.

```powershell
.\dev.cmd status
.\dev.cmd stop
.\dev.cmd restart
```

`stop` stops this project's Java/Node processes and Compose services, preserving database volumes.
PID start times and process command lines are checked before stopping processes; unrelated services
occupying ports 8000 or 5173 produce an error. Use `restart` after backend source changes.
Logs, process IDs and dependency fingerprints are kept in the ignored `.tools\run` directory.
The CMD wrapper scopes the PowerShell execution-policy override to that one child process.

Open http://127.0.0.1:5173 and http://127.0.0.1:8025 for the application and captured email.
Confirm new registrations using the link in Mailpit; these emails are not delivered to external inboxes.

To deliver to real inboxes, copy `backend/.env.example` to `backend/.env`, set `MAIL_MODE=smtp`,
and fill the provider's `SMTP_HOST`, `SMTP_PORT`, `SMTP_USER` and `SMTP_PASSWORD`.
The `.env` file is ignored by Git and read as literal values, without executing its contents.
The Windows launcher reads only `MAIL_MODE`, the SMTP settings and the integration settings below from it; Spring Boot itself does not
automatically read this file. A Gmail example is included: host `smtp.gmail.com`, port 587,
`SMTP_AUTH=true`, `SMTP_STARTTLS=true`, `SMTP_SSL=false`, with a Google App Password.
Google requires 2-Step Verification for App Passwords; some managed accounts do not offer them:
[Google App Password help](https://support.google.com/accounts/answer/185833).

Set **Settings > Email sender** in the application to the address authorized by your SMTP provider
(for Gmail, normally the same address as `SMTP_USER`), then run `dev.cmd restart` from the repository root.
Mailpit remains available for old captured messages; new mail goes to the configured SMTP server.
The launcher rejects incomplete SMTP settings before stopping a running application.
If settings change while the backend is running, `start` asks for `restart` instead of silently reusing
the old configuration. `dev.cmd restart -MailMode mailpit` explicitly selects local mail capture;
`-MailMode smtp` explicitly selects the configured provider.

Verify real delivery by registering with an inbox you control, opening the actual received email,
following its confirmation link and signing in. A successful queue insert or Mailpit capture alone
does not verify external delivery. Links point to `127.0.0.1:5173` for this local demonstration and must
be opened on the computer running the app; a shared deployment needs a public `EMAIL_LINK_BASE`.

### Integrations: Academic Scheduling and Canvas LMS

Academic Scheduling (Team 3) is included as the Git submodule `../Academic_Scheduling_Module`
(branch `feature/core-platform-updates`). Clone with `git clone --recurse-submodules`, or run
`git submodule update --init` in an existing clone. Start everything with one command:

```powershell
.\dev.cmd -Integrations
```

In addition to the normal start, this builds and starts Academic Scheduling on http://127.0.0.1:8081
(`core` profile, JDK 21+, H2 file database in `.tools
un\scheduling-data`) and, unless `backend/.env`
names a real Canvas, the local fake Canvas on http://127.0.0.1:8090 (`scripts/fake-canvas.mjs`,
in-memory demo courses). A random Scheduling module key and Canvas token are generated once into the
ignored `.tools
un\integration-secrets.json`. `dev.cmd stop` stops these processes too.

What the integration does:

| Flow | How |
| --- | --- |
| Single sign-on into Scheduling | Portal tile → one-time ticket → Scheduling exchanges it (`/auth/module-exchange`) |
| Scheduling roles | Introspection returns the effective role, `department`, `name`, `email`; `scheduling.manage` makes Administrator/Operator a Scheduler |
| Instructor directory | `GET /api/v1/integrations/staff` (Scheduling key) lists Faculty as `INSTRUCTOR` and schedulers |
| "This week" on the portal home | `GET /api/v1/modules/scheduling/api/calendar?view=WEEK` through the gateway, with the user's own session |
| Reports | The Scheduling row of a report resolves the period name (e.g. `Fall 2026`) to the Scheduling term ID |
| Canvas courses → Core | Courses and rosters become Core course groups `canvas-<id>` (messaging, `COURSE:` announcements), matched by email |
| Canvas deadlines | Upcoming assignments on the portal home; a `deadlines` notice 24 h before each is due |
| Canvas announcements | Forwarded once to the course members' Core inbox (and email, per their preferences) |
| Scheduling → Canvas calendar | Admin console → Integrations → **Publish timetable**: every meeting of a published term becomes a Canvas calendar event; re-publishing sends only changes and removes deleted meetings |
| Monitoring | `canvas` and `scheduling` appear in System status |

For a demo: sign in as `admin`, open **Admin console → Integrations → Sync now**, then sign in as
`faculty` or `student` to see course groups, deadlines and forwarded announcements. Create a term with
sections in Scheduling (open it from the portal tile as `admin`; subjects must use the admin's department,
`IT Services`, and course codes such as `SDT 213` and `CS 101` that match the Canvas courses), publish it,
and use **Publish timetable**. The fake Canvas page at http://127.0.0.1:8090 lists the events it received.

To use a real Canvas, set `CANVAS_BASE_URL` (HTTPS) and `CANVAS_API_TOKEN` in `backend/.env` (see
`.env.example`); a teacher token synchronizes that teacher's courses, an admin token with
`CANVAS_ACCOUNT_ID` the account's courses. People are matched by their Canvas email or login ID.
A personal token (for example a student's) also works: the token owner's Core account, found by the
same email, sees the deadlines of every course the token lists and receives their announcements, and the
rosters of courses where the owner is only a student are not read. **Integrations** shows whom the token
belongs to and whether a Core account is linked. Against a university Canvas, consider `CANVAS_AUTO_SYNC=false`
and **Sync now** to keep the load low.
Canvas announcements and reminders are emailed when mail is enabled; use Mailpit mode for demos.

### Manual start

```sh
cd backend
docker compose up -d --wait
mvn spring-boot:run
```

In a second terminal:

```sh
cd frontend
npm install
npm run dev
```

Frontend: http://127.0.0.1:5173. Backend: http://127.0.0.1:8000.
Swagger: http://127.0.0.1:8000/docs; OpenAPI: `/v3/api-docs`.
Vite proxies `/api` to the backend. API base: `/api/v1`.

## Demo accounts

| Role | Email | Password |
| --- | --- | --- |
| Administrator | admin@coreplatform.dev | admin123 |
| Student | student@coreplatform.dev | student123 |
| Faculty | faculty@coreplatform.dev | faculty123 |
| Staff / Operator | staff@coreplatform.dev | staff123 |
| Staff / Viewer | viewer@coreplatform.dev | viewer123 |
| Applicant | applicant@coreplatform.dev | applicant123 |

Demo accounts are for local development. Set `SEED_DEMO=0` to disable seeding.
Set `JWT_SECRET` to a private value of at least 32 bytes; `APP_ENV=production` rejects the default.

## Backend features

- BCrypt sign-in, configurable lockout, persistent revocable JWT sessions, sign-out and password change.
- Applicant registration/confirmation, expiring single-use reset/invitation links, SMTP outbox/retry.
- Profile editing, email preferences, paginated user management and scoped public directory.
- Database permissions, protected role assignments and last-administrator checks.
- Scoped SIS account synchronization through server-only module credentials.
- Notifications, read state, announcement fan-out, course and office groups, and scoped message history.
- Atomic settings and module switches, background module health snapshots and administrator alerts.
- Filtered audit history and CSV; durable ordered audit queue, MySQL immutability triggers, report aggregation with explicit missing-module data and CSV.
- Configured module proxy with timeouts, bounded payloads and editable route permissions.
- One-time module launch tickets, module-bound tokens and module-side token introspection.
- Validated private profile photo storage and internal subsystem health probes.

The React UI includes registration, email confirmation, password recovery, reports, notifications,
messages, announcements, profile editing, and administrative users, roles, settings and service status.
Group synchronization, gateway policy management and photo uploads remain available through the API.
The existing `/admin/users` routes stay compatible; new consumers should use paginated `/users`.

## Configuration

`DATABASE_URL`, `DATABASE_USER`, `DATABASE_PASSWORD` configure an existing MySQL database.
The defaults match `backend/compose.yaml`; `PORT` defaults to 8000.

Email is **queued but not delivered by default**. For local email testing:

```sh
cd backend
docker compose --profile mail up -d
```

Set `MAIL_ENABLED=true`, `SMTP_HOST=127.0.0.1`, `SMTP_PORT=1025` before starting Spring Boot.
View captured email at http://127.0.0.1:8025 ([Mailpit Docker documentation](https://mailpit.axllent.org/docs/install/docker/)). `SMTP_USER`, `SMTP_PASSWORD`, `SMTP_AUTH` and
`SMTP_STARTTLS` configure a real SMTP provider. Sender address is in platform settings.
`EMAIL_LINK_BASE` defaults to `http://127.0.0.1:5173/email-link`; open the captured link
to confirm registration or set a password in the UI. Registration sends `confirm_password` and
`privacy_accepted`; reports require a non-empty `period` for JSON and CSV requests.
Never expose the outbox through a public API.

For each of `SIS`, `LMS`, `SCHEDULING`, `ADMISSIONS`, set `<CODE>_MODULE_URL` and a distinct
random `<CODE>_MODULE_KEY` on trusted servers. Empty keys authorize nobody. Module keys are
accepted on documented server integration routes, including group synchronization, token exchange and
introspection. They must never be placed in frontend code. Set `<CODE>_MODULE_WEB_URL` to the
HTTPS landing page for one-time module launch. Adapter contracts are in BACKEND_DESIGN.md.

## Migrations and tests

Flyway validates and applies migrations V1-V8 on startup (V7 is MySQL-specific). Add a new migration instead of editing
an applied version. Demo data loads separately, only when the users table is empty.

For databases created by the old `schema.sql` prototype: back up first, confirm the original
`users`/`audit_entries` tables, then start once with `FLYWAY_BASELINE_ON_MIGRATE=true` (baseline 0).
Remove the override afterward. Invalid legacy role/status/access data must be fixed before V2.

```sh
cd backend
mvn test
mvn package
```

Tests use isolated H2 databases in MySQL mode. MySQL 8.4 migration and trigger checks, real
SMTP/module integration and load testing remain necessary before deployment. Previously issued
JWTs without persisted SQL sessions are rejected; sign in again.

Frontend checks:

```sh
cd frontend
npm ci
npm run build
npx playwright install chromium
npm test
```

Playwright checks the browser flows against controlled API responses, including registration payloads,
single-use confirmation submission, reports, access restrictions, user edits, notifications and settings.
The Java integration tests independently exercise those API contracts against an isolated database.
An optional browser test uses a real API: set `LIVE_API_TEST=1` and run `npm test` with a disposable,
seeded backend on port 8000. It creates test users, messages and announcements; use a test database.
The Vite server uses port 5173 strictly because the backend allows that development origin.

## Remaining requirements

The REST API implements the specified local workflows. Production integration still requires other
teams to implement and agree the module adapters, trust the introspection contract, provision distinct
module keys and URLs, and verify course ownership end to end. Deployment must provide HTTPS, ingress rate limits, secure secrets,
scheduled encrypted backups and restore drills, plus availability and performance validation. See
BACKEND_DESIGN.md for the use-case traceability and precise limits of the implementation.
