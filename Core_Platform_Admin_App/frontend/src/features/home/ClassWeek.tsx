import { ApiError } from '../../api/client'
import { integrationsApi, type ClassMeeting } from '../../api/integrationsApi'
import EmptyState from '../../components/ui/EmptyState'
import Loader from '../../components/ui/Loader'
import useAsync from '../../hooks/useAsync'

const DAY = new Intl.DateTimeFormat(undefined, { weekday: 'long', day: 'numeric', month: 'short' })

function dayLabel(date: string) {
  // Scheduling dates are local calendar dates; parse them without a time-zone shift.
  const [year, month, day] = date.split('-').map(Number)
  return DAY.format(new Date(year, month - 1, day))
}

function unavailable(error: Error) {
  if (error instanceof ApiError && error.status === 503) return 'Academic Scheduling is not connected yet.'
  if (error instanceof ApiError && (error.status === 401 || error.status === 403))
    return 'Academic Scheduling has no timetable role for your account.'
  return 'Academic Scheduling is unavailable right now.'
}

/** This week's classes from Academic Scheduling, read through the Core gateway with the user's own session. */
export default function ClassWeek() {
  const week = useAsync(() => integrationsApi.classWeek(), [])

  if (week.error) return <EmptyState message={unavailable(week.error)} />
  if (!week.data) return <Loader label="Loading your timetable…" />
  if (!week.data.enrollmentAvailable) return <EmptyState message="Scheduling could not confirm your enrollments right now." />
  if (week.data.events.length === 0) return <EmptyState message="No classes this week." />

  const days = new Map<string, ClassMeeting[]>()
  for (const event of week.data.events) days.set(event.date, [...(days.get(event.date) ?? []), event])

  return (
    <ol className="space-y-5">
      {[...days.entries()].map(([date, events]) => (
        <li key={date}>
          <p className="mb-2 text-xs font-medium tracking-wide text-muted uppercase">{dayLabel(date)}</p>
          <ul className="divide-y divide-line rounded-2xl bg-surface">
            {events.map(event => (
              <li key={`${event.sectionId}-${event.start}`} className="flex items-start gap-4 px-4 py-3">
                <span className="w-24 shrink-0 text-sm tabular-nums">
                  {event.start.slice(0, 5)}–{event.end.slice(0, 5)}
                </span>
                <span className="min-w-0">
                  <span className="block font-medium">
                    {event.courseCode}
                    {event.sectionNumber ? `-${event.sectionNumber}` : ''} · {event.courseTitle}
                  </span>
                  <span className="block text-sm text-muted">
                    {[event.roomName ? `${event.roomName}${event.building ? `, ${event.building}` : ''}` : 'Room to be announced',
                      // Scheduling shows a bare user ID until it has the person's name; skip those.
                      event.instructors.map(i => i.name).filter(name => !/^\d+$/.test(name)).join(', ')]
                      .filter(Boolean)
                      .join(' · ')}
                    {event.termStatus === 'DRAFT' ? ' · draft' : ''}
                  </span>
                </span>
              </li>
            ))}
          </ul>
        </li>
      ))}
    </ol>
  )
}
