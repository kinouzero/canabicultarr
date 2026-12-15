import { isolatedCompose } from './docker-fixture';
import { revealTabbedControl } from './navigation';
import { openModule, selectOptionByText } from './navigation';
import { test, expect } from '../coverage/fixture';
import { execFileSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';

function php(code: string) {
 const projectRoot = fileURLToPath(new URL('../../..', import.meta.url));
 const prefix = [...isolatedCompose(), 'exec', '-T', 'app', 'php', '-r'];
 const guard = String.raw`require 'vendor/autoload.php';$app=require 'bootstrap/app.php';$app->make(Illuminate\Contracts\Console\Kernel::class)->bootstrap();if(!app()->environment('testing')||config('database.default')!=='sqlite'||DB::connection()->getDatabaseName()!=='/var/www/html/storage/e2e.sqlite')throw new RuntimeException('Isolated E2E database required.');`;
 return execFileSync('docker', [...prefix, guard + code], { cwd: projectRoot, env: { ...process.env, DB_PASSWORD: 'ci-e2e-password' }, stdio: 'pipe' }).toString();
}

test('individual plant tracking captures durations, links devices, records actions and protects geographic history', async ({ page, browser }) => {
 const context = await browser.newContext({ baseURL: 'http://127.0.0.1:18080' }); const reader = await context.newPage();
 try {
  php(String.raw`$site=App\Models\Site::create(['name'=>'E2E Plant Site']);App\Models\Strain::create(['name'=>'E2E Plant Strain','duration_overrides'=>['curing'=>3]]);App\Models\Asset::create(['name'=>'E2E Plant Device','site_id'=>$site->id]);App\Models\User::factory()->create(['name'=>'Plant Administrator','email'=>'plant-admin@example.test','password'=>'A fictional plant password 123!','permission_role_ids'=>[Database\Seeders\AccessProfileSeeder::defaultProfile('administrator')->id]]);App\Models\User::factory()->create(['name'=>'Plant Reader','email'=>'plant-reader@example.test','password'=>'A fictional plant password 123!','location_access'=>[['type'=>'site','id'=>$site->id]]]);`);
  await page.goto('/'); await (await revealTabbedControl(page.locator('#language'))).selectOption('fr'); await (await revealTabbedControl(page.locator('#login-email'))).fill('plant-admin@example.test'); await (await revealTabbedControl(page.locator('#login-password'))).fill('A fictional plant password 123!');
  await page.getByRole('button', { name: 'Se connecter', exact: true }).click(); await openModule(page, 'plants');
  await page.getByRole('button', { name: 'Ajouter une plante', exact: true }).click(); await (await revealTabbedControl(page.locator('#plant-name'))).fill('E2E Individual Plant');
  await (await revealTabbedControl(page.locator('#plant-strain-select'))).selectOption({ label: 'E2E Plant Strain' });
  await expect(page.locator('#plant-strain-select option:checked')).toHaveText('E2E Plant Strain');
  await expect(page.locator('#plant-location-select')).toBeEnabled(); await page.locator('.location-tree-select').click(); await page.getByRole('treeitem', { name: 'E2E Plant Site', exact: true }).getByText('E2E Plant Site', { exact: true }).click();
  await selectOptionByText(page, '.reference-select:has(label:text-is("Associer un matériel")) select', 'E2E Plant Device');
  await (await revealTabbedControl(page.locator('#plant-notes'))).fill('Fictional plant notes');
  await page.setViewportSize({ width: 390, height: 844 }); await expect.poll(() => page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
  if (process.env.PLAYWRIGHT_PLANTS_SCREENSHOT) await page.screenshot({ path: process.env.PLAYWRIGHT_PLANTS_SCREENSHOT, fullPage: true, animations: 'disabled' });
  expect((await page.request.post('/api/v1/plants', { data: {} })).status()).toBe(419);
  await (await revealTabbedControl(page.getByLabel('Prévoir cette plante pour un semis ultérieur', { exact: true }))).check();
  await expect(page.locator('#plant-started')).toHaveCount(0);
  await page.getByRole('button', { name: /^(?:Enregistrer la plante|Créer)$/, exact: true }).click(); await expect(page.getByText('La plante a été créée.', { exact: true })).toBeVisible();
  await expect(page.getByRole('button', { name: 'Enregistrer un arrosage', exact: true })).toHaveCount(0);
  await expect(page.getByRole('button', { name: 'Enregistrer un entretien', exact: true })).toHaveCount(0);
  const planned = JSON.parse(php(String.raw`$p=App\Models\Plant::where('name','E2E Individual Plant')->sole();echo json_encode([$p->phase,$p->started_at,$p->phase_started_at,$p->phase_due_at]);`));
  expect(planned).toEqual(['planned', null, null, null]);
  await expect(page.locator('#plant-status')).toHaveValue('planned');
  await page.getByRole('button', { name: 'Démarrer le semis — E2E Individual Plant', exact: true }).click();
  await page.getByRole('button', { name: 'Enregistrer l’action', exact: true }).click();
  await (await revealTabbedControl(page.locator('#plant-status'))).selectOption('active');
  await expect(page.getByRole('button', { name: 'Planter — E2E Individual Plant', exact: true })).toBeVisible();
  await expect(page.locator('#plant-status')).toHaveValue('active');

  const plantId = JSON.parse(php(String.raw`echo json_encode(App\Models\Plant::where('name','E2E Individual Plant')->sole()->id);`));
  await page.getByRole('button', { name: 'Planter — E2E Individual Plant', exact: true }).click(); await (await revealTabbedControl(page.locator('#plant-action-comment'))).fill('Fictional planting action');
  await page.getByRole('button', { name: 'Enregistrer l’action', exact: true }).click(); await expect(page.getByText('L’action a été enregistrée.', { exact: true }).last()).toBeVisible();
  await page.getByRole('button', { name: 'Ouvrir E2E Individual Plant', exact: true }).click();
  await expect(page.getByText('Fictional planting action', { exact: true })).toBeVisible(); await expect(page.getByRole('button', { name: 'Rempoter avant la croissance — E2E Individual Plant', exact: true })).toBeVisible();
  await page.getByRole('button', { name: 'Gérer les photos', exact: true }).click();
  const photoManager = page.getByRole('dialog', { name: 'Gérer les photos', exact: true });
  await photoManager.locator('input[type=file]').setInputFiles({ name: 'e2e-primary.png', mimeType: 'image/png', buffer: Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+c+XcAAAAASUVORK5CYII=', 'base64') });
  await photoManager.getByRole('button', { name: 'Importer', exact: true }).click(); await expect(photoManager).toHaveCount(0);
  await expect(page.getByText('La photo principale a été modifiée.', { exact: true })).toBeVisible();
  const primaryImage = page.getByRole('img', { name: 'e2e-primary.png', exact: true });
  await expect(primaryImage).toBeVisible(); await expect.poll(() => primaryImage.evaluate(image => (image as HTMLImageElement).naturalWidth)).toBeGreaterThan(0);
  expect((await page.request.post(`/api/v1/plants/${plantId}/waterings`, { data: {} })).status()).toBe(419);
  await page.getByRole('button', { name: 'Enregistrer un arrosage', exact: true }).click();
  await expect(page.getByRole('button', { name: 'Enregistrer l’arrosage', exact: true })).toBeDisabled();
  await (await revealTabbedControl(page.locator('#plant-watering-choice'))).selectOption('with'); await (await revealTabbedControl(page.locator('#plant-watering-comment'))).fill('Discarded fictional watering');
  await page.getByRole('button', { name: 'Annuler l’arrosage', exact: true }).click(); await page.getByRole('dialog', { name: 'Modifications non enregistrées', exact: true }).getByRole('button', { name: 'Abandonner les modifications', exact: true }).click();
  expect(JSON.parse(php(String.raw`echo json_encode(App\Models\PlantEvent::where('kind','watered')->whereHas('plant',fn($q)=>$q->where('name','E2E Individual Plant'))->count());`))).toBe(0);
  await page.getByRole('button', { name: 'Enregistrer un arrosage', exact: true }).click();
  await expect(page.locator('#plant-watering-choice')).toHaveValue('');
  await (await revealTabbedControl(page.locator('#plant-watering-choice'))).selectOption('without'); await (await revealTabbedControl(page.locator('#plant-watering-comment'))).fill('Fictional watering observation');
  await expect.poll(() => page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
  if (process.env.PLAYWRIGHT_WATERING_SCREENSHOT) await page.screenshot({ path: process.env.PLAYWRIGHT_WATERING_SCREENSHOT, fullPage: true });
  await page.getByRole('button', { name: 'Enregistrer l’arrosage', exact: true }).click();
  await expect(page.getByTestId('plant-next-watering')).toContainText('Avec fertilisant'); await expect(page.getByTestId('plant-last-watering')).toContainText('Sans fertilisant');
  await expect(page.getByText('Fictional watering observation', { exact: true })).toBeVisible();
  await page.getByRole('button', { name: 'Enregistrer un arrosage', exact: true }).click(); await (await revealTabbedControl(page.locator('#plant-watering-choice'))).selectOption('with');
  // A lost response after commit must be retryable without recording the watering twice.
  await page.route('**/api/v1/plants/*/waterings', async route => { const response = await route.fetch(); expect(response.status()).toBe(200); await route.fulfill({ status: 503, json: { error: { code: 'auth.errors.requestFailed' } } }); });
  await page.getByRole('button', { name: 'Enregistrer l’arrosage', exact: true }).click(); await expect(page.getByRole('alert')).toBeVisible();
  await page.unroute('**/api/v1/plants/*/waterings'); await page.getByRole('button', { name: 'Enregistrer l’arrosage', exact: true }).click();
  await expect(page.getByTestId('plant-next-watering')).toContainText('Sans fertilisant');
  expect(JSON.parse(php(String.raw`echo json_encode(App\Models\PlantEvent::where('kind','watered')->whereHas('plant',fn($q)=>$q->where('name','E2E Individual Plant'))->count());`))).toBe(2);
  expect((await page.request.post(`/api/v1/plants/${plantId}/maintenance`, { data: {} })).status()).toBe(419);
  await page.getByRole('button', { name: 'Enregistrer un entretien', exact: true }).click();
  const maintenance = page.getByRole('dialog', { name: 'Entretien — E2E Individual Plant', exact: true });
  await expect(maintenance.getByRole('button', { name: 'Enregistrer l’entretien', exact: true })).toBeDisabled();
  await (await revealTabbedControl(page.locator('#plant-maintenance-type'))).selectOption('topping'); await (await revealTabbedControl(page.locator('#plant-maintenance-comment'))).fill('Discarded fictional maintenance');
  await maintenance.getByRole('tab', { name: 'Pièces jointes', exact: true }).click();
  await maintenance.locator('input[type="file"]:not([capture])').setInputFiles([{ name: 'e2e-care.txt', mimeType: 'text/plain', buffer: Buffer.from('Fictional care note.') }, { name: 'e2e-care.csv', mimeType: 'text/csv', buffer: Buffer.from('fictional,value\nexample,1\n') }]);
  await expect(maintenance.getByText('e2e-care.csv', { exact: true })).toBeVisible();
  await maintenance.getByRole('button', { name: 'Ajouter des fichiers', exact: true }).click();
  await maintenance.getByRole('button', { name: 'Annuler', exact: true }).click(); await page.getByRole('dialog', { name: 'Modifications non enregistrées', exact: true }).getByRole('button', { name: 'Abandonner les modifications', exact: true }).click();
  expect(JSON.parse(php(String.raw`echo json_encode(App\Models\PlantEvent::where('kind','maintained')->count());`))).toBe(0);
  await page.getByRole('button', { name: 'Enregistrer un entretien', exact: true }).click();
  await expect(page.locator('#plant-maintenance-type')).toHaveValue(''); await expect(page.locator('#plant-maintenance-comment')).toHaveValue('');
  await (await revealTabbedControl(page.locator('#plant-maintenance-type'))).selectOption('topping'); await (await revealTabbedControl(page.locator('#plant-maintenance-comment'))).fill('Fictional topping observation');
  await selectOptionByText(page, '.action-attachments .reference-select select', 'e2e-care.txt'); await expect(maintenance.getByText('e2e-care.txt', { exact: true })).toBeVisible();
  await maintenance.locator('input[type=file]').setInputFiles({ name: 'e2e-care-photo.png', mimeType: 'image/png', buffer: Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+c+XcAAAAASUVORK5CYII=', 'base64') });
  await expect(maintenance.getByText('e2e-care-photo.png', { exact: true })).toBeVisible();
  await maintenance.getByRole('button', { name: 'Ajouter des fichiers', exact: true }).click();
  await expect.poll(() => page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
  if (process.env.PLAYWRIGHT_MAINTENANCE_SCREENSHOT) await page.screenshot({ path: process.env.PLAYWRIGHT_MAINTENANCE_SCREENSHOT, fullPage: true });
  await page.route('**/api/v1/plants/*/maintenance', async route => { const response = await route.fetch(); expect(response.status()).toBe(200); await route.fulfill({ status: 503, json: { error: { code: 'auth.errors.requestFailed' } } }); });
  const failedMaintenanceResponse = page.waitForResponse(response => response.url().endsWith('/maintenance') && response.status() === 503);
  await maintenance.getByRole('button', { name: 'Enregistrer l’entretien', exact: true }).click(); await failedMaintenanceResponse; await expect(maintenance.getByRole('alert')).toBeVisible();
  await expect(maintenance.getByRole('button', { name: 'Enregistrer l’entretien', exact: true })).toBeEnabled();
  await page.unroute('**/api/v1/plants/*/maintenance'); await maintenance.getByRole('button', { name: 'Enregistrer l’entretien', exact: true }).click();
  await expect(page.getByText('Fictional topping observation', { exact: true })).toBeVisible();
  await expect(page.getByRole('button', { name: 'Télécharger e2e-care-photo.png', exact: true })).toBeVisible();
  const fileDownload = page.waitForEvent('download'); await page.getByRole('button', { name: 'Télécharger e2e-care-photo.png', exact: true }).click();
  expect((await fileDownload).suggestedFilename()).toBe('e2e-care-photo.png');
  expect(JSON.parse(php(String.raw`echo json_encode(App\Models\PlantEvent::where('kind','maintained')->count());`))).toBe(1);
  await page.getByRole('button', { name: 'Enregistrer un entretien', exact: true }).click(); await (await revealTabbedControl(page.locator('#plant-maintenance-type'))).selectOption('pruning');
  await maintenance.getByRole('button', { name: 'Enregistrer l’entretien', exact: true }).click(); await expect(maintenance).toBeHidden(); await expect(page.locator('.plant-history').getByText('Taillage', { exact: true })).toBeVisible();
  await page.getByRole('button', { name: 'Modifier E2E Individual Plant', exact: true }).click();
  php(String.raw`App\Models\Plant::where('name','E2E Individual Plant')->increment('version');`);
  await (await revealTabbedControl(page.locator('#plant-notes'))).fill('Rejected stale notes'); await page.getByRole('button', { name: /^(?:Enregistrer la plante|Créer)$/, exact: true }).click(); await expect(page.getByText('Cette plante a changé.', { exact: false })).toBeVisible();
  await page.getByRole('button', { name: 'Recharger les plantes', exact: true }).click(); await page.getByRole('dialog', { name: 'Modifications non enregistrées', exact: true }).getByRole('button', { name: 'Abandonner les modifications', exact: true }).click(); await page.getByRole('button', { name: 'Ouvrir E2E Individual Plant', exact: true }).click();
  const fixture = JSON.parse(php(String.raw`$p=App\Models\Plant::where('name','E2E Individual Plant')->sole();echo json_encode(['id'=>$p->id,'curing'=>$p->duration_snapshot['durations']['curing'],'devices'=>$p->devices()->count(),'notes'=>$p->notes]);`));
  expect(fixture).toEqual({ id: plantId, curing: 3, devices: 1, notes: 'Fictional plant notes' });
  php(String.raw`$p=App\Models\Plant::findOrFail('` + plantId + String.raw`');$p->forceFill(['phase'=>'curing','phase_due_at'=>now()->subDay()])->save();`);
  await page.getByRole('button', { name: 'Fermer la fiche', exact: true }).click();
  await page.getByRole('button', { name: 'Recharger les plantes', exact: true }).click();
  await page.getByRole('button', { name: 'Ouvrir E2E Individual Plant', exact: true }).click();
  await page.getByRole('button', { name: 'Passer en maturation — E2E Individual Plant', exact: true }).click();
  await page.getByRole('button', { name: 'Enregistrer l’action', exact: true }).click();
  await expect(page.getByText('Renseignez un poids de récolte positif', { exact: false })).toBeVisible();
  await (await revealTabbedControl(page.locator('#plant-harvest-weight'))).fill('55.5');
  await page.getByRole('button', { name: 'Enregistrer l’action', exact: true }).click();
  await expect(page.getByRole('button', { name: 'Archiver — E2E Individual Plant', exact: true })).toBeVisible();
  await expect(page.getByText('Poids de récolte : 55,5 g', { exact: true }).first()).toBeVisible();
  await reader.goto('/'); await (await revealTabbedControl(reader.locator('#login-email'))).fill('plant-reader@example.test'); await (await revealTabbedControl(reader.locator('#login-password'))).fill('A fictional plant password 123!'); await reader.getByRole('button', { name: 'Sign in', exact: true }).click(); await openModule(reader, 'plants');
  await expect(reader.locator('#plant-status')).toHaveValue('active');
  await expect(reader.getByText('No plants match this selection.', { exact: true })).toBeVisible();
  await reader.locator('#plant-phase').selectOption('maturation');
  await expect(reader.getByRole('button', { name: 'Open E2E Individual Plant', exact: true })).toBeVisible(); await expect(reader.getByRole('button', { name: 'Add a plant', exact: true })).toHaveCount(0);
  await reader.getByRole('button', { name: 'Open E2E Individual Plant', exact: true }).click(); await expect(reader.getByText('Fictional planting action', { exact: true })).toBeVisible(); await expect(reader.getByText('Fictional watering observation', { exact: true })).toBeVisible(); await expect(reader.getByRole('button', { name: 'Record watering', exact: true })).toHaveCount(0); await expect(reader.getByRole('button', { name: 'Record maintenance', exact: true })).toHaveCount(0); await expect(reader.getByText('Fictional topping observation', { exact: true })).toBeVisible(); await expect(reader.getByRole('button', { name: 'Download e2e-care-photo.png', exact: true })).toBeVisible();
  php(String.raw`$p=App\Models\Plant::where('name','E2E Individual Plant')->sole();$s=App\Models\Site::create(['name'=>'E2E Hidden Plant Site']);$p->site_id=$s->id;$p->save();`);
  await reader.getByRole('button', { name: 'Close plant record', exact: true }).click(); await reader.getByRole('button', { name: 'Reload plants', exact: true }).click(); await expect(reader.getByText('No plants match this selection.', { exact: true })).toBeVisible();
  expect((await reader.request.get(`/api/v1/plants/${plantId}/events`)).status()).toBe(404);
 } finally {
  await context.close();
  php(String.raw`DB::transaction(function(){$ids=App\Models\Plant::withoutGlobalScopes()->where('name','E2E Individual Plant')->pluck('id');DB::table('plant_event_documents')->whereIn('plant_event_id',DB::table('plant_events')->whereIn('plant_id',$ids)->pluck('id'))->delete();DB::table('plant_events')->whereIn('plant_id',$ids)->delete();DB::table('plant_device')->whereIn('plant_id',$ids)->delete();DB::table('plants')->whereIn('id',$ids)->delete();$photos=App\Models\Document::withoutGlobalScopes()->whereIn('original_name',['e2e-primary.png','e2e-care.txt','e2e-care.csv','e2e-care-photo.png'])->get();foreach($photos as $photo){Storage::disk($photo->disk)->delete($photo->path);$photo->delete();}DB::table('asset_contexts')->whereIn('asset_id',App\Models\Asset::withoutGlobalScopes()->where('name','E2E Plant Device')->pluck('id'))->delete();App\Models\Asset::withoutGlobalScopes()->where('name','E2E Plant Device')->delete();App\Models\Strain::where('name','E2E Plant Strain')->delete();App\Models\Site::withoutGlobalScopes()->whereIn('name',['E2E Plant Site','E2E Hidden Plant Site'])->delete();$users=App\Models\User::whereIn('email',['plant-admin@example.test','plant-reader@example.test'])->get();DB::table('sessions')->whereIn('user_id',$users->pluck('id'))->delete();App\Models\User::whereIn('id',$users->pluck('id'))->delete();});`);
 }
});

test('a mother stays in growth while a batch of cuttings gets independent records linked to its source', async ({ page }) => {
 try {
  php(String.raw`
   $site=App\Models\Site::create(['name'=>'E2E Cutting Site']);
   $strain=App\Models\Strain::create(['name'=>'E2E Cutting Strain']);
   $actor=App\Models\User::factory()->create(['email'=>'cuttings@example.test','password'=>'A fictional plant password 123!','permission_role_ids'=>[Database\Seeders\AccessProfileSeeder::defaultProfile('administrator')->id]]);
   $tracking=app(App\Services\PlantTracking::class);
   $plant=$tracking->create($actor,['request_id'=>fake()->uuid(),'name'=>'E2E Source','strain_id'=>$strain->id,'location'=>['type'=>'site','id'=>$site->id]]);
   foreach (['plant','repot_growth'] as $action) {
    $plant=$tracking->action($actor,$plant,['request_id'=>fake()->uuid(),'version'=>$plant->version,'action'=>$action]);
   }
  `);
  await page.setViewportSize({ width: 390, height: 844 });
  await page.goto('/');
  await (await revealTabbedControl(page.locator('#language'))).selectOption('fr');
  await (await revealTabbedControl(page.locator('#login-email'))).fill('cuttings@example.test');
  await (await revealTabbedControl(page.locator('#login-password'))).fill('A fictional plant password 123!');
  await page.getByRole('button', { name: 'Se connecter', exact: true }).click();
  await openModule(page, 'plants');
  await page.getByRole('button', { name: 'Ouvrir E2E Source', exact: true }).click();
  const source = page.getByRole('dialog', { name: 'E2E Source', exact: true });
  await source.getByRole('button', { name: 'Modifier E2E Source' }).click();
  await page.locator('#plant-is-mother').click();
  await page.getByRole('button', { name: 'Enregistrer la plante', exact: true }).click();
  await expect(source.getByText('Plante mère', { exact: true })).toBeVisible();
  await source.getByTestId('plant-create-cutting').click();
  await expect(page.locator('#plant-strain-select')).toBeDisabled();
  await expect(page.locator('#plant-strain-select')).toHaveValue('E2E Cutting Strain');
  await expect(page.locator('#plant-is-mother')).toHaveCount(0);
  await page.locator('#plant-name').fill('E2E Cutting');
  await page.locator('#plant-quantity').fill('2');
  const creation = page.waitForResponse(response => response.url().endsWith('/api/v1/plants') && response.request().method() === 'POST');
  await page.getByRole('button', { name: 'Créer', exact: true }).click();
  const batch = await creation;
  expect(batch.request().postDataJSON()).not.toHaveProperty('is_mother');
  const cutting = { phase: 'cutting', phaseDueAt: null, nextAction: 'start_growth', isMother: false };
  expect((await batch.json()).data).toMatchObject([cutting, cutting]);
  const child = page.getByRole('dialog', { name: 'E2E Cutting 1', exact: true });
  const badges = child.locator('.record-badges');
  await expect(badges.getByText('Bouture', { exact: true })).toBeVisible();
  await expect(child.getByTestId('plant-create-cutting')).toHaveCount(0);
  await child.getByRole('button', { name: 'Passer en croissance — E2E Cutting 1', exact: true }).click();
  await page.getByRole('button', { name: 'Enregistrer l’action', exact: true }).click();
  await expect(badges.getByText('Croissance', { exact: true })).toBeVisible();
  await expect(badges.getByText('Bouture', { exact: true })).toBeVisible();
  await child.getByRole('button', { name: 'Modifier E2E Cutting 1' }).click();
  await expect(page.locator('#plant-is-mother')).toHaveAttribute('aria-checked', 'false');
  await page.keyboard.press('Escape');
  await child.getByTestId('plant-source').click();
  await expect(source.getByText('Plante mère', { exact: true })).toBeVisible();
  await expect(source.locator('div.record-metric').filter({ hasText: 'Nombre de boutures' }).locator('dd')).toHaveText('2');
 } finally {
  php(String.raw`
   DB::transaction(function () {
    $strain=App\Models\Strain::where('name','E2E Cutting Strain')->first();
    if ($strain) {
     $plants=App\Models\Plant::where('strain_id',$strain->id);
     DB::table('plant_events')->whereIn('plant_id',(clone $plants)->select('id'))->delete();
     $plants->delete();
     $strain->delete();
    }
    App\Models\Site::where('name','E2E Cutting Site')->delete();
    $users=App\Models\User::where('email','cuttings@example.test');
    DB::table('sessions')->whereIn('user_id',(clone $users)->select('id'))->delete();
    $users->delete();
   });
  `);
 }
});
