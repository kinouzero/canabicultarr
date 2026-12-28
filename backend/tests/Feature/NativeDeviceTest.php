<?php

namespace Tests\Feature;

use App\Models\InventoryBalance;
use App\Models\InventoryItem;
use App\Models\Plant;
use App\Models\Site;
use App\Models\StorageLocation;
use App\Models\Strain;
use App\Models\User;
use App\Services\DocumentLibrary;
use App\Services\EventJournal;
use App\Services\Inventory;
use App\Services\LocationAccess;
use App\Services\PlantTracking;
use Database\Seeders\AccessProfileSeeder;
use Illuminate\Foundation\Testing\RefreshDatabase;
use Illuminate\Http\UploadedFile;
use Illuminate\Support\Facades\Auth;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Storage;
use Illuminate\Support\Str;
use Tests\TestCase;

final class NativeDeviceTest extends TestCase
{
    use RefreshDatabase;

    private const API = 'https://localhost/api/v1/native';

    private const WEB = 'https://localhost/api/v1/account/mobile-devices';

    private function login(User $user): array
    {
        return $this->postJson(self::API.'/login', [
            'email' => $user->email, 'password' => 'password', 'label' => 'Test client',
        ])->assertCreated()->assertCookieMissing(config('session.cookie'))->json('data');
    }

    private function issue(User $user): string
    {
        return $this->actingAs($user)->withSession(['auth_verified_at' => now()->timestamp])
            ->postJson(self::WEB.'/native-pairing')->assertCreated()->json('data.code');
    }

    private function plantPreview(User $user, Strain $strain, array $location, array $phases = ['planned'], ?string $name = null): array
    {
        $session = $this->login($user);
        $version = $this->withToken($session['token'])->getJson(self::API.'/offline-sites')->assertOk()->json('data.version');

        return [
            'device_id' => $session['deviceId'], 'account_id' => $user->uuid, 'version' => $version, 'source_id' => (string) Str::uuid(),
            'name' => $name, 'location' => $location, 'strain' => ['id' => $strain->id, 'name' => $strain->name],
            'preview' => true, 'events' => [], 'phases' => $phases,
        ];
    }

    public function test_standalone_plant_restores_dated_history_once_without_replaying_stock_or_moves(): void
    {
        $site = Site::create(['name' => 'North']);
        $zone = $site->rooms()->create(['name' => 'One'])->zones()->create(['name' => 'Two']);
        $seeds = InventoryItem::create(['name' => 'Seeds', 'type' => 'seeds', 'unit' => 'piece']);
        $strain = Strain::create(['name' => 'Example', 'seed_inventory_item_id' => $seeds->id, 'duration_overrides' => ['growth' => 12]]);
        $user = User::factory()->create(['permission_grants' => ['plants.manage'], 'location_access' => [['type' => 'zone', 'id' => $zone->id]]]);
        $url = self::API.'/offline-plants/import';
        $input = $this->plantPreview($user, $strain, ['type' => 'zone', 'id' => $zone->id, 'name' => 'North › One › Two'],
            ['planned', 'growth'], 'From this device');
        $id = $input['source_id'];
        $event = fn ($ms, $data) => ['id' => (string) Str::uuid(), 'occurredAt' => $ms, 'recordedAt' => $ms, ...$data];
        $events = [$event(1767398400123, ['stage' => 'planned']), $event(1767398400456, ['stage' => 'growth']),
            $event(1767398400789, ['comment' => 'Échantillon'])];
        $this->postJson($url, [...$input, 'location' => ['type' => 'site', 'id' => $site->id, 'name' => 'North']])->assertForbidden();
        $stamp = $this->postJson($url, $input)->assertOk()->assertJsonPath('data.conflict', false)->json('data.stamp');
        $this->assertDatabaseCount('plants', 0);
        $confirm = [...$input, 'stamp' => $stamp, 'preview' => false, 'events' => $events];
        $this->postJson($url, [...$confirm, 'name' => 'Changed'])->assertConflict();
        $this->postJson($url, [...$confirm, 'events' => array_fill(0, 501, $events[0])])->assertUnprocessable();
        $this->postJson($url, [...$input, 'phases' => ['planned', 'missing']])->assertUnprocessable();
        $this->postJson($url, [...$input, 'events' => $events])->assertUnprocessable();
        $this->postJson($url, [...$confirm, 'events' => [...$events, $events[2]]])->assertUnprocessable();
        $this->postJson($url, [...$confirm, 'events' => [...$events, $event(1767398400788, ['comment' => 'Out of order'])]])->assertUnprocessable();
        $this->assertDatabaseCount('plants', 0);
        $this->postJson($url, $confirm)->assertCreated()->assertJsonPath('data.id', $id)->assertJsonPath('data.version', 3);
        $this->postJson($url, $confirm)->assertCreated();
        $this->postJson($url, $input)->assertOk()->assertJsonPath('data.version', 3);
        $this->postJson($url, [...$input, 'source_id' => (string) Str::uuid()])->assertOk()->assertJsonPath('data.conflict', true);
        $this->assertDatabaseCount('plant_events', 3);
        $this->assertDatabaseCount('inventory_movements', 0);
        $plant = Plant::findOrFail($id);
        $this->assertSame($zone->id, $plant->zone_id);
        $this->assertSame('growth', $plant->phase);
        $this->assertSame(1767398400456, $plant->phase_due_at->subDays(12)->getTimestampMs());
        $this->getJson(self::API."/offline-plants/$id/history?version={$input['version']}&plant_version=3")->assertOk()
            ->assertJsonPath('data.plant.createdAt', 1767398400123)->assertJsonCount(3, 'data.events')
            ->assertJsonPath('data.events.1.action.changedStage', true)
            ->assertJsonPath('data.events.2.action.changedStage', false)
            ->assertJsonPath('data.events.2.id', $events[2]['id'])->assertJsonPath('data.events.2.comment', 'Échantillon')
            ->assertJsonPath('data.events.2.occurredAt', 1767398400789)->assertJsonPath('data.events.2.recordedAt', 1767398400789);
        $confirm['events'][2]['comment'] = 'Different';
        $this->postJson($url, $confirm)->assertConflict();
        $user->forceFill(['permission_grants' => []])->save();
        $this->postJson($url, $input)->assertForbidden();
    }

    public function test_standalone_harvest_weights_belong_to_their_stage_and_are_part_of_import_identity(): void
    {
        $site = Site::create(['name' => 'North']);
        $strain = Strain::create(['name' => 'Example']);
        $user = User::factory()->create(['permission_grants' => ['plants.manage']]);
        $url = self::API.'/offline-plants/import';
        $input = $this->plantPreview($user, $strain, ['type' => 'site', 'id' => $site->id, 'name' => $site->name],
            ['planned', 'curing', 'maturation', 'growth', 'flowering']);
        $id = $input['source_id'];
        $stamp = $this->postJson($url, $input)->assertOk()->json('data.stamp');
        $event = fn ($row) => ['id' => (string) Str::uuid(), 'occurredAt' => 1767398400123, 'recordedAt' => 1767398400123, ...$row];
        $events = [
            $event(['stage' => 'planned']), $event(['stage' => 'curing']),
            $event(['stage' => 'maturation', 'weightGrams' => '0.01']), $event(['comment' => 'Checked']),
            $event(['stage' => 'growth', 'weightGrams' => '9999999999.99']), $event(['stage' => 'flowering']),
        ];
        $confirm = [...$input, 'stamp' => $stamp, 'preview' => false, 'events' => $events];
        $this->postJson($url, $confirm)->assertCreated();
        $this->postJson($url, $confirm)->assertCreated();
        $confirm['events'][2]['weightGrams'] = '0.02';
        $this->postJson($url, $confirm)->assertConflict();
        $plant = Plant::findOrFail($id);
        $this->assertSame('9999999999.99', $plant->harvest_weight_grams);
        $snapshots = $plant->events()->orderBy('plant_version')->get()->pluck('snapshot');
        $this->assertCount(6, $snapshots);
        $this->assertArrayNotHasKey('harvest_weight_grams', $snapshots[3]);
        $this->assertArrayNotHasKey('harvest_weight_grams', $snapshots[5]);
        $history = $this->getJson(self::API."/offline-plants/$id/history?version={$input['version']}&plant_version=6")->assertOk();
        $this->assertSame([null, null, '0.01', null, '9999999999.99', null], $history->json('data.events.*.action.weightGrams'));
    }

