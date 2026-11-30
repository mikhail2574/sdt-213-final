# Core Platform — answers for the Scheduling team

Based on branch `feat/scheduling-canvas-integration` of [sdt-213-final](https://github.com/mikhail2574/sdt-213-final), which includes your repository as the submodule `Academic_Scheduling_Module` (branch `feature/core-platform-updates`, commit `1fbf851`). The earlier **TODO (Core)** items are now implemented and were tested end to end against your `core` profile.

## 1. Launch and logout

**How the launch ticket is bound**

- The ticket is **not bound to the browser.** It is bound to the Core user, their current Core session (`jti`) and the module code `scheduling`.
- It is 32 random bytes, stored only as a hash, single use, and valid for **60 seconds**.
- Core sends the same tab to `SCHEDULING_MODULE_WEB_URL?sso_ticket=<ticket>`.
- Please exchange it right away and keep it out of URLs, logs and the `Referer` header after that. For example, redirect to a clean URL once the exchange is done.
- The token you get from the exchange shares the Core session ID, so it stops working as soon as the Core session ends.

**Logout**

- There is no dedicated logout URL.
- Your **server** calls `POST /api/v1/auth/logout` with `Authorization: Bearer <module token>` and gets `204 No Content`.
- This ends the shared session, so the user is signed out of Core as well (global logout).
- Then send the user to `<portal>/login`.

**Switch account**

- Opening the portal root alone keeps the user signed in, because Core keeps its token in that tab's `sessionStorage`.
- To switch accounts, call logout first and then open `<portal>/login`.

**Where to call Core from:** always from your server. Core's CORS only allows the Core portal's origin.

## 2. API contract

Every error body has the same shape: `{"detail": "<message>"}`.

### `POST /api/v1/auth/module-exchange`

Headers: `X-Module-Key: <scheduling key>`, `Content-Type: application/json`. Do not send `Authorization`.

```json
{ "ticket": "<sso_ticket>" }
```

`200 OK`

```json
{
  "access_token": "<jwt>",
  "token_type": "bearer",
  "module": "scheduling",
  "expires_at": "2026-11-29T18:00:00Z"
}
```

| Case | Status | `detail` |
|---|---|---|
| Ticket expired, reused, unknown or issued for another module | **400** | `SSO ticket is invalid, expired or already used` |
| Invalid module key | **401** | `Invalid module credentials` |
| Blank module key | 401 | `Module credentials required` |
| User's Core session already ended | 401 | `Session is no longer active` |
| User lacks `modules.scheduling` | 403 | `Module access denied` |
| Scheduling turned off by an admin | 503 | `Module is disabled` |
| Missing header or field, or unknown JSON fields | 422 | `Invalid request fields` |

### `POST /api/v1/auth/introspect`

Header: `X-Module-Key`.

```json
{ "token": "<module access_token>" }
```

The call always returns `200` with one of these two bodies:

```json
{
  "active": true,
  "sub": "4",
  "exp": 1796000000,
  "role": "Operator",
  "permissions": ["dashboard.view", "modules.scheduling", "scheduling.manage", "users.view"],
  "module": "scheduling",
  "department": "IT Help Desk",
  "name": "Yaroslav Kalinichenko",
  "email": "staff@coreplatform.dev"
}
```

```json
{ "active": false }
```

- The only error is `401` for a bad or blank module key.
- `role` is the effective role: a Staff user with console access is returned as `Operator` or `Viewer`.
- `department` is the account's single department (may be empty). `name` and `email` are included as well; your `CoreJwtDecoder` does not map `name` yet (see section 6).

### `GET /api/v1/integrations/staff`

Header: `X-Module-Key: <scheduling key>`. Other module keys get `403`; a bad or blank key gets `401`.
It returns active staff in **your** role names, with the same mapping your `CoreJwtDecoder` applies:

```json
[
  { "id": "3", "name": "Dr. Daniel Reed", "email": "faculty@coreplatform.dev", "role": "INSTRUCTOR",
    "department": "Computer Science", "departments": [], "core_role": "Faculty" },
  { "id": "4", "name": "Yaroslav Kalinichenko", "email": "staff@coreplatform.dev", "role": "SCHEDULER",
    "department": "IT Help Desk", "departments": ["IT Help Desk"], "core_role": "Operator" }
]
```

- Faculty → `INSTRUCTOR`; Administrator/Staff/Operator/Viewer with `scheduling.manage` → `SCHEDULER`, with `departments: [department]`.
- Students, Applicants and accounts without `modules.scheduling` are not listed. `core_role` is extra information; your client ignores unknown fields.
- You can set `SCHEDULING_CORE_STAFF_ENABLED=true` now.

## 3. Roles and departments

**Roles**

- Core has no SCHEDULER role; it ships the permission **`scheduling.manage`** (granted to `Administrator` and `Operator` by default, configurable in Settings; never allowed for Viewer, Student or Applicant). You can drop `scheduling.schedule`.
- Core roles are `Administrator`, `Staff`, `Faculty`, `Student` and `Applicant`. Staff can additionally have console access `Operator` or `Viewer`.
- Every role except `Applicant` has `modules.scheduling`.

**Departments**

- Each user has **one** free-text `department` field of up to 100 characters. There are no codes.
- Examples: `Computer Science`, `Software Engineering`, `IT Help Desk`, `Dean's Office`, `Admissions`.
- A user cannot belong to more than one department.
- `department` is now in introspection and in the staff list. A Scheduler can edit subjects whose department equals theirs (for example, the demo `admin` is in `IT Services`).

## 4. Revocation

**On the Core side, revocation is immediate.** Every token check confirms that:

- the session has not been revoked (by logout or a password change),
- the user is `Active` (blocked users fail),
- the idle timeout has not passed (30 minutes by default; an admin can change it),
- the token has not passed its 8-hour maximum lifetime.

Role and permission changes are read live and show up on the next introspect. A password change revokes all of the user's sessions.

**A 30-second cache on your side is acceptable to us.**

Each introspect call resets the user's Core idle timer, so an active Scheduling session also keeps the Core session alive.

## 5. Shared demo

- **TODO (Core):** there is no shared deployment yet. Core currently runs only locally (backend `:8000`, portal `:5173`). We will send the backend URL and portal URL once it is deployed.
- **Callback:** Core sends users to a single configured `SCHEDULING_MODULE_WEB_URL`. It must be HTTPS, except `http://localhost` or `http://127.0.0.1`. Please send us the exact landing URL.
- **Module key:** we will generate `SCHEDULING_MODULE_KEY` and share it through a secure channel, never in chat or in the repository. Keep it on your server only.
- **Test accounts:** a fresh Core database creates one account per role, all `@coreplatform.dev`. On a fresh database the user IDs are 1–6 in this order:

  | ID | Login | Role |
  |---|---|---|
  | 1 | `admin` | Administrator |
  | 2 | `student` | Student |
  | 3 | `faculty` | Faculty |
  | 4 | `staff` | Staff (Operator) |
  | 5 | `viewer` | Staff (Viewer) |
  | 6 | `applicant` | Applicant (no Scheduling access) |

  We will confirm the IDs on the shared instance and send the passwords separately.

## 6. Integration status and requests to Scheduling

Verified end to end with your `core` profile (commit `1fbf851`): ticket launch and exchange, introspection and role mapping, the staff directory, `GET /reports?period=<term id>` (Core resolves the term name you show in `GET /api/terms`), and `GET /api/calendar` through Core's gateway, which the Core portal now shows as "This week". Core also publishes a published term to Canvas course calendars.

Run everything locally from our repository with `.\dev.cmd -Integrations` (Core :8000, portal :5173, Scheduling :8081, fake Canvas :8090).

Small changes on your side would improve the result:

1. **Names**: map the `name` claim from introspection in `CoreJwtDecoder` (`jwt.claim(SecurityConfig.NAME_CLAIM, result.name())`). Today a signed-in user's profile name becomes their Core ID ("3"), overwriting the name from the staff list.
2. **Students**: the student calendar is empty because `StubSisClient` does not know Core user IDs; a student's sections need a real enrollment source (SIS) or a Core group mapping.
3. **Notices**: to show timetable changes in the Core inbox, call `POST /api/v1/notifications` with your module key and explicit `user_ids` (category `timetable`).
