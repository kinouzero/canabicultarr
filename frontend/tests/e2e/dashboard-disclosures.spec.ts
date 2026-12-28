import { revealTabbedControl } from './navigation';
import { dashboardPayload } from './dashboard-payload-fixture';
import { test, expect, type Page } from '../coverage/fixture';
import { registerInsightRoutes, insightMeta } from './insights-fixture';

async function dashboard(page: Page, zoneCount = 60, kind: 'zone' | 'room' | 'site' = 'zone', withReadings = false, controlKind: 'switch' | 'pump' = 'switch', extraChannels = 7, totalTiles = extraChannels + 1) {
 const state = await registerInsightRoutes(page);
 const transport = { previews: [] as string[][], metadataCards: [] as number[], fail: '', failStatus: 503, hold: '', release: () => {}, readingValue: '0' as string | null, readingObservedAt: '2026-11-16T12:00:00Z' as string | null, sourceRevision: null as string | null };
 const plants = Array.from({ length: zoneCount * 10 }, (_, index) => {
  const zone = Math.floor(index / 10); const room = Math.floor(zone / 30);
  return {
   id: `plant-${index}`, name: `Plant ${index}`, canManage: true, canDelete: true,
   strain: { id: 'strain-one', name: 'Fictional strain', classification: 'hybrid', genetics: null },
   phase: 'maturation', phaseStartedAt: null, phaseDueAt: null, day: null, week: null, isOverdue: false, nextAction: null,
   photoUrl: null, measurements: [], summarySensorIds: [],
   watering: { status: 'unavailable', last: null, nextWithProducts: null, flushStartsAt: null, flushDays: 14 },
   location: { type: kind, id: kind === 'site' ? 'site-one' : kind === 'room' ? `room-${room}` : `zone-${zone}`, site: { id: 'site-one', name: 'Fictional site' }, room: kind === 'site' ? null : { id: `room-${room}`, name: `Room ${room}` }, zone: kind === 'zone' ? { id: `zone-${zone}`, name: `Zone ${String(zone).padStart(2, '0')}` } : null },
  };
 });
 await page.route('**/api/v1/sites/*/plant-dashboard?*', async route => {
  const url = new URL(route.request().url()); const keys = url.searchParams.getAll('preview_groups[]');
  if (keys.length) {
   transport.previews.push(keys);
   if (keys.includes(transport.fail)) return route.fulfill({ status: transport.failStatus, json: { error: { code: 'untrustedProviderError' } } });
   if (keys.includes(transport.hold)) await new Promise<void>(resolve => { transport.release = resolve; });
  }
  const matching = url.searchParams.get('status') === 'planned' ? [] : plants;
  const payload = dashboardPayload(matching, url);
  if (url.searchParams.get('metadata_only') === '1') transport.metadataCards.push(payload.data.length);
  if (keys.length) return route.fulfill({ json: { ...payload, meta: { ...insightMeta, total: payload.data.length }, site: { id: 'site-one', name: 'Fictional site' } } });
  return route.fulfill({ json: {
   ...payload, ...(withReadings ? { locationReadingsMeta: { 'zone:zone-0': { total: totalTiles, current_page: 1, per_page: 20 } }, locationReadings: {
    'room:room-0': [{ sensorId: 'sensor-2', sensorName: 'Room temperature', device: { id: 'room-probe', name: 'Room probe' }, measurementType: { name: 'Temperature', nature: 'temperature', decimalPlaces: 1 }, value: '22.5', unit: '°C', observedAt: '2026-11-16T12:00:00Z', isEnabled: true, isStale: false }],
    'zone:zone-0': [{ sensorId: 'sensor-0', sensorName: 'Zone switch', switchControl: { kind: controlKind, canControl: true }, device: { id: 'zone-outlet', name: 'Outlet' }, measurementType: { name: 'Switch', nature: 'binary', decimalPlaces: 0 }, sourceRevision: transport.sourceRevision, value: transport.readingValue, unit: null, observedAt: transport.readingObservedAt, isEnabled: true, isStale: true }, ...Array.from({ length: extraChannels }, (_, index) => ({ sensorId: `zone-extra-${index}`, sensorName: `Zone channel ${index}`, device: { id: index === 0 || extraChannels > 7 ? 'zone-outlet' : 'zone-probe', name: index === 0 || extraChannels > 7 ? 'Outlet' : 'Zone probe' }, measurementType: { name: 'Temperature', nature: 'temperature', decimalPlaces: 1 }, value: '23', unit: '°C', observedAt: '2026-11-16T12:00:00Z', isEnabled: true, isStale: false }))],
   } } : {}), meta: { ...insightMeta, total: matching.length }, site: { id: 'site-one', name: 'Fictional site' },
   summary: { plants: plants.length, planned: 0, due: 0, strains: 1 }, filterOptions: { strains: [{ id: 'strain-one', name: 'Fictional strain' }] },
  } });
 });
 await page.goto('/');
 await expect(page.getByTestId('home-plants')).toHaveText(String(plants.length));
 return { ...state, transport, plants };
}

test('background refresh preserves cards, focus and scroll while updating visible results', async ({ page }) => {
 await page.clock.install();
 const { transport, plants } = await dashboard(page, 2);
 const card = page.getByTestId('plant-card-plant-0');
 await expect(card).toBeVisible();
 const gallery = page.locator('.zone-gallery').first();
 await gallery.focus();
 await gallery.evaluate(element => { element.scrollLeft = 400; });
 await card.evaluate(element => element.setAttribute('data-original', 'true'));
 transport.hold = 'zone:zone-0';
 plants[0]!.name = 'Updated plant';
 await page.clock.fastForward(60_000);
 await expect.poll(() => transport.previews.length).toBe(2);
 await expect(card).toHaveAttribute('data-original', 'true');
 await page.clock.fastForward(60_000);
 expect(transport.previews).toHaveLength(2);
 transport.release();
 await expect(card).toContainText('Updated plant');
 await expect(card).toHaveAttribute('data-original', 'true');
 await expect(gallery).toBeFocused();
 expect(await gallery.evaluate(element => element.scrollLeft)).toBeGreaterThan(0);
 expect(transport.previews).toEqual([['zone:zone-0'], ['zone:zone-0']]);
});

