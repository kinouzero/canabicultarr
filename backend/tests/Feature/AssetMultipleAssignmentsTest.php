<?php

namespace Tests\Feature;

use App\Models\Asset;
use App\Models\AssetContext;
use App\Models\DeviceCommand;
use App\Models\Measurement;
use App\Models\MeasurementType;
use App\Models\Room;
use App\Models\Sensor;
use App\Models\Site;
use App\Models\Strain;
use App\Models\User;
use App\Models\Zone;
use App\Services\AssetAdministration;
use App\Services\DocumentLibrary;
use App\Services\EventContext;
use App\Services\EventJournal;
use App\Services\HttpMeasurementIngestion;
use App\Services\HttpSourceAdministration;
use App\Services\LocationAccess;
use App\Services\PlantTracking;
use App\Services\SensorAdministration;
use App\Services\SourceDiagnostics;
use Database\Seeders\AccessProfileSeeder;
use Illuminate\Auth\AuthenticationException;
use Illuminate\Foundation\Testing\RefreshDatabase;
use Illuminate\Http\UploadedFile;
use Illuminate\Support\Facades\Auth;
use Illuminate\Support\Facades\Cache;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Storage;
use Illuminate\Support\Str;
use Tests\TestCase;

class AssetMultipleAssignmentsTest extends TestCase
{
    use RefreshDatabase;

    private User $admin;

    private Site $site;

    private Room $room;

    private Zone $zone;

    protected function setUp(): void
    {
        parent::setUp();
        Cache::flush();
        $this->travelTo(now()->startOfSecond());
        $this->admin = User::factory()->create(['permission_role_ids' => [AccessProfileSeeder::defaultProfile('administrator')->id]]);
        $this->site = Site::create(['name' => 'First site']);
        $this->room = $this->site->rooms()->create(['name' => 'First room']);
        $this->zone = $this->room->zones()->create(['name' => 'First zone']);
    }

    private function placement(string $type = 'zone', ?string $id = null): array
    {
        return ['type' => $type, 'id' => $id ?? $this->zone->id];
    }

    private function hardware(array $locations): Asset
    {
        return app(AssetAdministration::class)->save($this->admin, ['name' => 'Shared hardware', 'locations' => $locations]);
    }

    private function sensor(Asset $asset): Sensor
    {
        $type = MeasurementType::create(['name' => 'Temperature', 'code' => 'multi-'.bin2hex(random_bytes(4)), 'unit' => '°C']);
        $sensor = new Sensor(['name' => 'Inherited channel', 'channel_key' => 'probe']);
        $sensor->device()->associate($asset);
        $sensor->measurementType()->associate($type);
        $sensor->save();

        return $sensor;
    }

    public function test_location_changes_only_touch_its_direct_assignments_and_require_both_permissions(): void
    {
        $asset = $this->hardware([$this->placement()]);
        $path = '/api/v1/sites/'.$this->site->id;
        $changes = fn ($attach) => ['device_changes' => [['id' => $asset->id, 'attached' => $attach]]];
        $filter = '/api/v1/assets?location_type=site&location_id='.$this->site->id;
        $this->actingAs($this->admin)->getJson($filter)->assertOk()->assertJsonCount(0, 'data');
        $this->patchJson($path, $changes(true))->assertOk();
        $this->getJson($filter)->assertOk()->assertJsonPath('data.0.id', $asset->id);
        $this->patchJson($path, $changes(false))->assertOk();
        $this->assertSame($this->zone->id, $asset->fresh()->locationDetails()['id']);
        $this->patchJson($path, ['name' => 'Rollback', 'device_changes' => [['id' => (string) Str::uuid(), 'attached' => true]]])->assertUnprocessable();
        $this->assertSame('First site', $this->site->fresh()->name);
        $locationManager = User::factory()->create(['permission_grants' => ['locations.manage']]);
        $this->actingAs($locationManager)->patchJson($path, $changes(true))->assertForbidden();
        $newRoom = $this->actingAs($this->admin)->postJson($path.'/rooms', ['name' => 'Lab', ...$changes(true)])->assertCreated()->json('data.id');
        $this->assertDatabaseHas('asset_locations', ['asset_id' => $asset->id, 'room_id' => $newRoom]);
        $this->assertDatabaseHas('asset_locations', ['asset_id' => $asset->id, 'zone_id' => $this->zone->id]);
    }