    public function test_web_harvest_weight_is_not_repeated_on_a_later_plant_edit_in_native_history(): void
    {
        $site = Site::create(['name' => 'North']);
        $user = User::factory()->create(['permission_grants' => ['plants.manage']]);
        $tracking = app(PlantTracking::class);
        $plant = $tracking->create($user, [
            'strain_id' => Strain::create(['name' => 'Example'])->id, 'request_id' => (string) Str::uuid(),
            'location' => ['type' => 'site', 'id' => $site->id],
        ]);
        foreach (['plant', 'repot_growth', 'repot_flowering', 'harvest', 'transfer_to_rack', 'transfer_to_containers'] as $action) {
            $plant = $tracking->action($user, $plant, [
                'version' => $plant->version, 'action' => $action, 'request_id' => (string) Str::uuid(),
            ]);
        }
        $plant = $tracking->action($user, $plant, [
            'version' => $plant->version, 'action' => 'start_maturation', 'request_id' => (string) Str::uuid(),
            'harvest_weight_grams' => '12.30',
        ]);
        $plant = $tracking->update($user, $plant, ['version' => $plant->version, 'notes' => 'Checked']);
        $this->assertSame('12.30', $plant->events()->where('kind', 'updated')->sole()->snapshot['harvest_weight_grams']);

        $session = $this->login($user);
        $version = $this->withToken($session['token'])->getJson(self::API.'/offline-sites')->assertOk()->json('data.version');
        $events = $this->getJson(self::API."/offline-plants/{$plant->id}/history?version=$version&plant_version={$plant->version}")
            ->assertOk()->json('data.events');
        $actions = collect($events)->pluck('action.weightGrams', 'action.kind');
        $this->assertSame(['updated' => null], $actions->only('updated')->all());
        $this->assertSame(['start_maturation' => '12.30'], $actions->filter()->all());
    }

    public function test_standalone_harvest_weight_requires_a_canonical_positive_string_on_a_transition(): void
    {
        $site = Site::create(['name' => 'North']);
        $strain = Strain::create(['name' => 'Example']);
        $user = User::factory()->create(['permission_grants' => ['plants.manage']]);
        $url = self::API.'/offline-plants/import';
        $input = $this->plantPreview($user, $strain, ['type' => 'site', 'id' => $site->id, 'name' => $site->name],
            ['planned', 'maturation']);
        $stamp = $this->postJson($url, $input)->assertOk()->json('data.stamp');
        $confirm = [...$input, 'stamp' => $stamp, 'preview' => false];
        $event = fn ($row) => ['id' => (string) Str::uuid(), 'occurredAt' => 1767398400123, 'recordedAt' => 1767398400123, ...$row];
        $first = $event(['stage' => 'planned']);
        $stage = $event(['stage' => 'maturation']);
        $weight = ['weightGrams' => '12.30'];
        $this->postJson($url, [...$confirm, 'events' => [$first + $weight, $stage]])->assertUnprocessable();
        $this->postJson($url, [...$confirm, 'events' => [$first, $stage, $event(['comment' => 'Note'] + $weight)]])->assertUnprocessable();
        $this->postJson($url, [...$confirm, 'events' => [$first, $stage + ['extra' => '12.30']]])->assertUnprocessable();
        foreach ([null, 1, 0.1, '0.00', '-0.01', '1', '1.2', '1.234', '00.15', '1,25', '10000000000.00', ' 1.00 ', '1e2'] as $value) {
            $this->postJson($url, [...$confirm, 'events' => [$first, $stage + ['weightGrams' => $value]]])->assertUnprocessable();
        }
        $this->assertDatabaseCount('plants', 0);
        $this->assertDatabaseCount('plant_events', 0);
    }

    public function test_plant_photos_are_bound_to_the_preview_and_note_and_saved_exactly_once(): void
    {
        $disk = Storage::fake('documents');
        config(['documents.disk' => 'documents']);
        $site = Site::create(['name' => 'North']);
        $strain = Strain::create(['name' => 'Example']);
        $user = User::factory()->create(['permission_grants' => ['plants.manage']]);
        $url = self::API.'/offline-plants/import';
        $input = $this->plantPreview($user, $strain, ['type' => 'site', 'id' => $site->id, 'name' => 'North']);
        $png = base64_decode('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+j0wAAAABJRU5ErkJggg==', true);
        $event = fn ($row) => ['id' => (string) Str::uuid(), 'occurredAt' => 1767398400123, 'recordedAt' => 1767398400123, ...$row];
        $events = [$event(['stage' => 'planned']), $event(['comment' => 'Photo'])];
        $note = $events[1]['id'];
        $input['files'] = [['eventId' => $note, 'size' => strlen($png), 'mediaType' => 'image/png', 'sha256' => hash('sha256', $png)]];
        $stamp = $this->postJson($url, $input)->assertOk()->assertJsonPath('data.files', 1)->json('data.stamp');
        $this->postJson($url, [...$input, 'files' => array_fill(0, 5, $input['files'][0])])->assertUnprocessable();
        $confirm = [...$input, 'preview' => false, 'events' => $events, 'stamp' => $stamp];
        $send = fn ($payload, $bytes) => $this->post($url, [
            'payload' => json_encode($payload, JSON_THROW_ON_ERROR),
            'photos' => [$note => UploadedFile::fake()->createWithContent('sample.png', $bytes)],
        ], ['Accept' => 'application/json']);
        $this->postJson($url, $confirm)->assertUnprocessable();
        $send($input, $png)->assertUnprocessable();
        $send($confirm, $png.'x')->assertUnprocessable();
        $send([...$confirm, 'stamp' => str_repeat('0', 64)], $png)->assertConflict();
        $send([...$confirm, 'events' => [$events[0]]], $png)->assertUnprocessable();
        $this->assertSame([], $disk->allFiles());
        $this->assertDatabaseCount('plants', 0);
        $this->assertDatabaseCount('documents', 0);
        $send($confirm, $png)->assertCreated();
        $send($confirm, $png)->assertCreated();
        $this->assertCount(1, $disk->allFiles());
        $plant = Plant::findOrFail($input['source_id']);
        $doc = $plant->events()->whereKey($note)->sole()->documents()->sole();
        $this->assertSame($png, $disk->get($doc->path));
        $this->assertSame('private', $disk->getVisibility($doc->path));
        $this->assertSame($site->id, $doc->site_id);
        $this->assertDatabaseCount('documents', 1);
        $this->assertDatabaseCount('plant_event_documents', 1);
        $this->assertDatabaseCount('plant_events', 2);
        $this->getJson(self::API."/offline-plants/{$plant->id}/history?version={$input['version']}&plant_version=2")
            ->assertOk()->assertJsonPath('data.files.0.file.sha256', hash('sha256', $png))
            ->assertJsonPath('data.files.0.eventIds', [$note])->assertJsonPath('data.files.0.gallery', false);
        $user->forceFill(['permission_grants' => []])->save();
        $send($confirm, $png)->assertForbidden();
        $this->assertCount(1, $disk->allFiles());
    }

    public function test_plant_files_require_both_visible_events_and_visible_documents_without_duplicate_gallery_images(): void
    {
        Storage::fake('documents');
        config(['documents.disk' => 'documents']);
        $site = Site::create(['name' => 'North']);
        $private = Site::create(['name' => 'South']);
        $strain = Strain::create(['name' => 'Example']);
        $admin = User::factory()->create(['permission_role_ids' => [AccessProfileSeeder::defaultProfile('administrator')->id]]);
        $plant = app(PlantTracking::class)->create($admin, [
            'strain_id' => $strain->id, 'name' => 'A', 'request_id' => (string) Str::uuid(),
            'location' => ['type' => 'site', 'id' => $site->id],
        ]);
        $png = base64_decode('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+j0wAAAABJRU5ErkJggg==', true);
        $upload = fn ($site, $name, $bytes) => app(DocumentLibrary::class)->upload($admin, [
            'title' => $name, 'subject' => ['type' => 'site', 'id' => $site->id],
        ], UploadedFile::fake()->createWithContent($name, $bytes));
        $image = $upload($site, 'photo.png', $png);
        $pdf = $upload($site, 'notice.pdf', "%PDF-1.4\n%%EOF");
        $text = $upload($site, 'text.txt', 'Local');
        $hidden = $upload($private, 'secret.png', $png);
        $archived = $upload($site, 'archived.png', $png);
        $archived->update(['is_archived' => true]);
        $plant->photos()->attach([$image->id, $hidden->id, $archived->id]);
        $event = $plant->events()->sole();
        $event->documents()->attach([$image->id, $hidden->id, $pdf->id, $text->id]);
        $manager = User::factory()->create(['permission_grants' => ['plants.manage'], 'location_access' => [['type' => 'site', 'id' => $site->id]]]);
        $this->withToken($this->login($manager)['token']);
        $version = $this->getJson(self::API.'/offline-sites')->assertOk()->json('data.version');
        $url = self::API."/offline-plants/{$plant->id}/history?version=$version&plant_version={$plant->version}";
        $page = $this->getJson($url)->assertOk()->assertJsonCount(2, 'data.files')->assertJsonPath('data.excluded', 1);
        $files = collect($page->json('data.files'))->keyBy('file.id');
        $this->assertSame([$event->id], $files[$image->id]['eventIds']);
        $this->assertTrue($files[$image->id]['gallery']);
        $this->assertFalse($files[$pdf->id]['gallery']);
        $this->assertStringNotContainsString('secret.png', $page->getContent());
        $this->assertStringNotContainsString('archived.png', $page->getContent());
        $this->assertStringNotContainsString($pdf->path, $page->getContent());
        $this->getJson(self::API.'/offline-files/'.$hidden->id)->assertNotFound();
        $event->update(['snapshot' => ['location' => ['type' => 'site', 'site' => ['id' => $private->id]]]]);
        $this->getJson($url)->assertOk()->assertJsonCount(1, 'data.files')->assertJsonPath('data.files.0.eventIds', [])
            ->assertJsonPath('data.files.0.file.id', $image->id)->assertJsonPath('data.excluded', 0);
    }