test('a selection started during a background refresh takes priority over the response', async ({ page }) => {
 await page.clock.install();
 const { transport, plants } = await dashboard(page, 2);
 const card = page.getByTestId('plant-card-plant-0');
 const checkbox = card.getByRole('checkbox');
 await expect(card).toBeVisible();
 transport.hold = 'zone:zone-0';
 plants[0]!.name = 'Remote edit';
 await page.clock.fastForward(60_000);
 await expect.poll(() => transport.previews.length).toBe(2);
 await (await revealTabbedControl(checkbox)).check();
 const response = page.waitForResponse(reply => reply.url().includes('preview_groups'));
 transport.release();
 await (await response).finished();
 await page.clock.fastForward(60_000);
 await expect(checkbox).toBeChecked();
 await expect(card).toContainText('Plant 0');
 expect(transport.metadataCards).toHaveLength(2);
});

test('revoked dashboard access clears cards even during a background preview', async ({ page }) => {
 await page.clock.install();
 const { transport } = await dashboard(page, 2);
 const card = page.getByTestId('plant-card-plant-0');
 await expect(card).toBeVisible();
 transport.fail = 'zone:zone-0';
 transport.failStatus = 403;
 await page.clock.fastForward(60_000);
 await expect(card).toHaveCount(0);
});

test('a failed background preview keeps the last cards and retries next minute', async ({ page }) => {
 await page.clock.install();
 const { transport, plants } = await dashboard(page, 2);
 const card = page.getByTestId('plant-card-plant-0');
 await expect(card).toBeVisible();
 plants[0]!.name = 'Recovered plant';
 transport.fail = 'zone:zone-0';
 const failed = page.waitForResponse(response => response.status() === 503);
 await page.clock.fastForward(60_000);
 await (await failed).finished();
 const timestamp = page.locator('.metric-updated');
 await expect(timestamp).toContainText('Échec');
 await expect(card).toContainText('Plant 0');
 transport.fail = '';
 await page.clock.fastForward(60_000);
 await expect(card).toContainText('Recovered plant');
 await expect(timestamp).not.toContainText('Échec');
});

test('back to top appears after scrolling and returns focus to the main content', async ({ page }) => {
 await page.setViewportSize({ width: 390, height: 844 });
 await page.emulateMedia({ reducedMotion: 'reduce' });
 const { errors } = await dashboard(page, 20);
 const button = page.getByRole('button', { name: 'Retour en haut', exact: true });
 await expect(button).toHaveCount(0);
 await page.evaluate(() => window.scrollTo(0, 650));
 await expect(button).toBeInViewport();
 await button.focus();
 await page.keyboard.press('Enter');
 await expect.poll(() => page.evaluate(() => window.scrollY)).toBe(0);
 await expect(button).toHaveCount(0);
 await expect(page.locator('#main-content')).toBeFocused();

 await page.setViewportSize({ width: 1280, height: 900 });
 await page.emulateMedia({ reducedMotion: 'no-preference' });
 await page.evaluate(() => window.scrollTo(0, 650));
 await expect(button).toBeInViewport();
 await button.click();
 await expect.poll(() => page.evaluate(() => window.scrollY)).toBe(0);
 expect(errors).toEqual([]);
});

test('large dashboard mounts only expanded galleries and preserves selection and remembered sections', async ({ page }) => {
 const { errors, preferences } = await dashboard(page);
 await expect(page.locator('.photo-plant')).toHaveCount(10);
 const rooms = page.locator('.home-room');
 const zones = rooms.nth(0).locator('.home-zone');
 await expect(zones.nth(0).getByRole('button', { name: /^Tout voir/ })).toHaveCount(0);
 await (await revealTabbedControl(page.getByTestId('plant-card-plant-0').getByRole('checkbox'))).check();
 await zones.nth(0).locator('summary').click();
 await expect(page.locator('.photo-plant')).toHaveCount(0);
 await expect(page.getByRole('region', { name: 'Actions groupées' })).toHaveCount(0);
 await zones.nth(0).locator('summary').click();
 await expect(page.getByTestId('plant-card-plant-0').getByRole('checkbox')).toBeChecked();
 await zones.nth(1).locator('summary').click();
 await expect(page.locator('.photo-plant')).toHaveCount(20);
 await rooms.nth(0).locator(':scope > summary').click();
 await expect(page.locator('.photo-plant')).toHaveCount(0);
 await rooms.nth(1).locator(':scope > summary').click();
 await expect(page.locator('.photo-plant')).toHaveCount(10);
 await expect(page.getByTestId('plant-card-plant-300')).toBeVisible();
 await expect(page.getByRole('region', { name: 'Actions groupées' })).toHaveCount(0);
 await page.getByRole('button', { name: 'Tout sélectionner sur cette vue' }).click();
 await expect(page.getByRole('region', { name: 'Actions groupées' })).toContainText('10 plantes');
 await rooms.nth(0).locator(':scope > summary').click();
 await expect(page.getByTestId('plant-card-plant-0').getByRole('checkbox')).not.toBeChecked();
 await rooms.nth(0).locator(':scope > summary').click();
 await expect(page.locator('.photo-plant')).toHaveCount(10);
 await expect.poll(() => preferences.values()['disclosures:dashboard:site-one:room:room-0']).toBe(false);
 await page.reload();
 await expect(page.getByTestId('plant-card-plant-300')).toBeVisible();
 await expect(page.locator('.photo-plant')).toHaveCount(10);
 expect(errors).toEqual([]);
});

