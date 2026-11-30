import { integrationsApi } from '../../api/integrationsApi'
import Badge from '../../components/ui/Badge'
import EmptyState from '../../components/ui/EmptyState'
import Loader from '../../components/ui/Loader'
import useAsync from '../../hooks/useAsync'
import { formatRelative } from '../../lib/format'

const DAY_MS = 24 * 60 * 60 * 1000
/** "Tue 1 Dec, 22:59" in the viewer's time zone. */
const DUE = new Intl.DateTimeFormat('en-GB', { weekday: 'short', day: 'numeric', month: 'short', hour: '2-digit', minute: '2-digit' })

/** Canvas assignments due in the next two weeks for the user's synchronized courses. */
export default function CanvasUpcoming() {
  const upcoming = useAsync(integrationsApi.canvasUpcoming, [])

  if (upcoming.error) return <EmptyState message={upcoming.error.message} />
  if (!upcoming.data) return <Loader label="Loading Canvas…" />
  if (!upcoming.data.configured) return <EmptyState message="Canvas is not connected yet." />
  if (upcoming.data.items.length === 0) return <EmptyState message="Nothing due in Canvas in the next two weeks." />

  return (
    <ul className="divide-y divide-line">
      {upcoming.data.items.map(item => {
        const soon = new Date(item.due_at).getTime() - Date.now() < DAY_MS
        return (
          <li key={item.id} className="flex items-start justify-between gap-4 py-3">
            <div className="min-w-0">
              {item.html_url ? (
                <a href={item.html_url} target="_blank" rel="noopener noreferrer" className="font-medium hover:underline">
                  {item.title}
                </a>
              ) : (
                <span className="font-medium">{item.title}</span>
              )}
              <p className="text-sm text-muted">
                {item.course_code} · due {DUE.format(new Date(item.due_at))}
                {item.points != null ? ` · ${item.points} pts` : ''}
              </p>
            </div>
            <Badge tone={soon ? 'rose' : 'lilac'}>{formatRelative(item.due_at)}</Badge>
          </li>
        )
      })}
    </ul>
  )
}