    public function test_standalone_plant_rechecks_cycle_and_imports_the_entire_history_in_order(): void
    {
        $site = Site::create(['name' => 'North']);
        $strain = Strain::create(['name' => 'Example']);
        $user = User::factory()->create(['permission_grants' => ['plants.manage']]);
        $url = self::API.'/offline-plants/import';
        $input = $this->plantPreview($user, $strain, ['type' => 'site', 'id' => $site->id, 'name' => $site->name],
            ['planned', 'cutting', 'growth']);
        $id = $input['source_id'];
        $events = [];
        for ($i = 0; $i < 500; $i++) {
            $events[] = ['id' => (string) Str::uuid(), 'occurredAt' => 1767398400000 + $i, 'recordedAt' => 1767398400000 + $i,
                ...($i < 3 ? ['stage' => $input['phases'][$i]] : ['comment' => "Note $i"])];
        }
        $stamp = $this->postJson($url, $input)->assertOk()->json('data.stamp');
        $confirm = [...$input, 'stamp' => $stamp, 'preview' => false, 'events' => $events];
        $strain->increment('version');
        $this->postJson($url, $confirm)->assertConflict();
        $this->assertDatabaseCount('plants', 0);
        $confirm['stamp'] = $this->postJson($url, $input)->assertOk()->json('data.stamp');
        $this->postJson($url, $confirm)->assertCreated()->assertJsonPath('data.version', 500);
        $plant = Plant::findOrFail($id);
        $this->assertTrue($plant->is_cutting);
        $this->assertSame('growth', $plant->phase);
        $this->assertSame(500, $plant->events()->count());
        $this->getJson(self::API."/offline-plants/$id/history?version={$input['version']}&plant_version=500&after=450")
            ->assertOk()->assertJsonPath('data.hasMore', false)->assertJsonPath('data.events.49.comment', 'Note 499')
            ->assertJsonPath('data.events.49.id', $events[499]['id']);
    }

    public function test_standalone_plant_refuses_empty_planned_stock_and_rolls_back_an_event_collision(): void
    {
        $user = User::factory()->create(['permission_grants' => ['plants.manage']]);
        $site = Site::create(['name' => 'South']);
        $seeds = InventoryItem::create(['name' => 'Seeds', 'type' => 'seeds', 'unit' => 'piece']);
        $strain = Strain::create(['name' => 'Example', 'seed_inventory_item_id' => $seeds->id]);
        $url = self::API.'/offline-plants/import';
        $input = $this->plantPreview($user, $strain, ['type' => 'site', 'id' => $site->id, 'name' => $site->name]);
        $this->postJson($url, $input)->assertUnprocessable()->assertJsonPath('error.code', 'plants.errors.seedStockEmpty');
        $seeds->forceFill(['total_units' => 1000])->save();
        $events = [['id' => (string) Str::uuid(), 'stage' => 'planned', 'occurredAt' => 1767398400123, 'recordedAt' => 1767398400123]];
        $confirm = function ($payload) use ($events, $url) {
            $stamp = $this->postJson($url, $payload)->assertOk()->json('data.stamp');

            return $this->postJson($url, [...$payload, 'stamp' => $stamp, 'preview' => false, 'events' => $events]);
        };
        $confirm($input)->assertCreated();
        $confirm([...$input, 'source_id' => (string) Str::uuid()])->assertConflict();
        $this->assertDatabaseCount('plants', 1);
        $this->assertDatabaseCount('plant_events', 1);
        app(PlantTracking::class)->delete($user, Plant::findOrFail($input['source_id']), 1);
        $this->postJson($url, $input)->assertOk()->assertJsonPath('data.conflict', true);
    }

    public function test_native_read_only_summary_uses_the_current_location_and_scoped_recent_activity(): void
    {
        $site = Site::create(['name' => 'North']);
        $zone = $site->rooms()->create(['name' => 'Studio'])->zones()->create(['name' => 'Window']);
        $private = Site::create(['name' => 'Private']);
        $strain = Strain::create(['name' => 'Sample', 'classification' => 'hybrid', 'is_f1' => true,
            'is_triploid' => false, 'seed_type' => 'regular', 'notes' => 'Private notes',
            'lineage' => 'A × B', 'theoretical_yield' => '450.50', 'cbd' => '5%']);
        Strain::create(['name' => 'Unused']);
        Strain::create(['name' => 'Private archived', 'is_archived' => true]);
        $zone->room->zones()->create(['name' => 'Private sibling']);
        $owner = User::factory()->create(['permission_grants' => ['plants.manage']]);
        $plant = app(PlantTracking::class)->create($owner, [
            'strain_id' => $strain->id, 'name' => 'A', 'request_id' => (string) Str::uuid(),
            'location' => ['type' => 'zone', 'id' => $zone->id],
        ]);
        $start = now()->startOfSecond();
        $plant->forceFill(['phase' => 'growth', 'phase_started_at' => $start, 'phase_due_at' => $start->copy()->addWeek()])->save();
        foreach (range(2, 6) as $n) {
            $plant->events()->create([
                'plant_version' => $n, 'kind' => 'maintained', 'from_phase' => 'growth', 'to_phase' => 'growth',
                'occurred_at' => $start->copy()->addSeconds($n), 'recorded_at' => $start, 'actor_uuid' => $owner->uuid,
                'snapshot' => ['location' => $plant->locationDetails(),
                    'previous_location' => $n === 6 ? ['site' => ['id' => $private->id]] : null],
                'comment' => 'Private event', 'fields' => [],
            ]);
        }
        $reader = User::factory()->create(['location_access' => [['type' => 'zone', 'id' => $zone->id]]]);
        $version = $this->withToken($this->login($reader)['token'])->getJson(self::API.'/offline-sites')->assertOk()->json('data.version');
        $url = self::API.'/offline-plants?version='.$version;
        $result = $this->getJson($url)->assertOk()->assertJsonPath('data.plants.0.location', ['North', 'Studio', 'Window'])
            ->assertJsonPath('data.plants.0.strain', 'Sample')->assertJsonPath('data.plants.0.canCopy', false)
            ->assertJsonPath('data.plants.0.canMaintain', false)->assertJsonPath('data.plants.0.canWater', false)
            ->assertJsonPath('data.plants.0.wateringDue', false)
            ->assertJsonPath('data.plants.0.nextWithProducts', null)
            ->assertJsonPath('data.plants.0.summary.nextAction', [
                'id' => 'repot_flowering', 'name' => null, 'target' => 'flowering',
                'targetName' => null, 'requiresHarvestWeight' => false,
            ])
            ->assertJsonPath('data.plants.0.locationId', $zone->id)->assertJsonPath('data.plants.0.strainId', $strain->id)
            ->assertJsonPath('data.creation', ['locations' => [], 'strains' => []])
            ->assertJsonCount(1, 'data.directory.locations')->assertJsonPath('data.directory.locations.0.id', $zone->id)
            ->assertJsonPath('data.directory.locations.0.name', 'North › Studio › Window')
            ->assertJsonCount(2, 'data.directory.strains')->assertJsonPath('data.directory.strains.1.name', 'Unused')
            ->assertJsonPath('data.directory.strains.0.yieldPerM2', '450.50')
            ->assertJsonPath('data.directory.strains.0.lineage', 'A × B')
            ->assertJsonPath('data.plants.0.summary.classification', 'hybrid')
            ->assertJsonPath('data.plants.0.summary.f1', true)->assertJsonPath('data.plants.0.summary.triploid', false)
            ->assertJsonPath('data.plants.0.summary.seedType', 'regular')
            ->assertJsonPath('data.plants.0.summary.startedAt', $start->getTimestampMs())
            ->assertJsonPath('data.plants.0.summary.dueAt', $start->copy()->addWeek()->getTimestampMs());
        $this->assertSame([5000, 4000, 3000], array_map(fn ($at) => $at - $start->getTimestampMs(), $result->json('data.plants.0.summary.recent.*.at')));
        $this->assertStringNotContainsString('Private', $result->getContent());
        $this->getJson($url.'&check=1')->assertOk()->assertJsonMissingPath('data.plants');
        $reader->forceFill(['location_access' => []])->save();
        $this->getJson($url)->assertConflict();
    }

