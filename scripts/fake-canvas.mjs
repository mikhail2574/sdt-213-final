#!/usr/bin/env node
// Local stand-in for a Canvas LMS instance, for demos and development only.
// It implements the small part of the Canvas REST API v1 that Core Platform uses:
//   GET  /api/v1/users/self, /api/v1/users/self/profile
//   GET  /api/v1/courses                       (Link-header pagination, per_page)
//   GET  /api/v1/accounts/:id/courses
//   GET  /api/v1/courses/:id/users              (include[]=email, include[]=enrollments)
//   GET  /api/v1/courses/:id/assignments
//   GET  /api/v1/announcements?context_codes[]=course_:id
//   GET|POST /api/v1/calendar_events, PUT|DELETE /api/v1/calendar_events/:id
// Data lives in memory and resets on restart. Open http://127.0.0.1:8090/ to see the courses and the
// calendar events Core has published. Requires: FAKE_CANVAS_TOKEN (the bearer token Core must send).
//
//   FAKE_CANVAS_TOKEN=local-demo-token node scripts/fake-canvas.mjs

import { createServer } from 'node:http'

const PORT = Number(process.env.FAKE_CANVAS_PORT || 8090)
const TOKEN = process.env.FAKE_CANVAS_TOKEN
if (!TOKEN) {
  console.error('Set FAKE_CANVAS_TOKEN to the access token Core Platform will send (CANVAS_API_TOKEN).')
  process.exit(1)
}
const ORIGIN = `http://127.0.0.1:${PORT}`
const hours = h => new Date(Date.now() + h * 3600_000).toISOString().replace(/\.\d{3}Z$/, 'Z')

const people = {
  reed: { id: 11, name: 'Dr. Daniel Reed', email: 'faculty@coreplatform.dev' },
  emma: { id: 12, name: 'Emma Johnson', email: 'student@coreplatform.dev' },
  staff: { id: 13, name: 'Yaroslav Kalinichenko', email: 'staff@coreplatform.dev' },
  noah: { id: 14, name: 'Noah Smith', email: 'noah.smith@example.edu' },
  lena: { id: 15, name: 'Lena Fischer', email: 'lena.fischer@example.edu' },
  guest: { id: 16, name: 'Prof. Ada Byron', email: 'ada.byron@example.edu' },
}

const courses = [
  {
    id: 101, name: 'Software Design and Testing', course_code: 'SDT 213',
    roster: [[people.reed, 'TeacherEnrollment'], [people.staff, 'TaEnrollment'], [people.emma, 'StudentEnrollment'], [people.noah, 'StudentEnrollment'], [people.lena, 'StudentEnrollment']],
    assignments: [
      { id: 5101, name: 'Lab 6: Integration tests', due_at: hours(20), points_possible: 10 },
      { id: 5102, name: 'Sprint review slides', due_at: hours(72), points_possible: 20 },
      { id: 5103, name: 'Final project report', due_at: hours(24 * 9), points_possible: 100 },
    ],
    announcements: [{ id: 7101, title: 'Lab moved to Founders 110', message: '<p>This week\'s lab meets in <strong>Founders 110</strong>.</p><p>Bring laptops &amp; chargers.</p>', posted_at: hours(-20) }],
  },
  {
    id: 102, name: 'Introduction to Programming', course_code: 'CS 101',
    roster: [[people.reed, 'TeacherEnrollment'], [people.emma, 'StudentEnrollment'], [people.noah, 'StudentEnrollment']],
    assignments: [{ id: 5201, name: 'Problem set 8', due_at: hours(24 * 4), points_possible: 15 }],
    announcements: [{ id: 7201, title: 'Office hours this Friday', message: '<p>Extra office hours on Friday 14:00–16:00.</p>', posted_at: hours(-3) }],
  },
  {
    id: 103, name: 'Calculus II', course_code: 'MATH 210',
    roster: [[people.guest, 'TeacherEnrollment'], [people.emma, 'StudentEnrollment']],
    assignments: [{ id: 5301, name: 'Integration techniques quiz', due_at: hours(24 * 6), points_possible: 5 }],
    announcements: [],
  },
]

const events = new Map()
let nextEvent = 90001

function send(res, status, body, headers = {}) {
  const text = body === undefined ? '' : typeof body === 'string' ? body : JSON.stringify(body)
  res.writeHead(status, { 'Content-Type': typeof body === 'string' ? 'text/html; charset=utf-8' : 'application/json', ...headers })
  res.end(text)
}

/** Canvas-style pagination: ?page=&per_page= with a Link header. */
function paged(res, url, items) {
  const perPage = Math.min(Math.max(Number(url.searchParams.get('per_page')) || 10, 1), 100)
  const page = Math.max(Number(url.searchParams.get('page')) || 1, 1)
  const slice = items.slice((page - 1) * perPage, page * perPage)
  const links = []
  const link = (p, rel) => {
    const next = new URL(url.pathname + url.search, ORIGIN)
    next.searchParams.set('page', String(p))
    next.searchParams.set('per_page', String(perPage))
    links.push(`<${next}>; rel="${rel}"`)
  }
  link(page, 'current')
  if (page * perPage < items.length) link(page + 1, 'next')
  link(1, 'first')
  send(res, 200, slice, { Link: links.join(', ') })
}

