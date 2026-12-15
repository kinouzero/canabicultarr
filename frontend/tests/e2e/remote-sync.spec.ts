import { test, expect } from '../coverage/fixture';
import { insightRoutes, insightSensors } from './insights-fixture';
import { openModule } from './navigation';

test('provider cadence distinguishes paused collection from configured credentials', async ({ page }) => {
 const { errors } = await insightRoutes(page);
 await page.route('**/api/v1/auth/user', route => route.fulfill({ json: { data: { id: 'sync-reader', name: 'Sync reader', email: 'sync@example.test', permissions: ['integrations.manage'], isActive: true, oidcLinked: false } } }));
 let enabled = true;
 await page.route('**/api/v1/integrations/home-assistant', route => route.fulfill({ json: { data: { configured: true, sync: { enabled, configurationValid: true, intervalSeconds: 300, eventsEnabled: enabled, linksCount: 0, lastAttemptAt: null, lastSuccessAt: null, nextEligibleAt: null } } } }));
 await page.route('**/api/v1/integrations/home-assistant/links?**', route => route.fulfill({ json: { data: [], meta: { current_page: 1, last_page: 1, per_page: 20, total: 0 } } }));
 await page.reload(); await openModule(page, 'ha');
 const summary = page.getByRole('region', { name: 'Synchronisation automatique' });
 await expect(summary.getByText('Toutes les 5 min', { exact: true })).toBeVisible();
 await expect(summary.getByText('Collecte automatique activée', { exact: true })).toBeVisible();
 await expect(summary.getByText('Événements activés ; réconciliation périodique conservée.', { exact: true })).toBeVisible();
 enabled = false;
 await page.getByRole('button', { name: 'Actualiser', exact: true }).click();
 await expect(summary.getByText('Collecte automatique en pause', { exact: true })).toBeVisible();
 await expect(summary.getByText('Toutes les 5 min', { exact: true })).toHaveCount(0);
 expect(errors).toEqual([]);
});

test('one removal per missing device, including hidden channels, with a fresh check on conflict', async ({ page }) => {
 const { errors } = await insightRoutes(page);
 const root = '**/api/v1/integrations/home-assistant';
 const revision = 'a'.repeat(64);
 const removed: string[] = [];
 let checks = 0;
 let returned = false;
 const devices = ['Prise', 'Prise', 'Lampe', 'Pompe'];
 const links = devices.map((name, index) => ({
  id: String(index), entityId: 'sensor.channel_' + index, isEnabled: index !== 1, version: 1,
  sensor: { ...insightSensors[index]!, device: { ...insightSensors[index]!.device, id: name, name } },
 }));
 await page.route('**/api/v1/auth/user', route => route.fulfill({ json: { data: { id: 'sync-reader', name: 'Sync reader', email: 'sync@example.test', permissions: ['integrations.manage'], isActive: true, oidcLinked: false } } }));
 await page.route(root, route => route.fulfill({ json: { data: { configured: true, sync: null } } }));
 await page.route(root + '/links?**', route => {
  const data = links.filter(link => !removed.includes(link.sensor.device.id));
  return route.fulfill({ json: { data, meta: { current_page: 1, last_page: 1, total: data.length, per_page: 20 } } });
 });
 await page.route(root + '/devices/check', route => {
  checks++;
  expect(route.request().postDataJSON().asset_ids).toEqual(['Prise', 'Lampe', 'Pompe'].filter(id => !removed.includes(id)));
  const data = [
   { assetId: 'Prise', name: 'Prise', status: 'missing', channels: 5, plants: 1, revision },
   { assetId: 'Lampe', name: 'Lampe', status: 'unavailable', channels: 1, plants: 0, revision: null },
   { assetId: 'Pompe', name: 'Pompe', status: 'missing', channels: 1, plants: 0, revision },
  ].filter(issue => !removed.includes(issue.assetId) && !(returned && issue.assetId === 'Pompe'));
  return route.fulfill({ json: { data } });
 });
 await page.route(root + '/devices/Prise', route => {
  expect(route.request().method()).toBe('DELETE');
  expect(route.request().postDataJSON()).toEqual({ revision });
  removed.push('Prise');
  return route.fulfill({ status: 204 });
 });
 await page.route(root + '/devices/Pompe', route => {
  returned = true;
  return route.fulfill({ status: 409, json: { message: 'measurements.errors.deviceChanged' } });
 });
 await page.reload();
 await openModule(page, 'ha');
 await expect(page.getByText('Absent de Home Assistant', { exact: true })).toHaveCount(2);
 await expect(page.getByText('Indisponible dans Home Assistant', { exact: true })).toBeVisible();
 await expect(page.getByRole('button', { name: /Retirer Lampe/ })).toHaveCount(0);
 expect(checks).toBe(1);
 const remove = page.getByRole('button', { name: 'Retirer Prise de Canabicultarr' });
 await remove.click();
 const dialog = page.getByRole('dialog');
 await expect(dialog.getByText('5 entités')).toBeVisible();
 await expect(dialog.getByText(/Une plante sera dissociée/)).toBeVisible();
 await dialog.getByRole('button', { name: 'Annuler' }).click();
 await expect(dialog).toHaveCount(0);
 expect(removed).toEqual([]);
 await remove.click();
 await dialog.getByRole('button', { name: 'Retirer l’appareil' }).click();
 await expect(page.getByText('sensor.channel_0')).toHaveCount(0);
 await expect(page.getByText('sensor.channel_1')).toHaveCount(0);
 await expect(remove).toHaveCount(0);
 await page.getByRole('button', { name: 'Retirer Pompe de Canabicultarr' }).click();
 await dialog.getByRole('button', { name: 'Retirer l’appareil' }).click();
 await expect(page.getByText('Absent de Home Assistant', { exact: true })).toHaveCount(0);
 await expect(page.getByText('Indisponible dans Home Assistant', { exact: true })).toBeVisible();
 expect(removed).toEqual(['Prise']);
 expect(checks).toBe(3);
 expect(errors).toEqual([]);
});