    public function test_native_catalog_pages_include_later_sites_choices_and_plants_and_recheck_access(): void
    {
        $sites = collect(range(1, 51))->map(fn ($n) => Site::create(['name' => sprintf('Site %02d', $n)]));
        $last = $sites->last();
        foreach (range(1, 50) as $n) {
            $last->rooms()->create(['name' => sprintf('Room %02d', $n), 'code' => 'R'.$n]);
        }
        $strains = collect(range(1, 101))->map(fn ($n) => Strain::create(['name' => sprintf('S%03d', $n)]));
        $user = User::factory()->create(['permission_grants' => ['plants.manage']]);
        $plant = app(PlantTracking::class)->create($user, [
            'strain_id' => $strains->last()->id, 'name' => 'Same name', 'request_id' => (string) Str::uuid(),
            'location' => ['type' => 'site', 'id' => $last->id],
        ]);
        foreach (range(1, 100) as $n) {
            $plant->replicate()->forceFill(['creation_key' => (string) Str::uuid()])->save();
        }
        $session = $this->login($user);
        $url = self::API.'/offline-sites';
        $first = $this->withToken($session['token'])->getJson($url)->assertOk()
            ->assertJsonCount(50, 'data.sites')->assertJsonPath('data.nextPage', 2)->json('data');
        $version = $first['version'];
        $this->getJson($url.'?page=2')->assertUnprocessable();
        $this->getJson($url.'?page=0')->assertUnprocessable();
        $this->getJson($url.'?page=2&version='.$version)->assertOk()
            ->assertJsonPath('data.sites.0.id', $last->id)->assertJsonPath('data.journalSiteIds', [$last->id])
            ->assertJsonPath('data.nextPage', null)->assertJsonPath('data.version', $version);

        $catalog = self::API.'/offline-plants?version='.$version;
        $firstIds = $this->getJson($catalog)->assertOk()->assertJsonCount(100, 'data.plants')
            ->assertJsonPath('data.nextPage', 2)->json('data.plants.*.id');
        $next = $this->getJson($catalog.'&page=2')->assertOk()->assertJsonCount(1, 'data.plants')
            ->assertJsonPath('data.nextPage', null)->assertJsonPath('data.creation.strains.0.id', $strains->last()->id)
            ->assertJsonPath('data.directory.locations.0.name', 'Site 51 › Room 50')
            ->assertJsonPath('data.directory.locations.0.code', 'R50')
            ->assertJsonMissingPath('data.creation.locations.0.code')
            ->assertJsonPath('data.directory.strains.0.id', $strains->last()->id)
            ->assertJsonPath('data.creation.locations.0.name', 'Site 51 › Room 50')->json('data');
        $this->assertNotContains($next['plants'][0]['id'], $firstIds);
        $this->postJson(self::API.'/offline-plants/import', [
            'device_id' => $session['deviceId'], 'account_id' => $user->uuid, 'version' => $version, 'source_id' => (string) Str::uuid(),
            'name' => 'Copy', 'location' => $next['creation']['locations'][0], 'strain' => $next['creation']['strains'][0],
            'preview' => true, 'events' => [], 'phases' => ['planned'],
        ])->assertOk();
        $user->forceFill(['location_access' => [['type' => 'site', 'id' => $sites->first()->id]]])->save();
        $this->getJson($catalog.'&page=2')->assertConflict();
        $this->getJson($url.'?page=2&version='.$version)->assertConflict();
        $new = $this->getJson($url)->assertOk()->json('data.version');
        $this->getJson(self::API.'/offline-plants?version='.$new)->assertOk()->assertJsonCount(0, 'data.plants');
    }

    public function test_native_stock_pages_continue_after_the_last_balance_and_respect_new_grants(): void
    {
        $item = InventoryItem::create(['name' => 'Supply', 'unit' => 'piece']);
        foreach (range(1, 102) as $n) {
            $bin = StorageLocation::create(['name' => sprintf('Bin %03d', $n)]);
            if ($n < 102) {
                InventoryBalance::create(['inventory_item_id' => $item->id, 'storage_location_id' => $bin->id, 'quantity_units' => 1000]);
            }
        }
        $user = User::factory()->create(['permission_grants' => ['inventory.manage']]);
        $version = $this->withToken($this->login($user)['token'])->getJson(self::API.'/offline-sites')->assertOk()->json('data.version');
        $url = self::API.'/offline-stock?version='.$version;
        $this->getJson($url)->assertOk()->assertJsonCount(100, 'data.balances')->assertJsonPath('data.nextPage', 2);
        $this->getJson($url.'&page=2')->assertOk()->assertJsonPath('data.balances.0.location', 'Bin 101')
            ->assertJsonCount(2, 'data.importLocations')->assertJsonPath('data.nextPage', null);
        $user->forceFill(['inventory_location_access' => [$bin->id]])->save();
        $this->getJson($url.'&page=2')->assertConflict();
    }

    public function test_plant_transfer_pages_return_only_current_values_and_recheck_the_device_scope(): void
    {
        $site = Site::create(['name' => 'North']);
        $zone = $site->rooms()->create(['name' => 'One'])->zones()->create(['name' => 'Two']);
        $admin = User::factory()->create(['permission_role_ids' => [AccessProfileSeeder::defaultProfile('administrator')->id]]);
        $strain = Strain::create(['name' => 'Example', 'notes' => 'Private strain notes']);
        $plant = app(PlantTracking::class)->create($admin, [
            'strain_id' => $strain->id, 'name' => 'A', 'request_id' => (string) Str::uuid(),
            'location' => ['type' => 'zone', 'id' => $zone->id],
        ]);
        $time = now()->subHour()->startOfSecond();
        $location = $plant->locationDetails();
        foreach (range(2, 52) as $n) {
            $event = $plant->events()->create([
                'plant_version' => $n, 'kind' => 'watered', 'from_phase' => $plant->phase, 'to_phase' => $plant->phase,
                'occurred_at' => $time, 'recorded_at' => now(), 'actor_uuid' => $admin->uuid,
                'snapshot' => [
                    'location' => $location, 'notes' => 'Private location',
                    'previous_location' => $n === 2 ? ['zone' => ['id' => (string) Str::uuid()]] : null,
                    'watering' => ['with_products' => true],
                ],
                'comment' => $n === 2 ? 'Private event' : 'Original', 'fields' => [],
            ]);
        }
        $event->revisions()->create([
            'actor_uuid' => $admin->uuid, 'plant_version' => 53, 'reason' => 'Private reason', 'previous' => [],
            'corrected' => ['comment' => 'Corrected', 'watering' => ['water_liters' => '1.25', 'with_products' => false]],
            'recorded_at' => now(),
        ]);
        $plant->update(['version' => 53]);
        $manager = User::factory()->create(['permission_grants' => ['plants.manage'], 'location_access' => [['type' => 'zone', 'id' => $zone->id]]]);
        $headers = ['Authorization' => 'Bearer '.$this->login($manager)['token']];
        $version = $this->getJson(self::API.'/offline-sites', $headers)->assertOk()->json('data.version');
        $url = self::API.'/offline-plants?version='.$version;
        $this->getJson($url, $headers)->assertOk()->assertJsonPath('data.plants.0.canCopy', true);
        $url = self::API.'/offline-plants/'.$plant->id.'/history?version='.$version;
        $this->getJson($url.'&plant_version=51', $headers)->assertConflict();
        $first = $this->getJson($url.'&plant_version=53', $headers)->assertOk()
            ->assertJsonPath('data.plant.siteId', $site->id)->assertJsonPath('data.plant.strain', 'Example')
            ->assertJsonCount(50, 'data.events')->assertJsonPath('data.events.0.action.changedStage', true)
            ->assertJsonPath('data.events.49.version', 51)->assertJsonPath('data.hasMore', true);
        $next = $url.'&plant_version=53&after=51';
        $last = $this->getJson($next, $headers)->assertOk()->assertJsonPath('data.hasMore', false)
            ->assertJsonCount(1, 'data.events')->assertJsonPath('data.events.0.id', $event->id)
            ->assertJsonPath('data.events.0.comment', 'Corrected')->assertJsonPath('data.events.0.action.liters', '1.25')
            ->assertJsonPath('data.events.0.occurredAt', $time->getTimestampMs())->assertJsonPath('data.events.0.action.withFertilizer', false);
        foreach ([$first, $last] as $page) {
            $this->assertStringContainsString('no-store', $page->headers->get('Cache-Control'));
            $this->assertStringNotContainsString('Private', $page->getContent());
            $this->assertStringNotContainsString($admin->uuid, $page->getContent());
        }
        $manager->forceFill(['location_access' => [['type' => 'site', 'id' => Site::create(['name' => 'Other'])->id]]])->save();
        $this->getJson($next, $headers)->assertConflict();
        $changed = $this->getJson(self::API.'/offline-sites', $headers)->assertOk()->json('data.version');
        $this->getJson(str_replace($version, $changed, $next), $headers)->assertNotFound();
        $reader = User::factory()->create();
        $this->getJson($next, ['Authorization' => 'Bearer '.$this->login($reader)['token']])->assertForbidden();
    }

    public function test_two_devices_must_resolve_a_stock_change_and_only_the_original_request_can_be_replayed(): void
    {
        $location = StorageLocation::create(['name' => 'Storage']);
        $item = InventoryItem::create(['name' => 'Roll', 'unit' => 'm']);
        $item->forceFill(['total_units' => 1500])->save();
        $balance = InventoryBalance::create(['inventory_item_id' => $item->id, 'storage_location_id' => $location->id, 'quantity_units' => 1500]);
        $actor = User::factory()->create(['permission_grants' => ['inventory.manage']]);
        $first = $this->login($actor);
        $second = $this->login($actor);
        $url = self::API.'/offline-stock/'.$item->id;
        $input = [
            'kind' => 'issue', 'source' => ['id' => $location->id], 'quantity' => '1.250', 'version' => 1,
            'account_id' => $actor->uuid, 'device_id' => $first['deviceId'], 'request_id' => (string) Str::uuid(),
        ];
        $other = [...$input, 'device_id' => $second['deviceId'], 'request_id' => (string) Str::uuid()];
        $this->withToken($first['token'])->postJson($url, $other)->assertForbidden();
        $id = $this->postJson($url, $input)->assertOk()->assertJsonPath('data.requestId', $input['request_id'])->json('data.id');
        $this->withToken($second['token'])->postJson($url, $other)->assertConflict()->assertJsonPath('error.code', 'inventory.errors.conflict');
        $this->postJson($url, [...$other, 'version' => 2])->assertConflict()->assertJsonPath('error.code', 'inventory.errors.insufficientStock');
        $this->postJson($url, [...$other, 'version' => 2, 'quantity' => '0.25'])->assertOk();
        $this->withToken($first['token'])->postJson($url, $input)->assertOk()->assertJsonPath('data.id', $id);
        $this->postJson($url, [...$input, 'quantity' => '1'])->assertConflict()->assertJsonPath('error.code', 'inventory.errors.requestConflict');
        $this->assertSame(0, $balance->fresh()->quantity_units);
        $this->assertSame(0, $item->fresh()->total_units);
        $this->assertDatabaseCount('inventory_movements', 2);
    }

