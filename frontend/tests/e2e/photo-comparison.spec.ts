import { test, expect } from '../coverage/fixture';
import { insightRoutes, insightMeta } from './insights-fixture';
import { openModule, revealTabbedControl } from './navigation';

test('gallery preserves the cover, orders uploads and compares distinct previews without downloading originals', async ({ page }) => {
 const { errors } = await insightRoutes(page);
 const downloads: string[] = [];
 const site = { id: 'site-one', kind: 'site', name: 'Fictional site', childrenCount: 0, canManage: false, canSelect: true, wateringAlertDays: 3, photoUrl: null, hasPhoto: true };
 await page.route('**/api/v1/**', async route => {
  const url = new URL(route.request().url());
  const path = url.pathname;
  if (path.endsWith('/auth/user')) return route.fulfill({ json: { data: { id: 'insight-reader', name: 'Fictional user', permissions: ['locations.view'], isActive: true } } });
  if (path.endsWith('/sites')) return route.fulfill({ json: { data: [site], meta: insightMeta } });
  if (path.endsWith('/locations/site/site-one')) return route.fulfill({ json: { data: site } });
  if (path.endsWith('/locations/site/site-one/photos')) {
   const current = Number(url.searchParams.get('page'));
   const photos = [1, 3, 2].map(day => ({ id: String(day), name: 'Day ' + day, createdAt: '2026-03-0' + day + 'T09:00:00Z', isCover: day === 1, url: '/api/v1/documents/' + day + '/preview?version=1' }));
   return route.fulfill({ json: { data: photos.slice((current - 1) * 2, current * 2), meta: { current_page: current, last_page: 2, per_page: 2, total: 3 } } });
  }
  if (path.includes('/documents/')) {
   downloads.push(path);
   return route.fulfill({ contentType: 'image/png', body: Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=', 'base64') });
  }
  return route.fallback();
 });
 await page.reload();
 await openModule(page, 'locations');
 await page.getByRole('button', { name: 'Photos et informations de Fictional site', exact: true }).first().click();
 await page.setViewportSize({ width: 375, height: 812 });
 const gallery = page.getByRole('region', { name: 'Galerie photo' });
 await gallery.getByRole('button', { name: 'Plus de photos' }).click();
 await expect(gallery.getByRole('group').getByRole('button')).toHaveText(['03/03/2026', '02/03/2026', '01/03/2026']);
 await expect(gallery.getByRole('button', { name: 'Agrandir Day 1' })).toBeVisible();
 const trigger = gallery.getByRole('button', { name: 'Comparer deux photos' });
 await trigger.click();
 const dialog = page.getByRole('dialog', { name: 'Comparer deux photos' });
 const slider = dialog.getByRole('slider');
 await expect(slider).toHaveValue('50');
 await slider.press('ArrowRight');
 await expect(slider).toHaveValue('51');
 await expect(dialog.getByRole('img', { name: 'Day 1' })).toBeVisible();
 await expect(dialog.getByRole('img', { name: 'Day 3' })).toBeVisible();
 const selects = dialog.locator('select');
 await (await revealTabbedControl(selects.first())).selectOption('2');
 await expect(dialog.getByRole('img', { name: 'Day 2' })).toBeVisible();
 await (await revealTabbedControl(selects.last())).selectOption('2');
 await expect(selects.first()).toHaveValue('3');
 await expect(selects.last()).toHaveValue('2');
 await expect.poll(() => downloads.filter(path => path.endsWith('/image-preview'))).toContain('/api/v1/documents/2/image-preview');
 expect(downloads.some(path => path.endsWith('/preview'))).toBe(false);
 await page.keyboard.press('Escape');
 await expect(dialog).toHaveCount(0);
 await expect(trigger).toBeFocused();
 await expect(gallery.getByRole('button', { name: 'Agrandir Day 1' })).toBeVisible();
 expect(errors).toEqual([]);
});