for (const kind of ['room', 'site'] as const) {
 test(`direct ${kind} galleries follow the parent disclosure and preserve selection`, async ({ page }) => {
  const { errors } = await dashboard(page, 2, kind);
  await expect(page.locator('.photo-plant')).toHaveCount(10);
  const selected = page.getByTestId('plant-card-plant-0').getByRole('checkbox');
  await (await revealTabbedControl(selected)).check();
  const heading = page.locator('.home-room > summary');
  await heading.click();
  await expect(page.locator('.photo-plant')).toHaveCount(0);
  await heading.click();
  await expect(selected).toBeChecked();
  await expect(page.locator('.photo-plant')).toHaveCount(10);
  await page.setViewportSize({ width: 390, height: 844 });
  const gallery = page.locator('.zone-gallery');
  const more = gallery.getByRole('button', { name: /^Tout voir \(20\)/ });
  await expect(gallery.locator(':scope > :last-child')).toHaveText('Tout voir (20)');
  await more.click();
  await expect(page).toHaveURL(url => url.pathname === '/plants'
   && url.searchParams.get('locationType') === kind
   && url.searchParams.get('location') === (kind === 'room' ? 'room-0' : 'site-one'));
  expect(errors).toEqual([]);
 });
}

test('closed groups send no cards until opened and failed previews can be retried', async ({ page }) => {
 const { errors, transport } = await dashboard(page);
 await expect(page.locator('.photo-plant')).toHaveCount(10);
 expect(transport.metadataCards).toEqual([0]);
 expect(transport.previews).toEqual([['zone:zone-0']]);
 await expect(page.getByTestId('home-plants')).toHaveText('600');
 const zone = page.locator('.home-room').first().locator('.home-zone').nth(1);
 transport.fail = 'zone:zone-1';
 await zone.locator('summary').click();
 await expect(zone.getByRole('alert')).toBeVisible();
 await expect(page.getByTestId('plant-card-plant-0')).toBeVisible();
 transport.fail = '';
 await zone.getByRole('button', { name: 'Réessayer', exact: true }).click();
 await expect(page.getByTestId('plant-card-plant-10')).toBeVisible();
 expect(transport.previews).toEqual([['zone:zone-0'], ['zone:zone-1'], ['zone:zone-1']]);
 expect(errors).toEqual([]);
});

test('an obsolete preview cannot repopulate the dashboard after a filter change', async ({ page }) => {
 const { errors, transport } = await dashboard(page);
 await expect(page.locator('.photo-plant')).toHaveCount(10);
 transport.hold = 'zone:zone-1';
 await page.locator('.home-room').first().locator('.home-zone').nth(1).locator('summary').click();
 await expect.poll(() => transport.previews.some(keys => keys.includes('zone:zone-1'))).toBe(true);
 await page.getByRole('button', { name: 'Afficher les plantes à semer', exact: true }).click();
 await expect(page.locator('.home-room')).toHaveCount(0);
 transport.release();
 await expect(page.locator('.photo-plant')).toHaveCount(0);
 expect(errors).toEqual([]);
});


test('room and zone tiles precede galleries, retain binary zero and open sensor history', async ({ page }) => {
 const { errors } = await dashboard(page, 2, 'zone', true);
 const room = page.locator('.home-room').first();
 const roomTiles = room.locator(':scope > .location-readings');
 const zone = room.locator('.home-zone').first();
 const zoneTiles = zone.locator(':scope > .location-readings');
 await expect(roomTiles).toContainText('Room temperature');
 await expect(roomTiles).toContainText(/22[,.]5/);
 await expect(zoneTiles).toContainText('Zone switch');
 await expect(zoneTiles.locator('.reading-value').first()).toHaveText(/Off|Éteint/);
 await expect(zone.locator('.zone-gallery .photo-plant').first()).toBeVisible();
 for (const width of [1280, 390]) {
  await page.setViewportSize({ width, height: 900 });
  for (const [location, tiles] of [[room, roomTiles], [zone, zoneTiles]]) {
   const heading = await location.locator(':scope > summary').boundingBox();
   const settings = await tiles.getByRole('button', { name: 'Choisir les tuiles', exact: true }).boundingBox();
   const channels = await tiles.locator('summary').boundingBox();
   expect(heading).not.toBeNull();
   expect(settings).not.toBeNull();
   expect(channels).not.toBeNull();
   expect(settings!.x).toBeCloseTo(heading!.x);
   expect(channels!.x).toBeGreaterThan(settings!.x + settings!.width);
   expect(channels!.x + channels!.width).toBeCloseTo(heading!.x + heading!.width);
   expect(settings!.y).toBeCloseTo(channels!.y);
   expect(settings!.height).toBeCloseTo(channels!.height);
  }
  const gaps = await zone.evaluate(node => {
   const rect = (selector: string) => node.querySelector(selector)!.getBoundingClientRect();
   const heading = rect('.zone-heading');
   const channels = rect('.location-readings-summary');
   const tile = rect('.location-readings .plant-reading');
   const card = rect('.zone-gallery .photo-plant');
   const margin = parseFloat(getComputedStyle(node.querySelector('.location-readings')!).marginBlockStart);
   return {
    margin,
    values: [channels.top - heading.bottom, tile.top - channels.bottom, card.top - tile.bottom,
     node.nextElementSibling!.getBoundingClientRect().top - card.bottom],
   };
  });
  expect(gaps.margin).toBeGreaterThan(0);
  for (const gap of gaps.values) expect(gap).toBeCloseTo(gaps.margin, 0);
 }
 expect(await zoneTiles.evaluate(node => Boolean(node.compareDocumentPosition(node.parentElement!.querySelector('.zone-gallery')!) & Node.DOCUMENT_POSITION_FOLLOWING))).toBe(true);
 await zone.locator(':scope > summary').click();
 await expect(zoneTiles).toHaveCount(0);
 await zone.locator(':scope > summary').click();
 await expect(zoneTiles).toContainText(/Off|Éteint/);
 await page.setViewportSize({ width: 390, height: 844 });
 await expect(roomTiles).toBeVisible();
 await expect(page.getByRole('dialog')).toHaveCount(0);
 await roomTiles.getByRole('button', { name: 'Historique · Room temperature', exact: true }).click();
 await expect(page.getByRole('dialog')).toBeVisible();
 expect(errors).toEqual([]);
});