const courseJson = c => ({ id: c.id, name: c.name, course_code: c.course_code, workflow_state: 'available' })
const escape = s => String(s).replace(/[&<>"]/g, ch => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;' })[ch])

async function body(req) {
  const chunks = []
  for await (const chunk of req) chunks.push(chunk)
  const raw = Buffer.concat(chunks).toString('utf8')
  return raw ? JSON.parse(raw) : {}
}

function dashboard() {
  const rows = courses.map(c => {
    const own = [...events.values()].filter(e => e.context_code === `course_${c.id}`).sort((a, b) => a.start_at.localeCompare(b.start_at))
    const list = own.slice(0, 40).map(e => `<li>${escape(e.start_at)} – ${escape(e.end_at.slice(11))} · ${escape(e.title)} · ${escape(e.location_name || '')}</li>`).join('')
    return `<section><h2>${escape(c.course_code)} · ${escape(c.name)}</h2><p>${c.roster.length} people · ${c.assignments.length} assignments · ${own.length} calendar events from Core</p><ul>${list}</ul></section>`
  }).join('')
  return `<!doctype html><meta charset="utf-8"><title>Fake Canvas</title><style>body{font:15px system-ui;margin:40px;max-width:900px}h2{margin-top:32px}li{margin:4px 0}</style>
<h1>Fake Canvas (local demo)</h1><p>In-memory stand-in for the Canvas REST API used by Core Platform. Data resets on restart.</p>${rows}`
}

const server = createServer(async (req, res) => {
  const url = new URL(req.url, ORIGIN)
  const path = url.pathname
  if (req.method === 'GET' && (path === '/' || path === '/health')) return path === '/' ? send(res, 200, dashboard()) : send(res, 200, { status: 'ok' })
  if (req.headers.authorization !== `Bearer ${TOKEN}`) return send(res, 401, { errors: [{ message: 'Invalid access token.' }] })
  try {
    let m
    if (req.method === 'GET' && path === '/api/v1/users/self') return send(res, 200, { id: 1, name: 'Core Platform integration' })
    if (req.method === 'GET' && path === '/api/v1/users/self/profile')
      return send(res, 200, { id: 1, name: 'Core Platform integration', primary_email: 'canvas-integration@example.edu', login_id: 'canvas-integration@example.edu' })
    if (req.method === 'GET' && (path === '/api/v1/courses' || /^\/api\/v1\/accounts\/[^/]+\/courses$/.test(path))) return paged(res, url, courses.map(courseJson))
    if (req.method === 'GET' && (m = path.match(/^\/api\/v1\/courses\/(\d+)\/users$/))) {
      const course = courses.find(c => c.id === Number(m[1]))
      if (!course) return send(res, 404, { errors: [{ message: 'The specified resource does not exist.' }] })
      return paged(res, url, course.roster.map(([p, type]) => ({ id: p.id, name: p.name, sortable_name: p.name, login_id: p.email, email: p.email, enrollments: [{ type, enrollment_state: 'active' }] })))
    }
    if (req.method === 'GET' && (m = path.match(/^\/api\/v1\/courses\/(\d+)\/assignments$/))) {
      const course = courses.find(c => c.id === Number(m[1]))
      if (!course) return send(res, 404, { errors: [{ message: 'The specified resource does not exist.' }] })
      return paged(res, url, course.assignments.map(a => ({ ...a, course_id: course.id, published: true, html_url: `${ORIGIN}/courses/${course.id}/assignments/${a.id}` })))
    }
    if (req.method === 'GET' && path === '/api/v1/announcements') {
      const contexts = url.searchParams.getAll('context_codes[]')
      const items = courses.filter(c => contexts.includes(`course_${c.id}`))
        .flatMap(c => c.announcements.map(a => ({ ...a, context_code: `course_${c.id}`, html_url: `${ORIGIN}/courses/${c.id}/discussion_topics/${a.id}` })))
      return paged(res, url, items)
    }
    if (path === '/api/v1/calendar_events' && req.method === 'GET') {
      const contexts = url.searchParams.getAll('context_codes[]')
      return paged(res, url, [...events.values()].filter(e => contexts.length === 0 || contexts.includes(e.context_code)))
    }
    if (path === '/api/v1/calendar_events' && req.method === 'POST') {
      const fields = (await body(req)).calendar_event || {}
      if (!/^course_\d+$/.test(fields.context_code || '') || !fields.start_at || !fields.end_at) return send(res, 400, { errors: [{ message: 'context_code, start_at and end_at are required' }] })
      const event = { id: nextEvent++, ...fields }
      events.set(event.id, event)
      return send(res, 201, event)
    }
    if ((m = path.match(/^\/api\/v1\/calendar_events\/(\d+)$/))) {
      const id = Number(m[1])
      if (!events.has(id)) return send(res, 404, { errors: [{ message: 'The specified resource does not exist.' }] })
      if (req.method === 'DELETE') { const gone = events.get(id); events.delete(id); return send(res, 200, gone) }
      if (req.method === 'PUT') { const event = { ...events.get(id), ...((await body(req)).calendar_event || {}), id }; events.set(id, event); return send(res, 200, event) }
    }
    send(res, 404, { errors: [{ message: 'The specified resource does not exist.' }] })
  } catch (error) {
    send(res, 400, { errors: [{ message: String(error.message || error) }] })
  }
})

server.listen(PORT, '127.0.0.1', () => console.log(`Fake Canvas listening on ${ORIGIN}`))
