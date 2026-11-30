import { test, expect, type Page } from '@playwright/test'

// UI side of the Phase II test cases that workflows.spec.ts does not cover yet.
// The API side of every test case is in backend/src/test/java/dev/coreplatform/testplan.

const admin = {
  id: 1, name: 'Mykhailo Naumenko', email: 'admin@coreplatform.dev', role: 'Administrator', status: 'Active', department: 'IT Services',
  console_access: null, email_preferences: [], modules: [],
  permissions: ['dashboard.view', 'users.view', 'users.edit', 'users.create', 'roles.manage', 'settings.manage', 'audit.view'],
}
const consolePages = ['Dashboard', 'Users', 'Roles & access', 'Settings', 'System status', 'Activity log']

async function mockApi(page: Page, user: object) {
  await page.route('**/api/v1/**', route => route.fulfill({ status: 503, json: { detail: 'Not available in this test' } }))
  await page.route('**/api/v1/notifications*', route => route.fulfill({ json: { unread_count: 0, items: [], has_more: false, next_before: 0 } }))
  await page.route('**/api/v1/me', route => route.fulfill({ json: user }))
}

async function signInWithForm(page: Page, status: number, body: object) {
  await page.route('**/api/v1/auth/login', route => route.fulfill({ status, json: body }))
  await page.goto('/login')
  await page.getByLabel('Email address').fill('admin@coreplatform.dev')
  await page.getByLabel('Password').fill('admin123')
  await page.getByRole('button', { name: 'Sign in', exact: true }).click()
}

const nav = (page: Page) => page.getByRole('navigation', { name: 'Main navigation' })

test('TC1 administrator lands on the dashboard with every console page in the sidebar', async ({ page }) => {
  await mockApi(page, admin)
  await signInWithForm(page, 200, { access_token: 'token', token_type: 'bearer', user: admin })
  await expect(page).toHaveURL(/\/admin\/dashboard$/)
  for (const name of consolePages) await expect(nav(page).getByRole('link', { name, exact: true })).toBeVisible()
})

test('TC2 student sees the LMS, SIS and Scheduling tiles and no console pages', async ({ page }) => {
  const modules = [{ code: 'lms', name: 'LMS Core' }, { code: 'sis', name: 'SIS' }, { code: 'scheduling', name: 'Academic Scheduling' }]
  await page.addInitScript(() => sessionStorage.setItem('core_token', 'token'))
  await mockApi(page, { ...admin, role: 'Student', permissions: ['directory.view', 'messages.send'], modules })
  await page.goto('/home')
  for (const { name } of modules) await expect(page.getByRole('button', { name: new RegExp(name) })).toBeVisible()
  for (const name of consolePages) await expect(nav(page).getByRole('link', { name, exact: true })).toHaveCount(0)
})

for (const [tc, status, detail] of [['TC3', 401, 'Invalid email or password'], ['TC4', 423, 'Account is locked for up to 15 minutes']] as const) {
  test(`${tc} sign-in error "${detail}" keeps the user on the sign-in page`, async ({ page }) => {
    await signInWithForm(page, status, { detail })
    await expect(page.getByRole('alert')).toContainText(detail)
    await expect(page).toHaveURL(/\/login$/)
  })
}

test('TC6 sign out returns to the sign-in page', async ({ page }) => {
  await mockApi(page, admin)
  await page.route('**/api/v1/auth/logout', route => route.fulfill({ status: 204 }))
  await page.goto('/login')
  await page.evaluate(() => sessionStorage.setItem('core_token', 'token'))
  await page.goto('/admin/users')
  await page.getByRole('button', { name: 'Sign out' }).click()
  await expect(page).toHaveURL(/\/login$/)
  await page.goto('/admin/users')
  await expect(page).toHaveURL(/\/login$/)
})

test('TC24 operator sees the role fields disabled', async ({ page }) => {
  const mia = { id: 7, name: 'Mia Davis', email: 'mia.davis@coreplatform.dev', role: 'Student', console_access: null, department: '', status: 'Active', last_login: null }
  await page.addInitScript(() => sessionStorage.setItem('core_token', 'token'))
  await mockApi(page, { ...admin, role: 'Staff', console_access: 'Operator', permissions: ['users.view', 'users.edit', 'dashboard.view'] })
  await page.route('**/api/v1/users?*', route => route.fulfill({ json: { items: [mia], total: 1, page: 0, size: 25 } }))
  await page.goto('/admin/users')
  await page.getByRole('button', { name: /Mia Davis/ }).click()
  await expect(page.getByRole('dialog').getByLabel('Role', { exact: true })).toBeDisabled()
})
