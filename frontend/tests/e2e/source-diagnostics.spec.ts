import { isolatedCompose } from './docker-fixture';
import { revealTabbedControl } from './navigation';
import { openModule } from './navigation';
import { test, expect } from '../coverage/fixture';
import { execFileSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import { insightRoutes } from './insights-fixture';

test('mobile diagnostics prioritize issues, open filtered integrations and retain an explicit sort', async ({ page }) => {
 await page.setViewportSize({ width: 390, height: 844 });
 const { errors } = await insightRoutes(page);
 await page.route('**/api/v1/auth/user', route => route.fulfill({ json: { data: {
  id: 'insight-reader', name: 'Diagnostics reader', email: 'diagnostics@example.test', role: 'member', permissions: ['integrations.manage'], isActive: true,
 } } }));
 const requests: URLSearchParams[] = [];
 await page.route('**/api/v1/integrations/sources?*', route => {
  requests.push(new URL(route.request().url()).searchParams);
  return route.fulfill({ json: {
   data: [{ id: 'link', kind: 'home_assistant', sensorId: 'sensor-0', sensorName: 'Moisture & air', deviceName: 'Probe', state: 'enabled',
    freshness: 'missing', credentialCurrent: null, lastObservedAt: null, latestReceivedAt: null, lastAttemptAt: null, lastSuccessAt: null,
    lastAcceptedAt: null, lastError: null, hasUnknownError: false }],
   meta: { current_page: 1, last_page: 1, total: 1, per_page: 20 },
   summary: { total: 1, issues: 1, homeAssistant: 1, homebridge: 0, http: 0, mqtt: 0, states: { enabled: 1 }, readings: { missing: 1 } },
   asOf: '2026-11-09T12:00:00Z', generatedAt: '2026-11-09T12:00:00Z',
  } });
 });
 await page.goto('/diagnostics');
 const open = page.getByRole('link', { name: 'Ouvrir l’intégration' });
 await expect(open).toBeInViewport();
 expect(requests[0]?.get('sort')).toBe('issues_desc');
 expect(new URL(await open.getAttribute('href') ?? '', page.url()).searchParams.get('links.q')).toBe('Moisture & air');
 await page.getByText('Détails de la collecte', { exact: true }).click();
 await expect(page.getByText('Dernière tentative de collecte enregistrée', { exact: true })).toBeVisible();
 await page.locator('.diagnostics-card .filter-primary select').selectOption('name_desc');
 await expect.poll(() => requests.at(-1)?.get('sort')).toBe('name_desc');
 await page.getByRole('switch', { name: 'Sources à vérifier' }).click();
 await expect.poll(() => requests.at(-1)?.get('issues_only')).toBe('1');
 expect(requests.at(-1)?.get('sort')).toBe('name_desc');
 const filters = page.getByRole('button', { name: /^Filtres/ });
 await filters.click();
 await page.locator('#diagnostics-freshness').selectOption('silent');
 await expect.poll(() => requests.at(-1)?.get('freshness')).toBe('silent');
 await page.locator('#diagnostics-kind').selectOption('home_assistant');
 await expect.poll(() => requests.at(-1)?.get('kind')).toBe('home_assistant');
 await filters.click();
 await page.getByRole('button', { name: 'Retirer le filtre Home Assistant' }).click();
 await expect.poll(() => requests.at(-1)?.get('kind')).toBe('');
 expect(requests.at(-1)?.get('issues_only')).toBe('1');
 await page.getByRole('button', { name: 'Réinitialiser les filtres' }).click();
 await expect.poll(() => requests.at(-1)?.get('sort')).toBe('issues_desc');
 expect(requests.at(-1)?.has('issues_only')).toBe(false);
 expect(errors).toEqual([]);
});

test('integration delegates diagnose mixed sources, filter safely, open exact sensor history and lose revoked access', async ({ page, browser }) => {
 const projectRoot = fileURLToPath(new URL('../../..', import.meta.url));
 const prefix = [...isolatedCompose(), 'exec', '-T', 'app', 'php', '-r'];
 const guard = String.raw`require 'vendor/autoload.php';$app=require 'bootstrap/app.php';$app->make(Illuminate\Contracts\Console\Kernel::class)->bootstrap();if(!app()->environment('testing')||config('database.default')!=='sqlite'||DB::connection()->getDatabaseName()!=='/var/www/html/storage/e2e.sqlite')throw new RuntimeException('Isolated E2E database required.');`;
 const php = (code: string) => execFileSync('docker', [...prefix, guard + code], { cwd: projectRoot, env: { ...process.env, DB_PASSWORD: 'ci-e2e-password' }, stdio: 'pipe' }).toString();
 const context = await browser.newContext({ baseURL: 'http://127.0.0.1:18080' }); const reader = await context.newPage();
 const login = async (target: typeof page, email: string, french = false) => { await (await revealTabbedControl(target.locator('#login-email'))).fill(email); await (await revealTabbedControl(target.locator('#login-password'))).fill('A fictional source diagnostic password 123!'); await target.getByRole('button', { name: french ? 'Se connecter' : 'Sign in', exact: true }).click(); };
 try {
  const baselineTotal = Number(php(String.raw`echo App\Models\HomeAssistantLink::count()+App\Models\HttpMeasurementSource::count();`));
  php(String.raw`$manager=App\Models\User::factory()->create(['name'=>'Diagnostics Delegate','email'=>'diagnostics-manager@example.test','password'=>'A fictional source diagnostic password 123!','permission_grants'=>['integrations.manage']]);App\Models\User::factory()->create(['name'=>'Diagnostics Reader','email'=>'diagnostics-reader@example.test','password'=>'A fictional source diagnostic password 123!']);$type=App\Models\MeasurementType::create(['name'=>'E2E Diagnostic Type','code'=>'e2e_diagnostic_type','unit'=>'test']);foreach(['HA','HTTP','Manual'] as $kind){$asset=App\Models\Asset::create(['name'=>'E2E Diagnostic Device '.$kind,'status'=>'active']);$sensor=new App\Models\Sensor(['name'=>'E2E Diagnostic '.$kind,'channel_key'=>'probe','expected_interval_seconds'=>60]);$sensor->asset_id=$asset->id;$sensor->measurement_type_id=$type->id;$sensor->save();if($kind==='HA'){$link=App\Models\HomeAssistantLink::create(['sensor_id'=>$sensor->id,'instance_key'=>'e2e-private-diagnostics-instance','entity_id'=>'sensor.e2e_private_diagnostics_entity','last_attempt_at'=>now(),'last_success_at'=>now()->subDay(),'last_error'=>'measurements.errors.providerUnavailable']);App\Models\Measurement::create(['sensor_id'=>$sensor->id,'home_assistant_link_id'=>$link->id,'value'=>'92.123456789','unit'=>'test','observed_at'=>now()->subMinute(),'received_at'=>now(),'location_snapshot'=>['private_fixture'=>'e2e-diagnostic-hidden-location']]);}if($kind==='HTTP'){[$source]=app(App\Services\HttpSourceAdministration::class)->apply($manager,['sensor_id'=>$sensor->id,'expires_days'=>90]);$source->expires_at=now()->subDay();$source->save();}}`);
  await page.goto('/'); await (await revealTabbedControl(page.locator('#language'))).selectOption('fr'); await login(page, 'diagnostics-manager@example.test', true);
  await expect(page.getByTestId('nav-integration')).toBeVisible();
  const writes: string[] = []; page.on('request', req => { if (req.url().includes('/api/v1/') && req.method() !== 'GET') writes.push(req.url()); });
  await openModule(page, 'sources'); await expect(page.getByTestId('source-total')).toHaveText(String(baselineTotal + 2)); await (await revealTabbedControl(page.locator('#diagnostics-search'))).fill('E2E Diagnostic'); await expect(page.locator('.source-list > li')).toHaveCount(2);
  expect(await page.content()).not.toContain('e2e-private-diagnostics-instance'); expect(await page.content()).not.toContain('sensor.e2e_private_diagnostics_entity'); expect(await page.content()).not.toContain('92.123456789'); expect(await page.content()).not.toContain('e2e-diagnostic-hidden-location');
  await (await revealTabbedControl(page.locator('#diagnostics-kind'))).selectOption('http'); await expect(page.locator('.source-list > li')).toHaveCount(1); await expect(page.locator('.source-list')).toContainText('Jeton à renouveler'); await expect(page.getByTestId('source-total')).toHaveText(String(baselineTotal + 2));
  await page.setViewportSize({ width: 390, height: 844 }); await expect.poll(() => page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
  if (process.env.PLAYWRIGHT_SOURCE_DIAGNOSTICS_SCREENSHOT) await page.screenshot({ path: process.env.PLAYWRIGHT_SOURCE_DIAGNOSTICS_SCREENSHOT, fullPage: true, animations: 'disabled' }); await page.setViewportSize({ width: 1280, height: 720 });
  php(String.raw`App\Models\HttpMeasurementSource::whereHas('sensor',fn($q)=>$q->where('name','E2E Diagnostic HTTP'))->update(['is_enabled'=>false]);`);
  await page.getByRole('button', { name: 'Actualiser le diagnostic', exact: true }).click(); await expect(page.locator('.source-list')).toContainText('En pause');
  await page.route('**/api/v1/integrations/sources?**', route => route.fulfill({ status: 503, json: { error: { code: 'auth.errors.requestFailed' } } }));
  await page.getByRole('button', { name: 'Actualiser le diagnostic', exact: true }).click(); await expect(page.getByTestId('source-total')).toHaveCount(0); await expect(page.locator('.source-list > li')).toHaveCount(0); await expect(page.getByRole('alert')).toBeVisible();
  await page.unroute('**/api/v1/integrations/sources?**'); await (await revealTabbedControl(page.locator('#diagnostics-kind'))).selectOption(''); await expect(page.getByTestId('source-total')).toHaveText(String(baselineTotal + 2));
  await page.getByRole('button', { name: 'Consulter les relevés de E2E Diagnostic HA', exact: true }).click(); await expect(page.getByRole('cell', { name: '92,12 test', exact: true })).toBeVisible(); expect(writes.every(url => new URL(url).pathname === '/api/v1/account/ui-preferences')).toBe(true);
  await reader.goto('/'); await login(reader, 'diagnostics-reader@example.test'); await expect(reader.getByTestId('nav-account')).toBeVisible(); await expect(reader.getByRole('button', { name: 'Source diagnostics', exact: true })).toHaveCount(0); expect((await reader.request.get('/api/v1/integrations/sources')).status()).toBe(403);
  await page.getByRole('dialog').getByRole('button', { name: 'Fermer', exact: true }).click();
  await openModule(page, 'home'); await openModule(page, 'sources'); await expect(page.getByTestId('source-total')).toHaveText(String(baselineTotal + 2));
  php(String.raw`App\Models\User::where('email','diagnostics-manager@example.test')->increment('session_version');`);
  await page.getByRole('button', { name: 'Actualiser le diagnostic', exact: true }).click(); await expect(page.getByRole('button', { name: 'Se connecter', exact: true })).toBeVisible(); await expect(page.getByTestId('source-total')).toHaveCount(0);
 } finally {
  await context.close();
  php(String.raw`DB::transaction(function(){$sensors=App\Models\Sensor::whereIn('name',['E2E Diagnostic HA','E2E Diagnostic HTTP','E2E Diagnostic Manual'])->pluck('id');App\Models\Measurement::whereIn('sensor_id',$sensors)->delete();App\Models\HttpMeasurementSource::whereIn('sensor_id',$sensors)->delete();App\Models\HomeAssistantLink::whereIn('sensor_id',$sensors)->forceDelete();App\Models\Sensor::whereIn('id',$sensors)->delete();$assets=App\Models\Asset::whereIn('name',['E2E Diagnostic Device HA','E2E Diagnostic Device HTTP','E2E Diagnostic Device Manual'])->pluck('id');App\Models\AssetAssignment::whereIn('asset_id',$assets)->delete();DB::table('asset_contexts')->whereIn('asset_id',$assets)->delete();App\Models\Asset::whereIn('id',$assets)->delete();App\Models\MeasurementType::where('code','e2e_diagnostic_type')->delete();$users=App\Models\User::whereIn('email',['diagnostics-manager@example.test','diagnostics-reader@example.test'])->get();DB::table('sessions')->whereIn('user_id',$users->pluck('id'))->delete();App\Models\User::whereIn('id',$users->pluck('id'))->delete();});`);
 }
});
