# SDT-213 University Platform

Core Platform & Admin (this team) integrated with Academic Scheduling (Team 3) and Canvas LMS.

| Folder | What it is |
| --- | --- |
| `Core_Platform_Admin_App/` | Core Platform: Spring Boot API (MySQL) and React portal / admin console |
| `Academic_Scheduling_Module/` | Git submodule: [MOvcharenko/ItSE-Final-Group-3](https://github.com/MOvcharenko/ItSE-Final-Group-3), branch `feature/core-platform-updates` |
| `scripts/` | `dev.ps1` launcher (used by `dev.cmd`) and `fake-canvas.mjs`, a local Canvas API stand-in |
| `README_FIRST.txt` | Submission package contents (reports, diagrams, time logs) |

```powershell
git clone --recurse-submodules https://github.com/mikhail2574/sdt-213-final.git
cd sdt-213-final
.\dev.cmd -Integrations
```

Requires Docker Desktop, JDK 21+ (Scheduling; Core needs 17+), Maven and Node.js 22.12+.
Open http://127.0.0.1:5173 and sign in as `admin@coreplatform.dev` / `admin123`.
`.\dev.cmd stop` stops everything. Details: [Core_Platform_Admin_App/README.md](Core_Platform_Admin_App/README.md).

```mermaid
flowchart LR
  Portal[Core portal :5173] -->|/api/v1| Core[Core API :8000]
  Portal -->|tile: one-time ticket| Sched[Academic Scheduling :8081]
  Sched -->|module-exchange, introspect, integrations/staff| Core
  Core -->|gateway: /api/calendar, /reports, /api/terms| Sched
  Core -->|courses, rosters, assignments, announcements| Canvas[Canvas LMS]
  Core -->|timetable as calendar events| Canvas
```

- **Single sign-on**: the Academic Scheduling tile opens Scheduling already signed in; Core stays the only account store.
- **Roles**: Core decides who is a Scheduler (`scheduling.manage`), instructor or student; Scheduling reads it on every request.
- **Portal home**: this week's classes from Scheduling and the work due in Canvas, side by side.
- **Canvas → Core**: course groups for messaging and course announcements, deadline reminders, forwarded announcements.
- **Scheduling → Canvas**: one click publishes a term's timetable to the Canvas course calendars, idempotently.
- **Reports and monitoring**: Scheduling metrics in Core reports; Scheduling and Canvas health in System status.

To update the submodule to the latest commit of its branch: `git submodule update --remote Academic_Scheduling_Module`, then commit the new pointer.