    public function test_channel_batch_keeps_parent_and_is_atomic_on_missing_channel(): void
    {
        $asset = $this->hardware([$this->placement()]);
        $a = $this->sensor($asset);
        $b = app(SensorAdministration::class)->save($this->admin, ['name' => 'Second', 'channel_key' => 'other', 'device_id' => $asset->id, 'measurement_type_id' => $a->measurement_type_id]);
        $confirm = ['confirm_ids' => [$a->id, $b->id]];
        $this->actingAs(User::factory()->create())->deleteJson('/api/v1/sensors', $confirm)->assertForbidden();
        $this->actingAs($this->admin)->deleteJson('/api/v1/sensors', ['confirm_ids' => [$a->id, (string) Str::uuid()]])->assertNotFound();
        $this->assertModelExists($a);
        $this->deleteJson('/api/v1/sensors', $confirm)->assertNoContent();
        $this->assertModelMissing($a);
        $this->assertModelMissing($b);
        $this->assertModelExists($asset);
    }

    public function test_permanent_removal_is_explicit_scoped_and_removes_measurements_and_sources(): void
    {
        $asset = $this->hardware([$this->placement()]);
        $channel = $this->sensor($asset);
        $other = app(SensorAdministration::class)->save($this->admin, ['name' => 'Second', 'channel_key' => 'other', 'device_id' => $asset->id, 'measurement_type_id' => $channel->measurement_type_id]);
        foreach ([$channel, $other] as $sensor) {
            [$source, $token] = app(HttpSourceAdministration::class)->apply($this->admin, ['sensor_id' => $sensor->id, 'expires_days' => 90]);
            $this->assertSame('stored', app(HttpMeasurementIngestion::class)->ingest($source, $token, ['observed_at' => now()->toISOString(), 'value' => '21', 'unit' => '°C']));
        }
        $plant = app(PlantTracking::class)->create($this->admin, [
            'name' => 'Linked plant', 'strain_id' => Strain::create(['name' => 'Example'])->id, 'request_id' => (string) Str::uuid(),
            'location' => ['type' => 'site', 'id' => $this->site->id], 'planned' => true,
            'device_ids' => [$asset->id], 'summary_sensor_ids' => [$channel->id, $other->id],
        ]);
        $path = '/api/v1/assets/'.$asset->id;
        $confirm = ['confirm_id' => $asset->id];
        $this->actingAs(User::factory()->create())->deleteJson($path, $confirm)->assertForbidden();
        $manager = User::factory()->create(['permission_grants' => ['assets.manage', 'sensors.manage', 'plants.manage']]);
        $this->actingAs($manager)->deleteJson($path, $confirm)->assertForbidden();
        $this->actingAs($this->admin)->deleteJson($path)->assertUnprocessable();
        $url = '/api/v1/sensors/'.$channel->id;
        $this->deleteJson($url, $confirm)->assertUnprocessable();
        $this->assertDatabaseCount('measurements', 2);
        $this->deleteJson($url, ['confirm_id' => $channel->id])->assertNoContent();
        $this->assertSame([$other->id], $plant->fresh()->summary_sensor_ids);
        $this->assertDatabaseCount('measurements', 1);
        $this->assertDatabaseHas('measurements', ['sensor_id' => $other->id]);
        $this->assertDatabaseMissing('sensors', ['id' => $channel->id]);
        $this->deleteJson($path, $confirm)->assertNoContent();
        $this->assertSame([], $plant->fresh()->summary_sensor_ids);
        $this->assertSame(3, $plant->fresh()->version);
        foreach (['plant_device', 'assets', 'sensors', 'measurements', 'http_measurement_sources', 'asset_assignments', 'asset_locations', 'asset_contexts'] as $table) {
            $this->assertDatabaseCount($table, 0);
        }
    }

