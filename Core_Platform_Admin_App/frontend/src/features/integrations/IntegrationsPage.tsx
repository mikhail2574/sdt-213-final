import { useState, type FormEvent } from 'react'
import { integrationsApi, type CanvasRun, type CanvasSyncResult, type CanvasTokenOwner, type TimetableResult } from '../../api/integrationsApi'
import Alert from '../../components/ui/Alert'
import AsyncView from '../../components/ui/AsyncView'
import Badge from '../../components/ui/Badge'
import Button from '../../components/ui/Button'
import Card from '../../components/ui/Card'
import EmptyState from '../../components/ui/EmptyState'
import SectionHeader from '../../components/ui/SectionHeader'
import StatCard from '../../components/ui/StatCard'
import { Table, Td } from '../../components/ui/Table'
import Field from '../../components/form/Field'
import Input from '../../components/form/Input'
import useAction from '../../hooks/useAction'
import useAsync from '../../hooks/useAsync'
import { formatRelative, plural } from '../../lib/format'
import { currentTerm } from '../reports/currentTerm'

function RunLine({ run, label }: { run: CanvasRun | null; label: string }) {
  if (!run) return <p className="text-sm text-muted">{label}: never.</p>
  return (
    <p className="text-sm">
      {label}: {formatRelative(run.finished_at)} by {run.actor}{' '}
      <Badge tone={run.success ? 'blue' : 'rose'}>{run.success ? 'Succeeded' : 'Failed'}</Badge>
      {!run.success && <span className="mt-1 block text-muted">{run.summary}</span>}
    </p>
  )
}

function TokenOwner({ owner }: { owner: CanvasTokenOwner | null }) {
  if (!owner) return null
  return (
    <p className="text-sm">
      Token owner: {owner.name || 'unknown'}
      {owner.email ? ` (${owner.email})` : ''}{' '}
      {owner.core_user_id ? (
        <Badge tone="blue">Linked to Core account #{owner.core_user_id}</Badge>
      ) : (
        <>
          <Badge tone="rose">No Core account</Badge>
          <span className="mt-1 block text-muted">
            Create a Core account with this email to show this person's own Canvas deadlines and announcements in the portal.
          </span>
        </>
      )}
    </p>
  )
}

function SyncSummary({ result }: { result: CanvasSyncResult }) {
  return (
    <Alert tone={result.warnings.length ? 'info' : 'success'}>
      <p>
        Synchronized {plural(result.courses, 'course')}: {plural(result.linked_groups, 'course group')} updated,{' '}
        {plural(result.matched_users, 'Canvas user')} matched to Core accounts ({result.unmatched_users} without a Core account),{' '}
        {plural(result.assignments, 'upcoming assignment')}, {plural(result.announcements_forwarded, 'announcement')} forwarded and{' '}
        {plural(result.deadline_reminders, 'deadline reminder')} sent.
        {result.rosters_skipped > 0 && ` Rosters of ${plural(result.rosters_skipped, 'course')} were not read, because the token owner is only a student there.`}
      </p>
      {result.warnings.length > 0 && (
        <ul className="mt-2 list-disc pl-5">
          {result.warnings.map(warning => (
            <li key={warning}>{warning}</li>
          ))}
        </ul>
      )}
    </Alert>
  )
}

function TimetableSummary({ result }: { result: TimetableResult }) {
  return (
    <Alert tone={result.unmatched_courses.length ? 'info' : 'success'}>
      <p>
        {result.term}: {plural(result.meetings, 'class meeting')} read from Academic Scheduling. Canvas calendars: {result.created} created,{' '}
        {result.updated} updated, {result.unchanged} unchanged, {result.deleted} removed.
      </p>
      {result.unmatched_courses.length > 0 && (
        <p className="mt-1">No Canvas course has these course codes: {result.unmatched_courses.join(', ')}.</p>
      )}
    </Alert>
  )
}

/**
 * Connected systems: Canvas LMS (courses, rosters, deadlines, announcements) and the
 * Academic Scheduling → Canvas calendar bridge. Administrator only (settings.manage).
 */