    public function test_stock_ledger_projects_one_location_and_refuses_stale_or_partial_history(): void
    {
        $actor = User::factory()->create(['permission_grants' => ['inventory.manage']]);
        $item = InventoryItem::create(['name' => 'Roll', 'unit' => 'm']);
        $a = StorageLocation::create(['name' => 'A']);
        $b = StorageLocation::create(['name' => 'B']);
        $record = function (string $kind, string $quantity, ?StorageLocation $from, StorageLocation $to) use ($actor, $item) {
            app(Inventory::class)->record($actor, $item, [
                'version' => $item->refresh()->version, 'kind' => $kind, 'quantity' => $quantity,
                'source' => $from ? ['id' => $from->id] : null, 'destination' => ['id' => $to->id],
                'request_id' => (string) Str::uuid(), 'reason' => 'Private',
            ]);
        };
        $record('receipt', '2.375', null, $a);
        $record('transfer', '1', $a, $b);
        $record('transfer', '1', $b, $a);
        $record('count', '2', null, $a);
        $record('count', '2', null, $a);
        $session = $this->login($actor);
        $this->withToken($session['token']);
        $version = $this->getJson(self::API.'/offline-sites')->assertOk()->json('data.version');
        $list = $this->getJson(self::API.'/offline-stock?version='.$version)->assertOk()->assertJsonPath('data.ledger', true)->assertJsonPath('data.ledgerUpload', true);
        $url = fn ($index) => self::API.'/offline-stock/'.$list->json("data.balances.$index.id").'/ledger?item_version=6&version=';
        $result = $this->getJson($url(0).$version)->assertOk()->assertJsonPath('data.units', 2000)
            ->assertJsonPath('data.remaining', 495)->assertJsonStructure(['data' => ['movements' => [['delta', 'time']]]]);
        $this->assertSame([2375, -1000, 1000, -375], array_column($result->json('data.movements'), 'delta'));
        $this->assertSame(['delta', 'time', 'origin'], array_keys($result->json('data.movements.0')));
        $this->assertStringNotContainsString('Private', $result->getContent());
        $this->assertSame([1000, -1000], array_column($this->getJson($url(1).$version)->assertOk()->json('data.movements'), 'delta'));
        $this->getJson(str_replace('item_version=6', 'item_version=5', $url(0)).$version)->assertConflict();
        $actor->forceFill(['inventory_location_access' => [$a->id]])->save();
        $this->getJson($url(0).$version)->assertConflict();
        $version = $this->getJson(self::API.'/offline-sites')->assertOk()->json('data.version');
        $this->getJson($url(0).$version)->assertUnprocessable();
        $this->getJson($url(1).$version)->assertNotFound();
        $this->postJson(self::API.'/offline-stock/'.$list->json('data.balances.0.id').'/ledger', [
            'device_id' => $session['deviceId'], 'account_id' => $actor->uuid, 'version' => $version, 'item_version' => 6,
            'movements' => [['id' => (string) Str::uuid(), 'delta' => 1, 'time' => 1767398400000]],
        ])->assertUnprocessable();
        $this->assertSame(2000, $item->fresh()->total_units);
        $actor->forceFill(['permission_grants' => []])->save();
        $this->getJson($url(0).$version)->assertForbidden();
    }

    public function test_independent_stock_import_previews_without_writes_and_commits_the_whole_dated_ledger_once(): void
    {
        $actor = User::factory()->create(['permission_grants' => ['inventory.manage']]);
        $bin = StorageLocation::create(['name' => 'Shelf']);
        StorageLocation::create(['name' => 'Archive', 'is_archived' => true]);
        $session = $this->login($actor);
        $version = $this->withToken($session['token'])->getJson(self::API.'/offline-sites')->assertOk()->json('data.version');
        $url = self::API.'/offline-stock';
        $this->getJson($url.'?version='.$version)->assertOk()->assertJsonCount(0, 'data.balances')
            ->assertJsonPath('data.importLocations', [['id' => $bin->id, 'name' => 'Shelf']]);
        $id = (string) Str::uuid();
        $line = ['id' => (string) Str::uuid(), 'delta' => 1350, 'time' => 1767398400123];
        $issue = ['id' => (string) Str::uuid(), 'delta' => -100, 'time' => 1767398400120];
        $input = [
            'device_id' => $session['deviceId'], 'account_id' => $actor->uuid, 'version' => $version, 'source_id' => $id,
            'name' => 'Étiquette', 'unit' => 'm', 'decimal_places' => 2, 'location_id' => $bin->id,
            'location_name' => 'Shelf', 'movements' => [$line, $issue], 'preview' => false,
        ];
        $create = $url.'/items';
        $this->postJson($create, [...$input, 'preview' => true])->assertOk()->assertJsonPath('data.available', true);
        $this->postJson($create, [...$input, 'location_name' => 'Changed'])->assertConflict();
        $this->postJson($create, [...$input, 'name' => "Broken\nname"])->assertUnprocessable();
        $this->postJson($create, [...$input, 'location_name' => "Broken\nname"])->assertUnprocessable();
        $this->postJson($create, [...$input, 'decimal_places' => 1])->assertUnprocessable();
        $this->postJson($create, [...$input, 'unit' => 'piece'])->assertUnprocessable();
        $this->postJson($create, [...$input, 'movements' => [$line, [...$issue, 'delta' => -1400]]])->assertConflict();
        $this->assertDatabaseCount('inventory_items', 0);
        $this->assertDatabaseCount('inventory_balances', 0);
        $this->assertDatabaseCount('inventory_movements', 0);

        $this->postJson($create, $input)->assertCreated()->assertJsonPath('data.balanceId', $id)
            ->assertJsonPath('data.units', 1250)->assertJsonPath('data.version', 3);
        $ledger = $this->getJson($url.'/'.$id.'/ledger?item_version=3&version='.$version)->assertOk()->json('data.movements');
        $this->assertSame([$line['time'], $issue['time']], array_column($ledger, 'time'));
        $this->assertSame([1350, -100], array_column($ledger, 'delta'));
        $this->assertDatabaseHas('inventory_items', ['name' => 'Étiquette', 'total_units' => 1250, 'decimal_places' => 2]);
        $this->postJson($create, [...$input, 'name' => 'Retry'])->assertConflict();
        $copy = [...$input, 'source_id' => (string) Str::uuid(), 'name' => 'ÉTIQUETTE', 'movements' => []];
        $this->postJson($create, [...$copy, 'preview' => true])->assertOk()->assertJsonPath('data.available', false);
        $this->postJson($create, $copy)->assertConflict();
        $this->assertDatabaseCount('inventory_items', 1);
        $this->assertDatabaseCount('inventory_movements', 2);
        $this->postJson($create, [...$copy, 'name' => 'Unused'])->assertCreated()->assertJsonPath('data.units', 0);
    }

    public function test_first_storage_and_item_are_previewed_together_and_rollback_together(): void
    {
        $actor = User::factory()->create(['permission_grants' => ['inventory.manage']]);
        $session = $this->login($actor);
        $version = $this->withToken($session['token'])->getJson(self::API.'/offline-sites')->assertOk()->json('data.version');
        $list = self::API.'/offline-stock?version='.$version;
        $url = self::API.'/offline-stock/items';
        $line = ['id' => (string) Str::uuid(), 'delta' => 1000, 'time' => 1767398400000];
        $input = [
            'device_id' => $session['deviceId'], 'account_id' => $actor->uuid, 'version' => $version,
            'source_id' => (string) Str::uuid(), 'create_location' => true, 'location_name' => 'First shelf',
            'name' => 'Clips', 'unit' => 'piece', 'decimal_places' => 0, 'movements' => [$line], 'preview' => false,
        ];
        $this->getJson($list)->assertOk()->assertJsonPath('data.canCreateFirstLocation', true);
        $this->postJson($url, [...$input, 'create_location' => false])->assertUnprocessable();
        $this->postJson($url, [...$input, 'location_id' => (string) Str::uuid()])->assertUnprocessable();
        $this->postJson($url, [...$input, 'preview' => true, 'movements' => []])->assertOk()->assertJsonPath('data.available', true);
        $this->assertDatabaseCount('storage_locations', 0);
        $this->postJson($url, [...$input, 'movements' => [[...$line, 'delta' => -1000]]])->assertConflict();
        $this->assertDatabaseCount('storage_locations', 0);
        $this->assertDatabaseCount('inventory_items', 0);
        $id = $this->postJson($url, $input)->assertCreated()->json('data.locationId');
        $this->assertDatabaseHas('storage_locations', ['id' => $id, 'name' => 'First shelf']);
        $this->assertDatabaseHas('inventory_balances', ['storage_location_id' => $id, 'quantity_units' => 1000]);
        $this->getJson($list)->assertOk()->assertJsonPath('data.canCreateFirstLocation', false);
        $this->postJson($url, [...$input, 'name' => 'Other', 'source_id' => (string) Str::uuid()])->assertConflict();
        StorageLocation::query()->whereKey($id)->update(['is_archived' => true]);
        $this->getJson($list)->assertOk()->assertJsonPath('data.canCreateFirstLocation', false);
        $this->postJson($url, [...$input, 'preview' => true])->assertConflict();
        $this->assertDatabaseCount('storage_locations', 1);
    }