    public function test_batch_removal_requires_an_explicit_authorized_list_and_only_deletes_confirmed_hardware(): void
    {
        $devices = collect(['First', 'Second', 'Keep'])->map(fn ($name) => app(AssetAdministration::class)
            ->save($this->admin, ['name' => $name, 'locations' => [$this->placement()]]));
        $channels = $devices->map(fn ($device) => $this->sensor($device));
        foreach ($channels as $sensor) {
            [$source, $token] = app(HttpSourceAdministration::class)->apply($this->admin, ['sensor_id' => $sensor->id, 'expires_days' => 90]);
            app(HttpMeasurementIngestion::class)->ingest($source, $token, ['observed_at' => now()->toISOString(), 'value' => '21', 'unit' => '°C']);
        }
        $url = '/api/v1/assets';
        $ids = [$devices[0]->id, $devices[1]->id];
        $scoped = User::factory()->create(['permission_grants' => ['sensors.manage', 'assets.manage'], 'location_access' => [$this->placement()]]);
        $this->actingAs($scoped)->deleteJson($url, ['confirm_ids' => $ids])->assertForbidden();
        $this->actingAs($this->admin)->deleteJson($url)->assertUnprocessable();
        $this->deleteJson($url, ['confirm_ids' => []])->assertUnprocessable();
        $this->deleteJson($url, ['confirm_ids' => [$ids[0], strtoupper($ids[0])]])->assertUnprocessable();
        $this->deleteJson($url, ['confirm_ids' => [...$ids, (string) Str::uuid()]])->assertNotFound();
        $limited = User::factory()->create(['permission_grants' => ['assets.manage', 'sensors.manage']]);
        $this->actingAs($limited)->deleteJson($url, ['confirm_ids' => $ids])->assertForbidden();
        $this->assertDatabaseCount('assets', 3);
        $this->assertDatabaseCount('measurements', 3);
        $plant = app(PlantTracking::class)->create($this->admin, [
            'name' => 'Linked plant', 'strain_id' => Strain::create(['name' => 'Example'])->id, 'request_id' => (string) Str::uuid(),
            'location' => ['type' => 'site', 'id' => $this->site->id], 'planned' => true,
            'device_ids' => $devices->pluck('id')->all(), 'summary_sensor_ids' => $channels->pluck('id')->all(),
        ]);
        $this->actingAs($this->admin)->deleteJson($url, ['confirm_ids' => $ids])->assertNoContent();
        $this->assertSame([$channels[2]->id], $plant->fresh()->summary_sensor_ids);
        $this->assertSame($plant->version + 1, $plant->fresh()->version);
        $this->assertDatabaseCount('plant_device', 1);
        foreach (['assets', 'sensors', 'measurements', 'http_measurement_sources'] as $table) {
            $this->assertDatabaseCount($table, 1);
        }
        $this->assertDatabaseHas('assets', ['id' => $devices[2]->id]);
        $this->assertDatabaseHas('measurements', ['sensor_id' => $channels[2]->id]);
    }

    public function test_batch_removal_accepts_one_full_page_and_rejects_larger_requests(): void
    {
        $ids = array_map(fn ($number) => Asset::create(['name' => "Device $number"])->id, range(1, 101));
        $this->actingAs($this->admin)->deleteJson('/api/v1/assets', ['confirm_ids' => $ids])->assertUnprocessable();
        $this->assertDatabaseCount('assets', 101);
        $this->deleteJson('/api/v1/assets', ['confirm_ids' => array_slice($ids, 0, 100)])->assertNoContent();
        $this->assertDatabaseCount('assets', 1);
        $this->assertDatabaseHas('assets', ['id' => $ids[100]]);
    }

    public function test_a_protected_device_rolls_back_the_batch_and_identifies_the_original_position(): void
    {
        $devices = collect(['A', 'B'])->map(fn ($name) => app(AssetAdministration::class)
            ->save($this->admin, ['name' => $name, 'locations' => [$this->placement()]]))->sortBy('id')->values();
        $first = $this->sensor($devices[0]);
        $blocked = $this->sensor($devices[1]);
        $this->actingAs($this->admin)->postJson('/api/v1/alert-rules', [
            'name' => 'Range', 'kind' => 'threshold', 'sensor_id' => $blocked->id,
            'severity' => 'warning', 'minimum' => '10', 'maximum' => '20', 'max_age_seconds' => 300,
        ])->assertCreated();
        $this->deleteJson('/api/v1/assets', ['confirm_ids' => [$devices[1]->id, $devices[0]->id]])
            ->assertUnprocessable()->assertJsonPath('errors', ['confirm_ids.0' => ['assets.errors.alertRule']]);
        $this->assertDatabaseCount('assets', 2);
        $this->assertDatabaseHas('sensors', ['id' => $first->id]);
        $this->assertDatabaseHas('sensors', ['id' => $blocked->id]);
    }

