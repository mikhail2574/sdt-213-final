import { useCurrentUser } from '../../auth/useAuth'
import { ANNOUNCEMENT_CATEGORY } from '../../lib/constants'
import SectionHeader from '../../components/ui/SectionHeader'
import NotificationList from '../notifications/NotificationList'
import useNotifications from '../notifications/useNotifications'
import CanvasUpcoming from './CanvasUpcoming'
import ClassWeek from './ClassWeek'
import Greeting from './Greeting'
import ModuleTiles from './ModuleTiles'

const FEED_SIZE = 3

/**
 * Portal home: module tiles, this week's classes (Academic Scheduling), work due in Canvas,
 * then university announcements and the latest notifications.
 */
export default function HomePage() {
  const user = useCurrentUser()
  const { items } = useNotifications()
  const announcements = items.filter(item => item.category === ANNOUNCEMENT_CATEGORY).slice(0, FEED_SIZE)
  const latest = items.filter(item => item.category !== ANNOUNCEMENT_CATEGORY).slice(0, FEED_SIZE)
  const modules = (user.modules ?? []).map(module => module.code)

  return (
    <>
      <Greeting />
      <ModuleTiles />
      {(modules.includes('scheduling') || modules.includes('lms')) && (
        <div className="mt-14 grid gap-12 lg:grid-cols-2">
          {modules.includes('scheduling') && (
            <section>
              <SectionHeader title="This week" description="Your classes from Academic Scheduling." />
              <ClassWeek />
            </section>
          )}
          {modules.includes('lms') && (
            <section>
              <SectionHeader title="Due in Canvas" description="Assignments from your synchronized courses." />
              <CanvasUpcoming />
            </section>
          )}
        </div>
      )}
      <div className="mt-14 grid gap-12 lg:grid-cols-2">
        <section>
          <SectionHeader title="Announcements" />
          <NotificationList items={announcements} emptyMessage="No announcements yet." />
        </section>
        <section>
          <SectionHeader title="Latest notifications" />
          <NotificationList items={latest} emptyMessage="You are all caught up." />
        </section>
      </div>
    </>
  )
}