    public function test_stock_item_import_requires_current_global_access_and_an_active_location(): void
    {
        $actor = User::factory()->create(['permission_grants' => ['inventory.manage']]);
        $bin = StorageLocation::create(['name' => 'Shelf']);
        $session = $this->login($actor);
        $this->withToken($session['token']);
        $version = fn () => $this->getJson(self::API.'/offline-sites')->assertOk()->json('data.version');
        $url = self::API.'/offline-stock/items';
        $input = [
            'device_id' => $session['deviceId'], 'account_id' => $actor->uuid, 'version' => $version(),
            'source_id' => (string) Str::uuid(), 'location_id' => $bin->id, 'location_name' => 'Shelf',
            'name' => 'Clips', 'unit' => 'piece', 'decimal_places' => 0, 'movements' => [], 'preview' => false,
        ];
        $this->postJson($url, [...$input, 'preview' => true])->assertOk();
        $this->postJson($url, [...$input, 'account_id' => (string) Str::uuid()])->assertForbidden();
        $bin->update(['is_archived' => true]);
        $this->postJson($url, $input)->assertConflict();
        $bin->update(['is_archived' => false]);
        $actor->forceFill(['inventory_location_access' => [$bin->id]])->save();
        $this->postJson($url, $input)->assertConflict();
        $this->getJson(self::API.'/offline-stock?version='.$version())->assertOk()->assertJsonCount(0, 'data.importLocations')->assertJsonPath('data.canCreateFirstLocation', false);
        $this->postJson($url, [...$input, 'version' => $version()])->assertForbidden();
        $this->assertDatabaseCount('inventory_items', 0);
    }

    public function test_stock_history_upload_preserves_dates_and_order_and_cannot_replay_an_issue(): void
    {
        $actor = User::factory()->create(['permission_grants' => ['inventory.manage']]);
        $item = InventoryItem::create(['name' => 'Roll', 'unit' => 'm']);
        $bin = StorageLocation::create(['name' => 'Shelf']);
        $first = app(Inventory::class)->record($actor, $item, [
            'version' => 1, 'kind' => 'receipt', 'quantity' => '2.375',
            'destination' => ['id' => $bin->id], 'request_id' => (string) Str::uuid(),
        ]);
        $id = $first->destination_balance_id;
        $url = self::API.'/offline-stock/'.$id.'/ledger';
        $session = $this->login($actor);
        $version = $this->withToken($session['token'])->getJson(self::API.'/offline-sites')->assertOk()->json('data.version');
        $issue = ['id' => (string) Str::uuid(), 'delta' => -375, 'time' => 1767398400123];
        $receipt = ['id' => (string) Str::uuid(), 'delta' => 125, 'time' => 1767398400122];
        $input = [
            'account_id' => $actor->uuid, 'device_id' => $session['deviceId'], 'version' => $version,
            'item_version' => 2, 'movements' => [$issue, $receipt],
        ];
        $this->postJson($url, [...$input, 'device_id' => (string) Str::uuid()])->assertForbidden();
        $this->postJson($url, [...$input, 'movements' => [$issue, $issue]])->assertUnprocessable();
        $this->postJson($url, [...$input, 'movements' => [$issue, [...$receipt, 'delta' => -2001]]])->assertConflict();
        $this->assertSame(2375, $item->fresh()->total_units);
        $this->assertDatabaseCount('inventory_movements', 1);
        $this->postJson($url, $input)->assertCreated()->assertExactJson(['data' => ['balanceId' => $id, 'version' => 4, 'units' => 2125]]);
        $this->postJson($url, $input)->assertConflict();
        $this->postJson($url, [...$input, 'item_version' => 4])->assertConflict();
        $rows = $this->getJson($url.'?item_version=4&version='.$version)->assertOk()
            ->assertJsonPath('data.remaining', 497)->assertJsonPath('data.units', 2125)->json('data.movements');
        $this->assertSame([2375, -375, 125], array_column($rows, 'delta'));
        $this->assertSame([$issue['time'], $receipt['time']], array_slice(array_column($rows, 'time'), 1));
        $this->assertSame(hash('sha256', $id.'/'.$issue['id']), $rows[1]['origin']);
        $this->assertSame(2125, $item->fresh()->total_units);
        $this->assertDatabaseCount('inventory_movements', 3);
    }

    public function test_stock_history_upload_checks_whole_pieces_and_current_storage_grants(): void
    {
        $bin = StorageLocation::create(['name' => 'A']);
        $other = StorageLocation::create(['name' => 'B']);
        $item = InventoryItem::create(['name' => 'Pot', 'unit' => 'piece']);
        $balance = InventoryBalance::create(['inventory_item_id' => $item->id, 'storage_location_id' => $bin->id, 'quantity_units' => 0]);
        $actor = User::factory()->create(['permission_grants' => ['inventory.manage'], 'inventory_location_access' => [$bin->id]]);
        $session = $this->login($actor);
        $url = self::API.'/offline-stock/'.$balance->id.'/ledger';
        $this->withToken($session['token']);
        $version = fn () => $this->getJson(self::API.'/offline-sites')->assertOk()->json('data.version');
        $line = ['id' => (string) Str::uuid(), 'delta' => 1000, 'time' => 1767398400000];
        $data = ['device_id' => $session['deviceId'], 'account_id' => $actor->uuid, 'version' => $version(), 'item_version' => 1, 'movements' => [$line]];
        foreach ([['delta' => 15], ['delta' => 0], ['delta' => 1.5], ['time' => 0]] as $invalid) {
            $this->postJson($url, [...$data, 'movements' => [[...$line, ...$invalid]]])->assertUnprocessable();
        }
        $actor->forceFill(['inventory_location_access' => [$other->id]])->save();
        $this->postJson($url, $data)->assertConflict();
        $this->postJson($url, [...$data, 'version' => $version()])->assertNotFound();
        $actor->forceFill(['permission_grants' => []])->save();
        $this->postJson($url, $data)->assertForbidden();
        $this->assertDatabaseCount('inventory_movements', 0);
        $this->assertSame(0, $balance->fresh()->quantity_units);
    }

    public function test_ledger_never_returns_a_truncated_or_unreconciled_balance(): void
    {
        $actor = User::factory()->create(['permission_grants' => ['inventory.manage']]);
        $item = InventoryItem::create(['name' => 'Roll', 'unit' => 'm']);
        $bin = StorageLocation::create(['name' => 'Shelf']);
        $first = app(Inventory::class)->record($actor, $item, [
            'version' => 1, 'kind' => 'receipt', 'quantity' => '0.001',
            'destination' => ['id' => $bin->id], 'request_id' => (string) Str::uuid(),
        ]);
        $balance = InventoryBalance::findOrFail($first->destination_balance_id);
        $row = fn (int $n) => array_replace($first->getAttributes(), [
            'id' => (string) Str::uuid(), 'request_id' => (string) Str::uuid(), 'version' => $n + 1,
            'destination_before' => $n - 1, 'destination_after' => $n, 'total_after' => $n,
        ]);
        foreach (array_chunk(range(2, 499), 30) as $numbers) {
            DB::table('inventory_movements')->insert(array_map($row, $numbers));
        }
        $item->forceFill(['total_units' => 499, 'version' => 500])->save();
        $session = $this->login($actor);
        $version = $this->withToken($session['token'])->getJson(self::API.'/offline-sites')->assertOk()->json('data.version');
        $ledger = self::API.'/offline-stock/'.$balance->id.'/ledger';
        $url = $ledger.'?version='.$version.'&item_version=';
        $this->getJson($url.'500')->assertUnprocessable();
        $balance->update(['quantity_units' => 499]);
        $this->getJson($url.'500')->assertOk()->assertJsonPath('data.remaining', 1);
        $args = ['device_id' => $session['deviceId'], 'account_id' => $actor->uuid, 'version' => $version, 'item_version' => 500];
        $line = fn () => ['id' => (string) Str::uuid(), 'delta' => 1, 'time' => 1767398400000];
        $this->postJson($ledger, [...$args, 'movements' => [$line(), $line()]])->assertUnprocessable();
        $this->assertSame(499, $balance->fresh()->quantity_units);
        $this->postJson($ledger, [...$args, 'movements' => [$line()]])->assertCreated();
        $this->getJson($url.'501')->assertOk()->assertJsonCount(500, 'data.movements')->assertJsonPath('data.units', 500)
            ->assertJsonPath('data.remaining', 0);
        DB::table('inventory_movements')->insert($row(501));
        $item->forceFill(['total_units' => 501, 'version' => 502])->save();
        $balance->update(['quantity_units' => 501]);
        $this->getJson($url.'502')->assertUnprocessable();
    }