    public function test_alert_rules_and_restricted_access_prevent_channel_deletion(): void
    {
        $asset = $this->hardware([$this->placement()]);
        $channel = $this->sensor($asset);
        $url = '/api/v1/sensors/'.$channel->id;
        $input = ['confirm_id' => $channel->id];
        $scoped = User::factory()->create(['permission_grants' => ['sensors.manage'], 'location_access' => [$this->placement()]]);
        $this->actingAs($scoped)->deleteJson($url, $input)->assertForbidden();
        $this->actingAs($this->admin)->postJson('/api/v1/alert-rules', [
            'name' => 'Range', 'kind' => 'threshold', 'sensor_id' => $channel->id,
            'severity' => 'warning', 'minimum' => '10', 'maximum' => '20', 'max_age_seconds' => 300,
        ])->assertCreated();
        $this->deleteJson($url, $input)->assertConflict()->assertJsonPath('error.code', 'assets.errors.alertRule');
        $this->assertDatabaseHas('alert_rules', ['sensor_id' => $channel->id]);
    }

    public function test_deletion_preserves_attached_documents_and_pending_commands(): void
    {
        Storage::fake('documents');
        config(['documents.disk' => 'documents']);
        $asset = $this->hardware([$this->placement()]);
        $path = '/api/v1/assets/'.$asset->id;
        $input = ['confirm_id' => $asset->id];
        $command = DeviceCommand::create([
            'id' => (string) Str::uuid(), 'asset_id' => $asset->id, 'actor_uuid' => $this->admin->uuid,
            'is_on' => false, 'status' => 'pending', 'control' => [], 'created_at' => now(),
        ]);
        $this->actingAs($this->admin)->deleteJson($path, $input)->assertConflict()->assertJsonPath('error.code', 'assets.power.busy');
        $this->assertDatabaseHas('device_commands', ['id' => $command->id]);
        $command->update(['status' => 'confirmed']);
        $document = app(DocumentLibrary::class)->upload($this->admin, [
            'title' => 'Device manual', 'subject' => ['type' => 'asset', 'id' => $asset->id],
        ], UploadedFile::fake()->createWithContent('manual.txt', 'Fictional device specifications'));
        $this->deleteJson($path, $input)->assertConflict()->assertJsonPath('error.code', 'assets.errors.protected');
        $this->assertDatabaseHas('documents', ['id' => $document->id, 'asset_id' => $asset->id]);
        $this->assertDatabaseHas('assets', ['id' => $asset->id]);
    }

    public function test_a_journal_reference_protects_the_entire_device_from_partial_deletion(): void
    {
        $asset = $this->hardware([$this->placement()]);
        $channel = $this->sensor($asset);
        app(EventJournal::class)->save($this->admin, [
            'title' => 'Reading', 'body' => 'Observation', 'category' => 'observation', 'severity' => 'info',
            'occurred_at' => now()->toISOString(), 'subject' => ['type' => 'sensor', 'id' => $channel->id],
        ]);
        $this->actingAs($this->admin)->deleteJson('/api/v1/assets/'.$asset->id, ['confirm_id' => $asset->id])->assertConflict();
        $this->assertDatabaseHas('event_entries', ['sensor_id' => $channel->id]);
        $this->assertDatabaseHas('sensors', ['id' => $channel->id]);
        $this->assertDatabaseHas('assets', ['id' => $asset->id]);
    }

    public function test_prepared_hardware_decisions_are_batched_and_invalidated_after_reassignment(): void
    {
        $assets = collect(range(1, 12))->map(fn () => $this->hardware([$this->placement()]));
        $reader = User::factory()->create(['location_access' => [$this->placement()]]);
        $access = app(LocationAccess::class);
        $access->clear();
        DB::enableQueryLog();
        $access->prepare($reader, $assets);
        $prepared = count(DB::getQueryLog());
        foreach ($assets as $asset) {
            $this->assertTrue($access->record($reader, $asset));
        }
        $this->assertSame($prepared, count(DB::getQueryLog()));
        $this->assertLessThanOrEqual(4, $prepared);
        DB::disableQueryLog();
        $other = Site::create(['name' => 'Outside site']);
        app(AssetAdministration::class)->save($this->admin, ['locations' => [$this->placement('site', $other->id)]], $assets->first());
        $this->assertFalse($access->record($reader, $assets->first()));
        $this->assertFalse($access->record($reader, $assets->first()->assignments()->latest('assigned_at')->latest('id')->firstOrFail()));
    }