export default function IntegrationsPage() {
  const status = useAsync(integrationsApi.canvasStatus, [])
  const [synced, setSynced] = useState<CanvasSyncResult | null>(null)
  const [published, setPublished] = useState<TimetableResult | null>(null)
  const [term, setTerm] = useState(currentTerm)

  const sync = useAction(async () => {
    setSynced(await integrationsApi.canvasSync())
    status.reload()
  })
  const publish = useAction(async (event: FormEvent) => {
    event.preventDefault()
    setPublished(await integrationsApi.publishTimetable(term.trim()))
    status.reload()
  })

  return (
    <AsyncView state={status} loadingLabel="Checking integrations…">
      {data => (
        <div className="space-y-14">
          <section>
            <SectionHeader
              title="Canvas LMS"
              description={
                data.configured
                  ? `${data.base_url}${data.account_id ? ` · account ${data.account_id}` : ''} · ${data.auto_sync ? 'synchronizes automatically' : 'manual synchronization'} · ${data.time_zone}`
                  : 'Courses, rosters, deadlines and announcements from Canvas.'
              }
              actions={
                <>
                  <Badge tone={data.configured ? 'blue' : 'neutral'}>{data.configured ? 'Connected' : 'Not configured'}</Badge>
                  <Button variant="primary" onClick={() => void sync.run()} busy={sync.busy || data.running} busyText="Synchronizing…" disabled={!data.configured}>
                    Sync now
                  </Button>
                </>
              }
            />
            <div className="space-y-6">
              {!data.configured && <Alert tone="info">{data.problem}</Alert>}
              {sync.error && <Alert>{sync.error}</Alert>}
              {synced && <SyncSummary result={synced} />}
              <Card>
                <div className="grid gap-6 sm:grid-cols-3 lg:grid-cols-5">
                  <StatCard label="Canvas courses" value={data.counts.courses} />
                  <StatCard label="Core course groups" value={data.counts.linked_groups} note="Messaging and COURSE: announcements" />
                  <StatCard label="Matched people" value={data.counts.matched_users} note="Matched by email" />
                  <StatCard label="Upcoming assignments" value={data.counts.upcoming_assignments} note="Shown on students' home page" />
                  <StatCard label="Calendar events" value={data.counts.calendar_events} note="Published from Scheduling" />
                </div>
              </Card>
              <RunLine run={data.last_sync} label="Last synchronization" />
              <TokenOwner owner={data.token_owner} />
              {data.courses.length === 0 ? (
                <EmptyState message="No Canvas courses synchronized yet." />
              ) : (
                <Table headers={['Course', 'Core group', 'Teacher', 'People matched', 'Upcoming', 'Calendar']}>
                  {data.courses.map(course => (
                    <tr key={course.canvas_id}>
                      <Td>
                        <span className="font-medium">{course.course_code}</span>
                        <span className="block text-muted">{course.name}</span>
                      </Td>
                      <Td>{course.group_code ? <Badge tone="blue">{course.group_code}</Badge> : <Badge tone="rose">No teacher match</Badge>}</Td>
                      <Td>{course.teacher ?? '—'}</Td>
                      <Td>
                        {course.matched_users} / {course.canvas_users}
                      </Td>
                      <Td>{course.upcoming_assignments}</Td>
                      <Td>{course.calendar_events}</Td>
                    </tr>
                  ))}
                </Table>
              )}
            </div>
          </section>

          <section>
            <SectionHeader
              title="Academic Scheduling → Canvas calendar"
              description="Publishes every class meeting of a published term to the matching Canvas course calendars. Courses match by course code; re-publishing only sends changes."
            />
            <div className="space-y-6">
              <form onSubmit={event => void publish.run(event)} className="flex flex-wrap items-end gap-4">
                <div className="w-64">
                  <Field label="Scheduling term" hint="Term name as in Academic Scheduling">
                    <Input value={term} onChange={event => setTerm(event.target.value)} maxLength={100} required />
                  </Field>
                </div>
                <Button type="submit" variant="primary" busy={publish.busy} busyText="Publishing…" disabled={!data.configured || !term.trim()}>
                  Publish timetable
                </Button>
              </form>
              {publish.error && <Alert>{publish.error}</Alert>}
              {published && <TimetableSummary result={published} />}
              <RunLine run={data.last_timetable} label="Last timetable publish" />
            </div>
          </section>
        </div>
      )}
    </AsyncView>
  )
}