test('location channels collapse independently from the plant gallery and remember their state', async ({ page }) => {
 const { errors, preferences } = await dashboard(page, 2, 'zone', true);
 const room = page.locator('.home-room').first();
 const roomTiles = room.locator(':scope > .location-readings');
 const zone = room.locator('.home-zone').first();
 const zoneTiles = zone.locator(':scope > .location-readings');
 const summary = zoneTiles.locator('summary');
 const firstTile = zoneTiles.locator('.plant-reading').first();
 const gallery = zone.locator('.zone-gallery');

 await expect(firstTile).toBeVisible();
 await summary.focus();
 await page.keyboard.press('Enter');
 await expect(firstTile).toBeHidden();
 await expect(roomTiles.locator('.plant-reading').first()).toBeVisible();
 await expect(gallery).toBeVisible();
 await expect.poll(() => preferences.values()['disclosures:dashboard-channels:dashboard:zone:zone-0']).toBe(false);

 await page.reload();
 await expect(summary).toBeVisible();
 await expect(firstTile).toBeHidden();
 await expect(gallery).toBeVisible();
 const settings = zoneTiles.getByRole('button', { name: 'Choisir les tuiles', exact: true });
 await settings.focus();
 await page.keyboard.press('Enter');
 const dialog = page.getByRole('dialog', { name: 'Choisir les tuiles', exact: true });
 await expect(dialog).toBeVisible();
 await expect(firstTile).toBeHidden();
 await dialog.getByRole('button', { name: 'Fermer', exact: true }).click();
 await expect(dialog).toHaveCount(0);
 await expect(settings).toBeFocused();
 await summary.click();
 await expect(firstTile).toBeVisible();
 await expect(zoneTiles.getByRole('button', { name: 'Choisir les tuiles' })).toBeVisible();

 await page.setViewportSize({ width: 390, height: 844 });
 await page.getByRole('button', { name: 'Replier tous les canaux' }).click();
 await expect(page.getByRole('button', { name: 'Déplier tous les canaux' })).toHaveAttribute('aria-expanded', 'false');
 await expect(summary).toBeVisible();
 await expect(firstTile).toBeHidden();
 await expect(roomTiles.locator('.plant-reading').first()).toBeHidden();
 await expect(gallery).toBeVisible();
 await expect.poll(() => preferences.values()['disclosures:dashboard-channels:default']).toBe(false);

 await page.reload();
 await expect(firstTile).toBeHidden();
 await expect(roomTiles.locator('.plant-reading').first()).toBeHidden();
 await summary.click();
 await expect(firstTile).toBeVisible();
 await expect(roomTiles.locator('.plant-reading').first()).toBeHidden();
 await page.getByRole('button', { name: 'Déplier tous les canaux' }).click();
 await expect(page.getByRole('button', { name: 'Replier tous les canaux' })).toHaveAttribute('aria-expanded', 'true');
 await expect(firstTile).toBeVisible();
 await expect(roomTiles.locator('.plant-reading').first()).toBeVisible();
 expect(errors).toEqual([]);
});

async function selectOnlyZoneSwitch(page: Page) {
 const dialog = page.getByRole('dialog');
 await dialog.locator('.n-base-clear').click();
 await dialog.locator('.n-base-selection').click();
 await page.getByRole('option', { name: 'Outlet · Zone switch', exact: true }).click();
 await page.keyboard.press('Escape');
}

test('location tile choices persist independently, allow hiding all and keep the gallery horizontally scrollable', async ({ page }) => {
 const { preferences, errors } = await dashboard(page, 2, 'zone', true);
 const room = page.locator('.home-room').first();
 const roomTiles = room.locator(':scope > .location-readings');
 const zoneTiles = room.locator('.home-zone').first().locator(':scope > .location-readings');
 await expect(zoneTiles.locator('.plant-reading')).toHaveCount(8);
 await page.setViewportSize({ width: 390, height: 844 });
 const rail = zoneTiles.locator('.readings-grid');
 expect(await rail.evaluate(node => node.scrollWidth > node.clientWidth)).toBe(true);
 await rail.evaluate(node => { node.scrollLeft = node.scrollWidth; });
 expect(await rail.evaluate(node => node.scrollLeft)).toBeGreaterThan(0);
 await page.setViewportSize({ width: 1280, height: 900 });
 await zoneTiles.getByRole('button', { name: 'Choisir les tuiles', exact: true }).click();
 const dialog = page.getByRole('dialog');
 await expect(dialog).toBeVisible();
 await dialog.locator('.n-base-clear').click();
 await expect(zoneTiles.locator('.plant-reading')).toHaveCount(0);
 await expect(roomTiles.locator('.plant-reading')).toHaveCount(1);
 await dialog.getByRole('button', { name: 'Fermer', exact: true }).click();
 await expect.poll(() => Object.values(preferences.values()).filter(value => value === false).length).toBeGreaterThanOrEqual(8);
 await page.reload();
 await expect(zoneTiles.locator('.plant-reading')).toHaveCount(0);
 await expect(zoneTiles.getByRole('button', { name: 'Choisir les tuiles', exact: true })).toBeVisible();
 await zoneTiles.getByRole('button', { name: 'Choisir les tuiles', exact: true }).click();
 await dialog.getByRole('button', { name: 'Tout afficher', exact: true }).click();
 await expect(zoneTiles.locator('.plant-reading')).toHaveCount(8);
 await expect.poll(() => preferences.values()['culture:dashboard-tiles:dashboard:zone:zone-0:sensor-0']).toBe(true);
 await dialog.getByRole('button', { name: 'Fermer', exact: true }).click();
 await zoneTiles.getByRole('button', { name: 'Choisir les tuiles', exact: true }).click();
 await dialog.locator('.n-base-selection').click();
 await page.getByRole('option', { name: 'Outlet · Zone switch', exact: true }).click();
 await expect(zoneTiles.locator('.plant-reading')).toHaveCount(7);
 await expect.poll(() => preferences.values()['culture:dashboard-tiles:dashboard:zone:zone-0:sensor-0']).toBe(false);
 await page.keyboard.press('Escape');
 await page.keyboard.press('Escape');
 await page.reload();
 await expect(zoneTiles.locator('.plant-reading')).toHaveCount(7);
 await expect(roomTiles.locator('.plant-reading')).toHaveCount(1);
 await page.setViewportSize({ width: 390, height: 844 });
 await zoneTiles.getByRole('button', { name: 'Choisir les tuiles', exact: true }).click();
 await selectOnlyZoneSwitch(page);
 await expect(zoneTiles.locator('.plant-reading')).toHaveCount(1);
 await dialog.getByRole('button', { name: 'Fermer', exact: true }).click();
 expect(errors).toEqual([]);
});