    public function test_multiple_placements_are_explicit_in_hardware_channels_history_and_observation_context(): void
    {
        $second = Site::create(['name' => 'Second site']);
        $asset = $this->hardware([$this->placement(), $this->placement('site', $second->id)]);
        $sensor = $this->sensor($asset);
        $this->actingAs($this->admin)->getJson('/api/v1/assets')->assertOk()->assertJsonCount(2, 'data.0.locations')->assertJsonMissingPath('data.0.location');
        $this->getJson('/api/v1/sensors')->assertOk()->assertJsonCount(2, 'data.0.device.locations');
        $this->getJson('/api/v1/assets/'.$asset->id.'/assignments')->assertOk()->assertJsonCount(2, 'data.0.locations');
        $this->assertDatabaseCount('asset_locations', 2);
        $this->assertDatabaseCount('asset_contexts', 1);
        $this->assertNull($asset->locationDetails());
        [$source, $token] = app(HttpSourceAdministration::class)->apply($this->admin, ['sensor_id' => $sensor->id, 'expires_days' => 90]);
        Auth::forgetGuards();
        $this->travel(1)->seconds();
        $this->assertSame('stored', app(HttpMeasurementIngestion::class)->ingest($source, $token, ['observed_at' => now()->toISOString(), 'value' => '21', 'unit' => '°C']));
        $reading = Measurement::sole();
        $this->assertCount(2, $reading->assignmentContext->snapshot['locations']);
        $this->assertNull($reading->location_snapshot);
        $this->assertSame('recorded', $reading->provenance_snapshot['status']);
    }

    public function test_partial_grants_cannot_read_edit_ingest_or_discover_shared_hardware(): void
    {
        $other = Site::create(['name' => 'Private site']);
        $asset = $this->hardware([$this->placement(), $this->placement('site', $other->id)]);
        $sensor = $this->sensor($asset);
        $member = User::factory()->create(['permission_grants' => ['assets.manage', 'sensors.manage', 'integrations.manage'], 'location_access' => [['type' => 'site', 'id' => $this->site->id]]]);
        $this->actingAs($member)->getJson('/api/v1/assets')->assertOk()->assertJsonCount(0, 'data');
        $this->getJson('/api/v1/sensors')->assertOk()->assertJsonCount(0, 'data');
        $this->patchJson('/api/v1/assets/'.$asset->id, ['name' => 'Denied rename'])->assertNotFound();
        $this->postJson('/api/v1/integrations/http/sources', ['sensor_id' => $sensor->id, 'expires_days' => 90])->assertUnprocessable();
        $member->forceFill(['location_access' => [['type' => 'site', 'id' => $this->site->id], ['type' => 'site', 'id' => $other->id]]])->save();
        $this->actingAs($member->fresh())->getJson('/api/v1/assets')->assertOk()->assertJsonCount(1, 'data');
    }

    public function test_reordered_duplicate_placements_are_noops_and_invalid_changes_rollback_atomically(): void
    {
        $asset = $this->hardware([$this->placement('room', $this->room->id), $this->placement()]);
        $this->actingAs($this->admin)->patchJson('/api/v1/assets/'.$asset->id, ['locations' => [$this->placement(), $this->placement('room', $this->room->id), $this->placement()]])->assertOk();
        $this->assertDatabaseCount('asset_assignments', 1);
        $this->assertDatabaseCount('asset_contexts', 1);
        $this->patchJson('/api/v1/assets/'.$asset->id, ['name' => 'Rejected', 'locations' => [['type' => 'plant', 'id' => $asset->id]]])->assertUnprocessable();
        $this->assertSame('Shared hardware', $asset->fresh()->name);
        $member = User::factory()->create(['permission_grants' => ['assets.manage'], 'location_access' => [['type' => 'site', 'id' => $this->site->id]]]);
        $this->actingAs($member)->patchJson('/api/v1/assets/'.$asset->id, ['name' => 'Rejected clear', 'locations' => []])->assertForbidden();
        $this->assertSame('Shared hardware', $asset->fresh()->name);
        $this->assertDatabaseCount('asset_locations', 2);
    }

    public function test_placement_changes_make_one_atomic_revision_and_preserve_previous_labels(): void
    {
        $asset = $this->hardware([$this->placement()]);
        $original = AssetContext::sole();
        $this->travel(1)->seconds();
        app(AssetAdministration::class)->save($this->admin, ['name' => 'New name', 'locations' => [$this->placement('room', $this->room->id), $this->placement()]], $asset);
        $this->assertDatabaseCount('asset_contexts', 2);
        $this->assertSame('Shared hardware', $original->fresh()->snapshot['asset']['name']);
        $this->assertCount(1, $original->fresh()->snapshot['locations']);
        $this->assertCount(2, AssetContext::orderByDesc('id')->firstOrFail()->snapshot['locations']);
        $this->assertDatabaseCount('asset_assignments', 2);
    }