    public function test_native_inventory_only_exposes_permitted_balances_and_rechecks_access_before_writing(): void
    {
        $visible = StorageLocation::create(['name' => 'Visible']);
        $hidden = StorageLocation::create(['name' => 'Hidden']);
        $item = InventoryItem::create(['name' => 'Pot', 'unit' => 'piece']);
        $item->forceFill(['total_units' => 3000])->save();
        foreach ([$visible, $hidden] as $i => $location) {
            InventoryBalance::create(['inventory_item_id' => $item->id, 'storage_location_id' => $location->id, 'quantity_units' => ($i + 1) * 1000]);
        }
        $actor = User::factory()->create(['permission_grants' => ['inventory.manage'], 'inventory_location_access' => [$visible->id]]);
        $session = $this->login($actor);
        $url = self::API.'/offline-stock';
        $this->getJson($url)->assertUnauthorized();
        $version = $this->withToken($session['token'])->getJson(self::API.'/offline-sites')->assertOk()
            ->assertJsonPath('data.stockEnabled', true)->json('data.version');
        $this->getJson($url.'?version='.$version)->assertOk()->assertJsonCount(1, 'data.balances')
            ->assertJsonPath('data.balances.0.units', 1000)->assertJsonPath('data.balances.0.locationId', $visible->id)
            ->assertJsonMissingPath('data.balances.0.total_units')->assertJsonMissing(['location' => 'Hidden']);
        $data = [
            'kind' => 'receipt', 'destination' => ['id' => $visible->id], 'version' => 1, 'quantity' => '1',
            'account_id' => $actor->uuid, 'device_id' => $session['deviceId'], 'request_id' => (string) Str::uuid(),
        ];
        $this->postJson($url.'/'.$item->id, [...$data, 'kind' => 'count'])->assertUnprocessable();
        $actor->forceFill(['inventory_location_access' => [$hidden->id]])->save();
        $this->getJson($url.'?version='.$version)->assertConflict();
        $this->postJson($url.'/'.$item->id, $data)->assertNotFound();
        $actor->forceFill(['permission_grants' => []])->save();
        $this->getJson(self::API.'/offline-sites')->assertOk()->assertJsonPath('data.stockEnabled', false);
        $this->getJson($url.'?version='.$version)->assertForbidden();
        $this->postJson($url.'/'.$item->id, $data)->assertForbidden();
        $this->assertDatabaseCount('inventory_movements', 0);
    }

    public function test_native_pairing_requires_recent_login_and_a_separate_one_time_code(): void
    {
        $user = User::factory()->create();
        $this->postJson(self::WEB.'/native-pairing')->assertUnauthorized();
        $this->actingAs($user)->postJson(self::WEB.'/native-pairing')->assertConflict();
        $this->withSession(['auth_verified_at' => now()->subMinutes(11)->timestamp])
            ->postJson(self::WEB.'/native-pairing')->assertConflict();
        $browser = $this->postJson(self::WEB.'/pairing')->assertCreated()->json('data.code');
        $this->postJson(self::API.'/redeem', ['code' => $browser, 'label' => 'Phone'])->assertUnprocessable();
        $code = $this->issue($user);
        $input = ['code' => $code, 'label' => 'Tablet'];
        $this->postJson(self::WEB.'/redeem', $input)->assertUnprocessable();
        Auth::forgetGuards();
        $this->flushSession();
        $this->postJson('http://localhost/api/v1/native/redeem', $input)->assertForbidden();
        $reply = $this->postJson(self::API.'/redeem', $input)->assertCreated()
            ->assertJsonPath('data.accountId', $user->uuid)->assertCookieMissing(config('session.cookie'));
        $this->assertStringContainsString('no-store', $reply->headers->get('Cache-Control'));
        $data = $reply->json('data');
        $this->assertDatabaseHas('mobile_devices', [
            'id' => $data['deviceId'], 'user_id' => $user->id, 'code_digest' => null,
            'native_token_digest' => hash('sha256', $data['token']),
        ]);
        $this->postJson(self::API.'/redeem', $input)->assertUnprocessable();
        $this->getJson(self::API.'/offline-sites', ['Authorization' => 'Bearer '.$data['token']])
            ->assertOk()->assertJsonPath('data.deviceId', $data['deviceId']);
        $this->actingAs($user)->getJson(self::WEB)->assertJsonPath('data.0.native', true)
            ->assertJsonPath('data.0.current', false)->assertJsonMissingPath('data.0.native_token_digest');
        $this->deleteJson(self::WEB.'/'.$data['deviceId'])->assertNoContent();
        $this->getJson(self::API.'/offline-sites', ['Authorization' => 'Bearer '.$data['token']])->assertUnauthorized();
    }

    public function test_expired_replaced_or_revoked_codes_cannot_start_a_session(): void
    {
        $user = User::factory()->create();
        $redeem = fn ($code) => $this->postJson(self::API.'/redeem', ['code' => $code, 'label' => 'Phone']);
        $first = $this->issue($user);
        $second = $this->issue($user);
        $redeem($first)->assertUnprocessable();
        $this->travel(5)->minutes();
        $redeem($second)->assertUnprocessable();
        $third = $this->issue($user);
        $user->increment('session_version');
        $redeem($third)->assertUnprocessable();
        $this->assertSame(0, DB::table('mobile_devices')->whereNotNull('paired_at')->count());
    }

    public function test_isolated_native_access_rechecks_scope_and_never_authenticates_web_routes(): void
    {
        $site = Site::create(['name' => 'Allowed']);
        Site::create(['name' => 'Private']);
        $user = User::factory()->create(['permission_role_ids' => [AccessProfileSeeder::defaultProfile('grower')->id],
            'location_access' => [['type' => 'site', 'id' => $site->id]]]);
        $data = $this->login($user);
        $headers = ['Authorization' => 'Bearer '.$data['token']];
        $this->assertGuest();
        $this->getJson(self::WEB, $headers)->assertUnauthorized();
        $this->getJson(self::API.'/offline-sites')->assertUnauthorized();
        $this->getJson('http://localhost/api/v1/native/offline-sites', $headers)->assertForbidden();
        $this->getJson(self::API.'/offline-sites', $headers)->assertOk()
            ->assertJsonCount(1, 'data.sites')->assertJsonPath('data.sites.0.id', $site->id);
        $note = [
            'site_id' => $site->id, 'account_id' => $user->uuid, 'device_id' => $data['deviceId'],
            'operation_id' => (string) Str::uuid(), 'title' => 'Note', 'body' => 'Native', 'occurred_at' => now()->toISOString(),
        ];
        $this->postJson(self::API.'/journal-notes', [...$note, 'device_id' => (string) Str::uuid()], $headers)->assertForbidden();
        $event = $this->postJson(self::API.'/journal-notes', $note, $headers)->assertCreated()->json('data.id');
        $this->postJson(self::API.'/journal-notes', $note, $headers)->assertOk()->assertJsonPath('data.id', $event);
        $user->forceFill(['location_access' => []])->save();
        $this->getJson(self::API.'/offline-sites', $headers)->assertOk()->assertJsonCount(0, 'data.sites');
        $this->postJson(self::API.'/journal-notes', $note, $headers)->assertUnprocessable();
        $this->assertDatabaseCount('mobile_journal_receipts', 1);
        $this->deleteJson(self::API.'/session', [], $headers)->assertNoContent();
        $this->getJson(self::API.'/offline-sites', $headers)->assertUnauthorized();
    }

    public function test_a_native_transfer_can_only_initialize_an_empty_server_with_current_global_access(): void
    {
        $actor = User::factory()->create(['permission_grants' => ['locations.manage']]);
        $session = $this->login($actor);
        $headers = ['Authorization' => 'Bearer '.$session['token']];
        $directory = self::API.'/offline-sites';
        $url = self::API.'/first-site';
        $version = $this->getJson($directory, $headers)->assertOk()
            ->assertJsonPath('data.canCreateFirstSite', true)->json('data.version');
        $input = [
            'name' => ' Orangerie ', 'version' => $version, 'account_id' => $actor->uuid, 'device_id' => $session['deviceId'],
        ];
        $this->postJson($url, $input)->assertUnauthorized();
        $this->postJson($url, [...$input, 'device_id' => (string) Str::uuid()], $headers)->assertForbidden();
        $this->postJson($url, [...$input, 'name' => '  '], $headers)->assertUnprocessable();
        $this->postJson($url, [...$input, 'version' => str_repeat('0', 64)], $headers)->assertConflict();
        $actor->forceFill(['permission_grants' => []])->save();
        $this->getJson($directory, $headers)->assertJsonPath('data.canCreateFirstSite', false);
        $this->postJson($url, $input, $headers)->assertForbidden();
        $actor->forceFill(['permission_grants' => ['locations.manage'], 'location_access' => []])->save();
        $this->getJson($directory, $headers)->assertJsonPath('data.canCreateFirstSite', false);
        $this->postJson($url, $input, $headers)->assertForbidden();
        $this->assertDatabaseCount('sites', 0);

        $actor->forceFill(['location_access' => null])->save();
        $id = $this->postJson($url, $input, $headers)->assertCreated()
            ->assertJsonPath('data.name', 'Orangerie')->json('data.id');
        $current = $this->getJson($directory, $headers)->assertOk()->assertJsonPath('data.canCreateFirstSite', false)
            ->assertJsonPath('data.journalSiteIds', [$id])->json('data.version');
        $this->assertNotSame($version, $current);
        $this->postJson($url, $input, $headers)->assertConflict();
        $this->postJson($url, [...$input, 'name' => 'Another', 'version' => $current], $headers)->assertConflict();
        $this->assertDatabaseCount('sites', 1);
    }