test('switch tiles request the displayed target state without opening statistics or replaying an uncertain command', async ({ page }) => {
 const { requests, errors } = await dashboard(page, 2, 'zone', true);
 let state = true; let hold = true; let fail = false; let release = () => {};
 const commands: { is_on: boolean; request_id: string }[] = [];
 await page.route('**/api/v1/assets/zone-outlet/live-readings?*', route => route.fulfill({ status: 503, json: { error: { code: 'measurements.errors.unavailable' } } }));
 await page.route('**/api/v1/sensors/sensor-0/switch', async route => {
  if (route.request().method() === 'POST') {
   const command = route.request().postDataJSON(); commands.push(command);
   if (hold) await new Promise<void>(resolve => { release = resolve; });
   if (fail) return route.fulfill({ status: 502, json: { error: { code: 'assets.power.uncertain' } } });
   state = command.is_on;
   return route.fulfill({ json: { data: { status: 'confirmed', isOn: state } } });
  }
  return route.fulfill({ json: { data: { isOn: state } } });
 });
 const tile = page.locator('.home-zone').first().getByRole('group', { name: 'Zone switch', exact: true });
 const action = tile.getByRole('button');
 await tile.getByText('Zone switch', { exact: true }).click();
 await tile.getByText('Éteint', { exact: true }).click();
 expect(commands).toHaveLength(0);
 await expect(action).toHaveAccessibleName('Allumer · Zone switch');
 await action.focus();
 await action.press('Enter');
 await expect(action).toBeDisabled();
 await action.evaluate((node: HTMLButtonElement) => node.click());
 await expect.poll(() => commands.length).toBe(1);
 expect(commands[0]!.is_on).toBe(true); // The displayed state was off, even though the device was already on.
 release(); hold = false;
 await expect(tile.getByRole('status')).toHaveText('Allumé');
 await expect(action).toHaveAccessibleName('Éteindre · Zone switch');
 await expect(action).toBeFocused();
 await expect(action).toBeEnabled();
 await action.click();
 await expect(tile.getByRole('status')).toHaveText('Éteint');
 expect(commands[1]!.is_on).toBe(false);
 await expect(action).toBeEnabled();
 fail = true;
 await action.click();
 await expect(action).toBeEnabled();
 await expect(tile.getByRole('status')).toHaveText('Éteint');
 await action.click(); await expect(action).toBeEnabled();
 expect(commands.slice(2).map(command => command.is_on)).toEqual([true, true]);
 expect(commands[2]!.request_id).not.toBe(commands[3]!.request_id);
 await expect(page.getByRole('dialog')).toHaveCount(0);
 expect(requests.filter(url => url.pathname.endsWith('/reports/sensors/sensor-0'))).toHaveLength(0);
 expect(errors).toEqual([]);
});


test('an automatic pump can restart without watering and be stopped manually', async ({ page }) => {
 const { requests, errors } = await dashboard(page, 2, 'zone', true, 'pump');
 let activation: { id: string; plantId: string; occurredAt: string; mode: string; stopDueAt: null; stoppedAt: string | null; stopStatus: string | null } | null = null;
 const commands: { request_id: string; plant_id: string }[] = [];
 await page.route('**/api/v1/assets/zone-outlet/pump-context**', route => route.fulfill({ json: { data: { plantsMeta: { current_page: 1, last_page: 1, total: 1, per_page: 50 }, mode: 'auto', seconds: null, running: null, stoppable: activation && !activation.stoppedAt ? activation : null, plants: [{ id: 'plant-0', name: 'Plant 0', activation }] } } }));
 await page.route('**/api/v1/assets/zone-outlet/activate', route => {
  const command = route.request().postDataJSON(); commands.push(command);
  activation = { id: command.request_id, plantId: command.plant_id, occurredAt: new Date().toISOString(), mode: 'auto', stopDueAt: null, stoppedAt: null, stopStatus: null };
  return route.fulfill({ json: { data: activation } });
 });
 const liveQueries: string[][] = [];
 await page.route('**/api/v1/assets/zone-outlet/live-readings?*', route => {
  liveQueries.push(new URL(route.request().url()).searchParams.getAll('sensor_ids[]'));
  const on = liveQueries.length > 1 && !!activation && !activation.stoppedAt;
  return route.fulfill({ json: { data: [
   { sensorId: 'sensor-0', value: on ? '1' : '0', unit: null, observedAt: new Date().toISOString(), quality: 'good', isStale: false },
   { sensorId: 'zone-extra-0', value: on ? '25' : '20', unit: '°C', observedAt: new Date().toISOString(), quality: 'good', isStale: false },
  ] } });
 });
 let stops = 0;
 await page.route('**/api/v1/assets/zone-outlet/pump-activations/*/stop', route => {
  stops++;
  activation = { ...activation!, stoppedAt: new Date().toISOString(), stopStatus: 'confirmed' };
  return route.fulfill({ json: { data: activation } });
 });
 const tile = page.locator('.home-zone').first().locator('.plant-reading').first();
 await tile.locator('.reading-value').click();
 const dialog = page.getByRole('dialog');
 await expect(dialog).toHaveCount(0);
 await tile.getByRole('button', { name: /^Commander/ }).click();
 await dialog.getByRole('button', { name: 'Démarrer', exact: true }).click();
 await expect(tile.locator('.reading-value')).toHaveText('Allumé');
 await expect(tile.locator('..').locator('.plant-reading').nth(1).locator('.reading-value')).toContainText('25');
 await expect(dialog.getByRole('button', { name: 'Déclarer l’arrosage', exact: true })).toBeVisible();
 await expect(dialog.getByRole('button', { name: 'Démarrer', exact: true })).toBeEnabled();
 await dialog.getByRole('button', { name: 'Fermer', exact: true }).last().click();
 await expect(dialog).toHaveCount(0);
 await tile.getByRole('button').click();
 await dialog.getByRole('button', { name: 'Démarrer', exact: true }).click();
 await expect.poll(() => commands.length).toBe(2);
 expect(commands[0]!.request_id).not.toBe(commands[1]!.request_id);
 await expect(dialog.getByRole('button', { name: 'Déclarer l’arrosage', exact: true })).toBeVisible();
 await dialog.getByRole('button', { name: 'Arrêter', exact: true }).click();
 await expect(dialog.getByRole('button', { name: 'Arrêter', exact: true })).toHaveCount(0);
 await expect(tile.locator('.reading-value')).toHaveText('Éteint');
 await expect(tile.locator('..').locator('.plant-reading').nth(1).locator('.reading-value')).toContainText('20');
 expect(liveQueries.length).toBeGreaterThanOrEqual(2);
 expect(liveQueries.every(ids => ids.length === 2 && ids.includes('sensor-0') && ids.includes('zone-extra-0'))).toBe(true);
 expect(stops).toBe(1);
 expect(commands).toHaveLength(2);
 expect(requests.filter(url => url.pathname.endsWith('/sensors/sensor-0/switch') || url.pathname.endsWith('/waterings'))).toHaveLength(0);
 expect(errors).toEqual([]);
});

