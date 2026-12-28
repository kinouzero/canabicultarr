import { test, expect } from '../coverage/fixture';
import { insightMeta, insightSensors, registerInsightRoutes } from './insights-fixture';

test('a paired link reopens only the requested editor after browser sign-in, without submitting changes', async ({ page }) => {
 const { errors } = await registerInsightRoutes(page, 'en');
 const id = '094bf5b3-afde-4598-8ff1-3f459a7d082c';
 const member = { id, name: 'Fictional member', email: 'member@example.test', isActive: true, permissionGrants: [], permissionDenials: [], permissions: [], permissionRoles: [], locationAccess: [], oidcLinked: false };
 const profile = { id, name: 'Team profile', permissions: [], isArchived: false, version: 1, assignedUsers: 0 };
 const sensor = { ...insightSensors[0], id, name: 'Test probe' };
 const source = { id, sensor, isEnabled: true, version: 1, credentialCurrent: true, lastReceivedAt: null, expiresAt: '2099-01-01T12:00:00Z' };
 let signedIn = false;
 await page.route('**/api/v1/auth/oidc', route => route.fulfill({ json: { data: { enabled: true, result: null } } }));
 await page.route('**/api/v1/auth/oidc/redirect', route => {
  signedIn = true;
  return route.fulfill({ status: 302, headers: { location: '/' } });
 });
 await page.route('**/api/v1/auth/user', route => signedIn
  ? route.fulfill({ json: { data: { ...member, id: 'insight-reader', permissions: ['administration.view', 'integrations.manage'] } } })
  : route.fulfill({ status: 401, json: { error: { code: 'auth.errors.unauthenticated' } } }));
 await page.route('**/api/v1/sensors/' + id, route => route.fulfill({ json: { data: sensor } }));
 for (const [resource, item] of Object.entries({ users: member, 'permission-roles': profile, 'integrations/http/sources': source })) {
  await page.route('**/api/v1/' + resource + '**', route => {
   expect(route.request().method()).toBe('GET');
   const exact = new URL(route.request().url()).searchParams.get('record_id') === id;
   return route.fulfill({ json: { data: exact ? [item] : [], meta: { ...insightMeta, total: exact ? 1 : 0 } } });
  });
 }
 await page.goto('/users/edit/' + id + '?discard=yes#private');
 await page.locator('a[href="/api/v1/auth/oidc/redirect"]').click();
 await expect(page.locator('#user-name')).toHaveValue(member.name);
 await expect(page).toHaveURL('/users');
 await page.goto('/access-profiles/edit/' + id);
 await expect(page.locator('#profile-name')).toHaveValue(profile.name);
 await expect(page).toHaveURL('/access-profiles');
 for (const mode of ['channel', 'source']) {
  await page.goto('/integrations/http/' + mode + '/' + id);
  await expect(page.getByRole('dialog')).toContainText(sensor.name);
  await expect(page).toHaveURL('/integrations/http');
 }
 expect(errors).toEqual([]);
});