    public function test_shared_subject_context_and_history_remain_private_after_reassignment(): void
    {
        $other = Site::create(['name' => 'Private subject site']);
        $asset = $this->hardware([$this->placement(), $this->placement('site', $other->id)]);
        $context = app(EventContext::class)->resolve(['type' => 'asset', 'id' => $asset->id]);
        $this->assertNull($context['subject_snapshot']['location']);
        $this->assertNotNull($context['subject_snapshot']['assetContextId']);
        $member = User::factory()->create(['location_access' => [['type' => 'site', 'id' => $this->site->id]]]);
        $this->assertFalse(app(LocationAccess::class)->allowsSubject($member, $context['subject_snapshot']));
        app(AssetAdministration::class)->save($this->admin, ['locations' => [$this->placement()]], $asset);
        $this->actingAs($member)->getJson('/api/v1/assets/'.$asset->id.'/assignments')->assertOk()->assertJsonCount(1, 'data');
    }

    public function test_plant_only_assignments_are_visible_and_scoped_edits_preserve_hidden_shared_links(): void
    {
        $outside = Site::create(['name' => 'Other plant site']);
        $strain = Strain::create(['name' => 'Shared strain']);
        $plant = function (Site $site) use ($strain) {
            return app(PlantTracking::class)->create($this->admin, ['name' => 'Shared plant', 'strain_id' => $strain->id, 'request_id' => (string) Str::uuid(), 'location' => ['type' => 'site', 'id' => $site->id], 'planned' => true]);
        };
        $first = $plant($this->site);
        $second = $plant($outside);
        $shared = $this->hardware([]);
        $first->devices()->attach($shared);
        $member = User::factory()->create(['permission_grants' => ['plants.manage'], 'location_access' => [['type' => 'site', 'id' => $this->site->id]]]);
        $this->actingAs($member)->getJson('/api/v1/assets')->assertOk()->assertJsonCount(1, 'data')->assertJsonCount(1, 'data.0.plants');
        Auth::forgetGuards();
        $second->devices()->attach($shared);
        $this->actingAs($member)->getJson('/api/v1/assets')->assertOk()->assertJsonCount(0, 'data');
        Auth::forgetGuards();
        $visible = $this->hardware([$this->placement()]);
        $this->actingAs($member)->patchJson('/api/v1/plants/'.$first->id, ['version' => 1, 'device_ids' => [$visible->id]])->assertOk();
        $this->assertEqualsCanonicalizing([$shared->id, $visible->id], $first->devices()->withoutGlobalScopes()->pluck('assets.id')->all());
        $this->assertDatabaseHas('plant_device', ['plant_id' => $second->id, 'asset_id' => $shared->id]);
    }

    public function test_new_outside_assignments_revoke_source_credentials_and_diagnostics_agree(): void
    {
        $asset = $this->hardware([$this->placement()]);
        $sensor = $this->sensor($asset);
        $member = User::factory()->create(['permission_grants' => ['integrations.manage'], 'location_access' => [['type' => 'site', 'id' => $this->site->id]]]);
        [$source, $token] = app(HttpSourceAdministration::class)->apply($member, ['sensor_id' => $sensor->id, 'expires_days' => 90]);
        $outside = Site::create(['name' => 'Outside credential site']);
        app(AssetAdministration::class)->save($this->admin, ['locations' => [$this->placement(), $this->placement('site', $outside->id)]], $asset);
        $this->withHeader('Authorization', 'Bearer '.$token)->postJson('/api/v1/ingestion/http/'.$source->id, ['observed_at' => now()->toISOString(), 'value' => '20', 'unit' => '°C'])->assertUnauthorized();
        $diagnostics = app(SourceDiagnostics::class)->read($this->admin, ['kind' => 'http']);
        $this->assertSame(false, $diagnostics['data'][0]['credentialCurrent']);
        $this->assertDatabaseCount('measurements', 0);
    }

    public function test_revoked_actors_cannot_write_and_inactive_users_never_gain_point_access(): void
    {
        $asset = $this->hardware([$this->placement()]);
        $member = User::factory()->create(['is_active' => false, 'location_access' => [['type' => 'site', 'id' => $this->site->id]]]);
        $this->assertFalse(app(LocationAccess::class)->record($member, $asset));
        User::whereKey($this->admin->id)->increment('session_version');
        $this->expectException(AuthenticationException::class);
        app(AssetAdministration::class)->save($this->admin, ['locations' => []], $asset);
    }
}