test('dashboard tile order persists per location and survives visibility changes on mobile', async ({ page }) => {
 const { preferences, requests, errors } = await dashboard(page, 2, 'zone', true);
 const room = page.locator('.home-room').first().locator(':scope > .location-readings');
 const zone = page.locator('.home-zone').first().locator(':scope > .location-readings');
 const names = zone.locator('.reading-name');
 await zone.getByRole('button', { name: 'Choisir les tuiles', exact: true }).click();
 const dialog = page.getByRole('dialog');
 await expect(dialog.getByRole('button', { name: 'Monter Zone switch', exact: true })).toBeDisabled();
 await dialog.getByRole('button', { name: 'Descendre Zone switch', exact: true }).click();
 await expect(names.first()).toHaveText('Zone channel 0');
 await expect(names.nth(1)).toHaveText('Zone switch');
 await expect.poll(() => preferences.values()['culture:dashboard-tile-order:dashboard:zone:zone-0:sensor-0']).toBe(1);
 await dialog.getByRole('button', { name: 'Fermer', exact: true }).click();
 await page.reload();
 await expect(names.first()).toHaveText('Zone channel 0');
 await expect(room.locator('.reading-name').first()).toHaveText('Room temperature');
 await page.setViewportSize({ width: 390, height: 844 });
 await zone.getByRole('button', { name: 'Choisir les tuiles', exact: true }).click();
 await selectOnlyZoneSwitch(page);
 await expect(names).toHaveCount(1);
 await expect(dialog.getByRole('button', { name: 'Descendre Zone switch', exact: true })).toBeDisabled();
 await dialog.getByRole('button', { name: 'Tout afficher', exact: true }).click();
 await expect(names.first()).toHaveText('Zone channel 0');
 await dialog.getByRole('button', { name: 'Monter Zone switch', exact: true }).focus();
 await page.keyboard.press('Enter');
 await expect(names.first()).toHaveText('Zone switch');
 await dialog.getByRole('button', { name: 'Fermer', exact: true }).click();
 await page.reload();
 await expect(names.first()).toHaveText('Zone switch');
 expect(requests.filter(url => url.pathname.endsWith('/switch'))).toHaveLength(0);
 expect(errors).toEqual([]);
});


test('unavailable live tiles recover in place and reject replies from a replaced source', async ({ page }) => {
 const { errors, transport } = await dashboard(page, 2, 'zone', true);
 const refresh = page.getByRole('button', { name: 'Actualiser les plantes', exact: true });
 async function reload() {
  await Promise.all([page.waitForResponse(response => new URL(response.url()).pathname.endsWith('/plant-dashboard') && new URL(response.url()).searchParams.get('metadata_only') === '1'), refresh.click()]);
  await expect(refresh).toBeEnabled();
 }
 transport.sourceRevision = 'source-a';
 await reload();
 const tile = page.locator('.home-zone').first().locator('.plant-reading').first();
 let on = false; let revision = 'source-a'; let unavailable = true; let held = false;
 let release = () => {}; let reads = 0;
 await page.route('**/api/v1/sensors/sensor-0/switch', route => {
  if (route.request().method() === 'POST') {
   on = route.request().postDataJSON().is_on;
   if (unavailable) return route.fulfill({ status: 502, json: { error: { code: 'assets.power.uncertain' } } });
   return route.fulfill({ json: { data: { status: 'confirmed', isOn: on } } });
  }
  return route.fulfill({ json: { data: { isOn: on } } });
 });
 await page.route('**/api/v1/assets/zone-outlet/live-readings?*', async route => {
  reads++;
  const row = { sensorId: 'sensor-0', sourceRevision: revision, value: unavailable ? null : on ? '1' : '0', unit: null, observedAt: unavailable ? null : '2026-11-17T13:00:00Z', quality: unavailable ? 'invalid' : 'good', isStale: unavailable };
  if (held) { row.value = '1'; await new Promise<void>(resolve => { release = resolve; }); }
  return route.fulfill({ json: { data: [row] } });
 });
 await tile.getByRole('button').click();
 await expect(tile.locator('.reading-value')).toHaveText('État actuel indisponible');
 // Keep a DOM reference to prove recovery does not depend on remounting the tile.
 const original = await tile.elementHandle();
 unavailable = false;
 transport.readingValue = '1'; transport.readingObservedAt = '2026-11-17T12:00:00Z';
 await reload();
 await expect(tile.locator('.reading-value')).toHaveText('Allumé');
 expect(await original!.evaluate(node => node.isConnected)).toBe(true);
 unavailable = false; held = true;
 const before = reads;
 await tile.getByRole('button').click();
 await expect.poll(() => reads).toBeGreaterThan(before);
 transport.sourceRevision = 'source-b'; revision = 'source-b';
 transport.readingValue = '0'; transport.readingObservedAt = '2026-11-17T12:10:00Z';
 await reload();
 await expect(tile.locator('.reading-value')).toHaveText('Éteint');
 held = false; release();
 // A later reconciliation must not let the old source's held on-state overwrite the new source.
 await expect.poll(() => reads).toBeGreaterThan(before + 1);
 await expect(tile.locator('.reading-value')).toHaveText('Éteint');
 expect(errors).toEqual([]);
});