    public function test_journal_text_matches_the_native_sharing_contract(): void
    {
        $site = Site::create(['name' => 'North']);
        $user = User::factory()->create(['location_access' => [['type' => 'site', 'id' => $site->id]]]);
        $session = $this->login($user);
        $this->withToken($session['token']);
        $cases = json_decode(file_get_contents(base_path('tests/Fixtures/native/journal-text.json')), true, flags: JSON_THROW_ON_ERROR);
        foreach ($cases as $case) {
            $field = $case['field'];
            $value = str_repeat($case['text'], $case['repeat'] ?? 1);
            $payload = [
                'site_id' => $site->id, 'account_id' => $user->uuid, 'device_id' => $session['deviceId'],
                'operation_id' => (string) Str::uuid(), 'occurred_at' => now()->toISOString(),
                'title' => 'Title', 'body' => 'Body',
            ];
            $payload[$field] = $value;
            $response = $this->postJson(self::API.'/journal-notes', $payload)->assertStatus($case['status']);
            if ($case['status'] === 201) {
                $this->assertDatabaseHas('event_entries', ['id' => $response->json('data.id'), $field => $case['normalized'] ?? $value]);
            } else {
                $response->assertJsonValidationErrors($field);
                $this->assertDatabaseMissing('mobile_journal_receipts', ['operation_id' => $payload['operation_id']]);
            }
        }
    }

    public function test_journal_import_is_scoped_atomic_and_reuses_receipts_across_single_and_batch_uploads(): void
    {
        $site = Site::create(['name' => 'North']);
        $hidden = Site::create(['name' => 'Private']);
        $actor = User::factory()->create(['location_access' => [['type' => 'site', 'id' => $site->id]]]);
        $session = $this->login($actor);
        $headers = ['Authorization' => 'Bearer '.$session['token']];
        $version = $this->getJson(self::API.'/offline-sites', $headers)
            ->assertJsonPath('data.journalBatchSize', 50)->json('data.version');
        $url = self::API.'/journal-notes/batch';
        $notes = array_map(fn (int $i) => [
            'title' => 'Visit '.$i, 'body' => 'Note '.$i,
            'occurred_at' => '2026-03-03T11:00:00.123Z', 'operation_id' => (string) Str::uuid(),
        ], range(1, 51));
        $input = [
            'account_id' => $actor->uuid, 'device_id' => $session['deviceId'],
            'site_id' => $site->id, 'version' => $version, 'notes' => array_slice($notes, 0, 50),
        ];
        $this->postJson($url, $input)->assertUnauthorized();
        $this->postJson($url, [...$input, 'site_id' => $hidden->id], $headers)->assertForbidden();
        $this->postJson($url, [...$input, 'version' => str_repeat('0', 64)], $headers)->assertConflict();
        $this->postJson($url, [...$input, 'notes' => $notes], $headers)->assertUnprocessable();
        $this->postJson($url, [...$input, 'notes' => [$notes[0], $notes[0]]], $headers)->assertUnprocessable();
        $this->postJson($url, [...$input, 'notes' => [[...$notes[0], 'site_id' => $hidden->id]]], $headers)->assertUnprocessable();
        $this->postJson($url, [...$input, 'notes' => [$notes[0], [...$notes[1], 'body' => "A\0B"]]], $headers)
            ->assertUnprocessable()->assertJsonValidationErrors('notes.1.body');
        $this->assertDatabaseCount('event_entries', 0);

        $ids = $this->postJson($url, $input, $headers)->assertCreated()->assertJsonCount(50, 'data')->json('data');
        $this->assertCount(50, array_unique($ids));
        $this->postJson($url, $input, $headers)->assertOk()->assertExactJson(['data' => $ids]);
        $this->postJson(self::API.'/journal-notes', [...$notes[0], ...array_diff_key($input, ['notes' => true])], $headers)
            ->assertOk()->assertJsonPath('data.id', $ids[0]);
        $conflict = [...$notes[0], 'body' => 'Changed'];
        $this->postJson($url, [...$input, 'notes' => [$notes[50], $conflict]], $headers)
            ->assertConflict()->assertJsonPath('error.code', 'offlineSites.operationConflict');
        $this->assertDatabaseCount('event_entries', 50);
        $this->assertDatabaseCount('mobile_journal_receipts', 50);
        $this->postJson($url, [...$input, 'notes' => [$notes[50], $notes[49]]], $headers)
            ->assertCreated()->assertJsonPath('data.1', $ids[49]);
        $this->assertDatabaseCount('event_entries', 51);
        $actor->forceFill(['location_access' => []])->save();
        $this->postJson($url, $input, $headers)->assertForbidden();
    }

    public function test_journal_transfer_pages_check_each_site_and_never_reuse_stale_access(): void
    {
        $site = Site::create(['name' => 'North']);
        $other = Site::create(['name' => 'Private']);
        $author = User::factory()->create();
        $reader = User::factory()->create(['location_access' => [['type' => 'site', 'id' => $site->id]]]);
        app(LocationAccess::class)->run($author, function () use ($author, $site, $other) {
            foreach (range(0, 51) as $i) {
                app(EventJournal::class)->save($author, [
                    'title' => 'Entry '.$i, 'body' => 'Text', 'category' => 'note', 'severity' => 'info',
                    'occurred_at' => now()->toISOString(), 'subject' => ['type' => 'site', 'id' => $i === 0 ? $other->id : $site->id],
                ]);
            }
        });
        $headers = ['Authorization' => 'Bearer '.$this->login($reader)['token']];
        $version = $this->getJson(self::API.'/offline-sites', $headers)->assertOk()->json('data.version');
        $url = self::API.'/journal-notes?site_id='.$site->id.'&version=';
        $this->getJson($url.$version)->assertUnauthorized();
        $this->getJson($url.str_repeat('a', 64), $headers)->assertConflict();
        $this->getJson($url.$version.'&after=bad', $headers)->assertUnprocessable();
        $this->getJson(self::API.'/journal-notes?site_id='.$other->id.'&version='.$version, $headers)->assertForbidden();
        $first = $this->getJson($url.$version, $headers)->assertOk()->assertJsonCount(50, 'data.notes')
            ->assertJsonPath('data.hasMore', true)->json('data.notes');
        $next = $url.$version.'&after='.$first[49]['id'];
        $last = $this->getJson($next, $headers)->assertOk()->assertJsonCount(1, 'data.notes')
            ->assertJsonPath('data.hasMore', false)->json('data.notes');
        $rows = [...$first, ...$last];
        $this->assertSame([$site->id], array_unique(array_column($rows, 'site_id')));
        $this->assertCount(51, array_unique(array_column($rows, 'id')));
        $reader->forceFill(['location_access' => []])->save();
        $this->getJson($next, $headers)->assertForbidden();
    }

    public function test_native_password_login_respects_existing_rules_and_expiry(): void
    {
        $user = User::factory()->unverified()->create(['email_activation_required' => true]);
        $payload = ['email' => $user->email, 'password' => 'password', 'label' => 'Desktop'];
        $url = self::API.'/login';
        $this->postJson('http://localhost/api/v1/native/login', $payload)->assertForbidden();
        $this->postJson($url.'?label=unexpected', $payload)->assertBadRequest();
        $this->postJson($url, $payload)->assertForbidden()->assertJsonPath('error.code', 'accountActivation.required');
        $user->forceFill(['email_verified_at' => now()])->save();
        config(['auth.local_enabled' => false]);
        $this->postJson($url, $payload)->assertForbidden()->assertJsonPath('error.code', 'auth.errors.localDisabled');
        config(['auth.local_enabled' => true]);
        $this->postJson($url, [...$payload, 'password' => 'incorrect'])->assertUnprocessable();
        $this->assertDatabaseCount('mobile_devices', 0);
        $token = $this->login($user)['token'];
        $this->assertGuest();
        $this->getJson(self::API.'/offline-sites?token='.$token)->assertUnauthorized();
        foreach (['Basic Bearer '.$token, 'Bearer '.$token.', Bearer '.$token] as $header) {
            $this->getJson(self::API.'/offline-sites', ['Authorization' => $header])->assertUnauthorized();
        }
        $this->travel(30)->days();
        $this->getJson(self::API.'/offline-sites', ['Authorization' => 'Bearer '.$token])->assertUnauthorized();
        $fresh = $this->login($user);
        $user->increment('session_version');
        $this->getJson(self::API.'/offline-sites', ['Authorization' => 'Bearer '.$fresh['token']])->assertUnauthorized();
        $this->actingAs($user->refresh())->getJson(self::API.'/offline-sites')->assertUnauthorized();
    }
}
