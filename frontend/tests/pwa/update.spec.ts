import { createServer, get, type IncomingMessage } from 'node:http';
import type { AddressInfo } from 'node:net';
import { buffer } from 'node:stream/consumers';
import { test, expect } from '../coverage/fixture';
import { lifecycleStages, lifecycleIcons } from '../e2e/lifecycle-fixture';

const apiFixtures: Record<string, unknown> = {
  setup: { data: { requiresSetup: false } },
  'auth/oidc': { data: { enabled: false, result: null } },
  'auth/user': { data: { id: 'update-reader', name: 'Update reader', email: 'update@example.test', role: 'member', permissions: [], isActive: true, oidcLinked: false } },
  'account/ui-preferences': { data: {} },
  'instance-settings': { data: { siteTitle: 'Canabicultarr', dateFormat: 'd/m/Y', timeFormat: '24', version: 1, canManage: false } },
  'lifecycle-settings': { data: { stages: lifecycleStages, icons: lifecycleIcons, version: 1, canManage: false } },
};

test('dashboard offers a deployed PWA build and reloads only when requested', { tag: '@cross-engine' }, async ({ context, page, baseURL }) => {
  if (!baseURL) throw new Error('The PWA preview URL is required');
  const preview = new URL(baseURL);
  let deployed = false;
  const server = createServer(async (request, response) => {
    try {
      const path = request.url ?? '/';
      const url = new URL(path, preview);
      if (url.origin !== preview.origin) {
        response.writeHead(400).end();
        return;
      }
      if (url.pathname.startsWith('/api/v1/')) {
        const endpoint = url.pathname.slice('/api/v1/'.length);
        response.writeHead(200, { 'Content-Type': 'application/json' });
        response.end(JSON.stringify(apiFixtures[endpoint] ?? { data: [], meta: { current_page: 1, last_page: 1, total: 0, per_page: 20 } }));
        return;
      }
      const upstream = await new Promise<IncomingMessage>((resolve, reject) => {
        get({
          hostname: preview.hostname,
          port: preview.port,
          path: url.pathname + url.search,
          headers: { Accept: request.headers.accept ?? '*/*' },
        }, resolve).once('error', reject);
      });
      const body = await buffer(upstream);
      const status = upstream.statusCode ?? 502;
      if (status >= 300 && status < 400 && upstream.headers.location) {
        response.writeHead(502).end();
        return;
      }
      response.writeHead(status, { 'Content-Type': upstream.headers['content-type'] ?? 'text/plain' });
      if (path === '/sw.js') {
        const script = body.toString('utf8');
        response.end(deployed ? script.replace(/(const CACHE_NAME = CACHE_PREFIX \+ )'[^']+'/, "$1'update-fixture'") : script);
      } else {
        response.end(body);
      }
    } catch { response.writeHead(502).end(); }
  });
  await new Promise<void>(resolve => server.listen(0, '127.0.0.1', resolve));
  try {
    const origin = `http://127.0.0.1:${(server.address() as AddressInfo).port}`;
    await page.goto(origin);
    await page.evaluate(async () => { await navigator.serviceWorker.ready; });
    await page.reload();
    await expect.poll(() => page.evaluate(() => Boolean(navigator.serviceWorker.controller))).toBe(true);
    const dashboard = page.getByTestId('plant-home');
    const update = dashboard.getByRole('button', { name: 'Update app' });
    await expect(dashboard).toBeVisible();
    await expect(update).toHaveCount(0);

    const otherTab = await context.newPage();
    await otherTab.goto(origin);
    await expect(otherTab.getByTestId('plant-home')).toBeVisible();
    await otherTab.evaluate(() => { document.documentElement.dataset.originalPage = 'true'; });
    await page.bringToFront();
    await page.evaluate(() => { document.documentElement.dataset.originalPage = 'true'; });
    deployed = true;
    await page.evaluate(() => window.dispatchEvent(new Event('online')));
    await expect(update).toBeVisible();
    await expect(page.locator('html')).toHaveAttribute('data-original-page', 'true');

    await Promise.all([page.waitForEvent('load'), update.click()]);
    await expect(dashboard).toBeVisible();
    await expect(update).toHaveCount(0);
    await expect(otherTab.locator('html')).toHaveAttribute('data-original-page', 'true');
    await expect(otherTab.getByRole('button', { name: 'Update app' })).toBeVisible();
    expect(await page.evaluate(() => caches.keys())).toContain('canabicultarr-public-offline-update-fixture');
  } finally {
    await new Promise<void>((resolve, reject) => server.close(error => error ? reject(error) : resolve()));
  }
});