test('a failed live batch preserves successful sibling channel updates', async ({ page }) => {
 const { errors } = await dashboard(page, 2, 'zone', true, 'switch', 12);
 let on = false;
 await page.route('**/api/v1/sensors/sensor-0/switch', route => {
  if (route.request().method() === 'POST') { on = route.request().postDataJSON().is_on; return route.fulfill({ json: { data: { status: 'confirmed', isOn: on } } }); }
  return route.fulfill({ json: { data: { isOn: on } } });
 });
 let successes = 0; let failures = 0;
 await page.route('**/api/v1/assets/zone-outlet/live-readings?*', route => {
  const ids = new URL(route.request().url()).searchParams.getAll('sensor_ids[]');
  expect(ids.length).toBeLessThanOrEqual(10);
  if (ids.includes('zone-extra-11')) { failures++; return route.fulfill({ status: 503, json: { error: { code: 'measurements.errors.providerUnavailable' } } }); }
  successes++;
  return route.fulfill({ json: { data: ids.map(sensorId => ({ sensorId, sourceRevision: null, value: sensorId === 'sensor-0' ? '1' : '29', unit: sensorId === 'sensor-0' ? null : '°C', observedAt: '2026-11-17T13:00:00Z', quality: 'good', isStale: false })) } });
 });
 const tiles = page.locator('.home-zone').first().locator('.plant-reading');
 await tiles.first().getByRole('button').click();
 await expect.poll(() => failures).toBeGreaterThan(0);
 await expect(tiles.nth(1).locator('.reading-value')).toContainText('29');
 await expect(tiles.nth(12).locator('.reading-value')).toContainText('23');
 expect(successes).toBeGreaterThan(0);
 expect(errors).toEqual([]);
});


test('dashboard loads additional location tiles explicitly without resetting hidden choices', async ({ page }) => {
 const { errors, preferences } = await dashboard(page, 2, 'zone', true, 'switch', 19, 26);
 let pages = 0;
 await page.route('**/api/v1/sites/site-one/dashboard-tiles?*', route => {
  pages++;
  expect(new URL(route.request().url()).searchParams.get('page')).toBe('2');
  return route.fulfill({ json: { data: Array.from({ length: 6 }, (_, index) => ({ sensorId: `additional-${index}`, sensorName: `Additional ${index}`, device: { id: 'extra-device', name: 'Extra device' }, measurementType: { name: 'Temperature', nature: 'temperature', decimalPlaces: 1 }, value: '26', unit: '°C', observedAt: '2026-11-16T12:00:00Z', isEnabled: true, isStale: false })), meta: { current_page: 2, per_page: 20, total: 26 } } });
 });
 const zone = page.locator('.home-zone').first().locator(':scope > .location-readings');
 await expect(zone.locator('.reading-name')).toHaveCount(20);
 await page.setViewportSize({ width: 390, height: 844 });
 await zone.getByRole('button', { name: 'Choisir les tuiles', exact: true }).click();
 await selectOnlyZoneSwitch(page);
 await page.getByRole('dialog').getByRole('button', { name: 'Fermer', exact: true }).click();
 await expect(zone.locator('.reading-name')).toHaveCount(1);
 await zone.getByRole('button', { name: 'Afficher plus', exact: true }).click();
 await expect(zone.locator('.reading-name')).toHaveCount(7);
 expect(pages).toBe(1);
 expect(preferences.values()['culture:dashboard-tiles:dashboard:zone:zone-0:zone-extra-0']).toBe(false);
 expect(errors).toEqual([]);
});

