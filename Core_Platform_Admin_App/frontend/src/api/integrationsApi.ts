import { request } from './client'

/** One meeting from Academic Scheduling's GET /api/calendar, read through the Core gateway. */
export interface ClassMeeting {
  sectionId: string
  courseCode: string
  courseTitle: string
  sectionNumber: string | null
  date: string
  start: string
  end: string
  roomName: string | null
  building: string | null
  instructors: { id: string; name: string }[]
  termName: string
  termStatus: 'DRAFT' | 'PUBLISHED'
}

export interface ClassWeek {
  scope: string
  from: string
  to: string
  enrollmentAvailable: boolean
  events: ClassMeeting[]
}

export interface CanvasAssignment {
  id: number
  title: string
  due_at: string
  html_url: string
  points: number | null
  course_code: string
  course_name: string
}

export interface CanvasRun {
  actor: string
  started_at: string
  finished_at: string
  success: boolean
  /** JSON summary on success, error message on failure. */
  summary: string
}

export interface CanvasCourse {
  canvas_id: number
  course_code: string
  name: string
  group_code: string | null
  teacher: string | null
  canvas_users: number
  matched_users: number
  synced_at: string
  upcoming_assignments: number
  calendar_events: number
}

/** Who the Canvas token belongs to, and the Core account with the same email (null when there is none). */
export interface CanvasTokenOwner {
  name: string
  email: string
  core_user_id: number | null
}

export interface CanvasStatus {
  configured: boolean
  problem: string | null
  base_url: string | null
  account_id: string | null
  auto_sync: boolean
  time_zone: string
  running: boolean
  counts: { courses: number; linked_groups: number; matched_users: number; upcoming_assignments: number; calendar_events: number }
  last_sync: CanvasRun | null
  token_owner: CanvasTokenOwner | null
  last_timetable: CanvasRun | null
  courses: CanvasCourse[]
}

export interface CanvasSyncResult {
  courses: number
  linked_groups: number
  matched_users: number
  unmatched_users: number
  assignments: number
  announcements_forwarded: number
  deadline_reminders: number
  rosters_skipped: number
  token_owner: CanvasTokenOwner | null
  warnings: string[]
}

export interface TimetableResult {
  term: string
  term_id: string
  meetings: number
  created: number
  updated: number
  unchanged: number
  deleted: number
  unmatched_courses: string[]
}

export const integrationsApi = {
  /** This week's classes for the signed-in user, straight from Academic Scheduling via the gateway. */
  classWeek: (date?: string) =>
    request<ClassWeek>('/modules/scheduling/api/calendar', { params: { view: 'WEEK', date }, upstream: true }),

  canvasUpcoming: () => request<{ configured: boolean; items: CanvasAssignment[] }>('/me/canvas/upcoming'),

  canvasStatus: () => request<CanvasStatus>('/integrations/canvas'),

  canvasSync: () => request<CanvasSyncResult>('/integrations/canvas/sync', { method: 'POST' }),

  publishTimetable: (term: string) =>
    request<TimetableResult>('/integrations/canvas/timetable', { method: 'POST', body: { term } }),
}