test('dashboard layout persists, suppresses hidden galleries and resets on mobile', async ({ page }) => {
 await page.setViewportSize({ width: 375, height: 812 });
 const { errors, transport, preferences } = await dashboard(page, 2, 'zone', true);
 const customize = page.getByRole('button', { name: 'Personnaliser le tableau de bord' });
 const dialog = page.getByRole('dialog', { name: 'Personnaliser le tableau de bord' });
 const toggle = (name: string) => dialog.getByRole('switch', { name });
 const card = page.getByTestId('plant-card-plant-0');
 await expect(card.locator('.plant-image')).toBeVisible();
 await customize.click();
 await dialog.getByRole('button', { name: 'Monter Filtres et tri' }).click();
 await toggle('Mode compact sans photos').click();
 await toggle('Canaux des lieux').click();
 await toggle('Pièces et zones').click();
 await toggle('Compteurs').click();
 await expect(toggle('Filtres et tri')).toBeDisabled();
 await expect.poll(() => preferences.values()['layout:dashboard:hidden']).toHaveLength(2);
 const previews = transport.previews.length;
 await page.reload();
 await expect(page.locator('#dashboard-sort')).toBeEnabled();
 await expect(page.locator('.dashboard-results')).toHaveCount(0);
 expect(transport.previews).toHaveLength(previews);
 await customize.click();
 await toggle('Pièces et zones').click();
 await toggle('Compteurs').click();
 await dialog.getByRole('button', { name: 'Fermer', exact: true }).click();
 await expect(page.locator('.dashboard-tools + .home-metrics')).toBeVisible();
 await expect(card).toBeVisible();
 await expect(card.locator('.plant-image')).toHaveCount(0);
 await expect(page.locator('.location-readings')).toHaveCount(0);
 await card.getByRole('checkbox').check();
 await expect(card.getByRole('checkbox')).toBeChecked();
 await customize.click();
 await dialog.getByRole('button', { name: 'Rétablir les réglages par défaut' }).click();
 await page.keyboard.press('Escape');
 await expect(page.locator('.home-metrics + .dashboard-tools')).toBeVisible();
 await expect(card.locator('.plant-image')).toBeVisible();
 await expect(page.locator('.location-readings').first()).toBeVisible();
 expect(errors).toEqual([]);
});

test('dashboard remembers filters per account without overriding a shared search or saving it as a new default', async ({ page }) => {
 const { errors, preferences } = await dashboard(page, 2);
 const phase = page.locator('#dashboard-phase');
 const strain = page.locator('#dashboard-strain');
 const sort = page.locator('#dashboard-sort');
 await (await revealTabbedControl(phase)).selectOption('growth');
 await (await revealTabbedControl(strain)).selectOption('strain-one');
 await (await revealTabbedControl(sort)).selectOption('due_desc');
 await page.getByRole('button', { name: 'Afficher les plantes avec des actions attendues' }).click();
 await expect.poll(() => preferences.values()['layout:dashboard:due']).toBe(true);
 await expect(page).toHaveURL(/due=true/);
 await page.goBack();
 await expect(page.getByRole('button', { name: 'Afficher les plantes avec des actions attendues' })).toHaveAttribute('aria-pressed', 'false');
 await page.goto('/?site=site-one&status=planned&sort=name_desc');
 await expect(phase).toBeDisabled();
 await expect(strain).toHaveValue('');
 await expect(sort).toHaveValue('name_desc');
 await page.goto('/');
 await expect(phase).toHaveValue('growth');
 await expect(strain).toHaveValue('strain-one');
 await expect(sort).toHaveValue('due_desc');
 await expect(page.getByRole('button', { name: 'Afficher les plantes avec des actions attendues' })).toHaveAttribute('aria-pressed', 'true');
 preferences.account = 'another-reader';
 await page.reload();
 await expect(phase).toHaveValue('');
 await expect(sort).toHaveValue('name_asc');
 preferences.account = 'insight-reader';
 await page.reload();
 await expect(phase).toHaveValue('growth');
 await page.getByRole('button', { name: 'Réinitialiser', exact: true }).click();
 await expect.poll(() => preferences.values()['layout:dashboard:phase']).toBe('');
 await page.goto('/');
 await expect(phase).toHaveValue('');
 await expect(sort).toHaveValue('name_asc');
 expect(errors).toEqual([]);
});

test('named dashboard views save, restore and delete filter sets without changing the plants', async ({ page }) => {
 await page.setViewportSize({ width: 375, height: 812 });
 const { errors, preferences } = await dashboard(page, 2);
 const phase = page.locator('#dashboard-phase');
 const sort = page.locator('#dashboard-sort');
 await (await revealTabbedControl(phase)).selectOption('growth');
 await (await revealTabbedControl(sort)).selectOption('due_desc');
 const trigger = page.getByRole('button', { name: 'Vues enregistrées' });
 const dialog = page.getByRole('dialog', { name: 'Vues enregistrées' });
 await trigger.click();
 const name = dialog.getByRole('textbox', { name: 'Enregistrer ces filtres' });
 await name.fill('Matin');
 await dialog.getByRole('button', { name: 'Ajouter' }).click();
 await name.fill('matin');
 await expect(dialog.getByRole('button', { name: 'Ajouter' })).toBeDisabled();
 await page.keyboard.press('Escape');
 await page.getByRole('button', { name: 'Réinitialiser', exact: true }).click();
 await expect(phase).toHaveValue('');
 await expect.poll(() => preferences.values()['layout:dashboard:phase']).toBe('');
 await page.goto('/');
 await trigger.click();
 const view = dialog.getByRole('button', { name: /^Matin/ });
 await view.click();
 await expect(phase).toHaveValue('growth');
 await expect(sort).toHaveValue('due_desc');
 await trigger.click();
 await dialog.getByRole('button', { name: 'Supprimer la vue Matin' }).click();
 await dialog.getByRole('button', { name: 'Supprimer', exact: true }).click();
 await expect(view).toHaveCount(0);
 await expect.poll(() => preferences.values()['layout:dashboard:site-one:views']).toEqual([]);
 expect(errors).toEqual([]);
});

test('the mobile dashboard previews QR labels for the selected plants only', async ({ page }) => {
 await page.setViewportSize({ width: 375, height: 812 });
 const { errors } = await dashboard(page, 2);
 for (const index of [0, 3]) await (await revealTabbedControl(page.getByTestId('plant-card-plant-' + index).getByRole('checkbox'))).check();
 await page.getByRole('button', { name: 'Planche d’étiquettes QR' }).click();
 const dialog = page.getByRole('dialog', { name: 'Planche d’étiquettes QR' });
 await expect(dialog.locator('.sheet-label strong')).toHaveText(['Plant 0', 'Plant 3']);
 await expect(dialog.getByRole('button', { name: 'Imprimer' })).toBeInViewport();
 expect(await dialog.evaluate(element => element.scrollWidth <= element.clientWidth + 1)).toBe(true);
 expect(errors).toEqual([]);
});
