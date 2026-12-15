<?php

namespace Tests\Feature;

use App\Exceptions\MeasurementException;
use App\Models\HomeAssistantLink;
use App\Models\HttpMeasurementSource;
use App\Models\Measurement;
use App\Models\MeasurementType;
use App\Models\Site;
use App\Models\Strain;
use App\Models\User;
use App\Services\HomeAssistantClient;
use App\Services\LocationDashboardMeasurements;
use App\Services\MeasurementValue;
use App\Services\PlantTracking;
use App\Services\RemoteSensorCollector;
use App\Services\RemoteSensorImport;
use App\Services\SensorSwitchControl;
use Database\Seeders\AccessProfileSeeder;
use Illuminate\Auth\Access\AuthorizationException;
use Illuminate\Foundation\Testing\RefreshDatabase;
use Illuminate\Http\Client\Factory;
use Illuminate\Support\Facades\Cache;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Http;
use Illuminate\Support\Facades\Log;
use Illuminate\Support\Facades\Queue;
use Illuminate\Support\Str;
use Tests\TestCase;

class HomeAssistantTest extends TestCase
{
    use RefreshDatabase;

    protected function setUp(): void
    {
        parent::setUp();
        config(['queue.default' => 'database']);
        Cache::flush();
        config(['home_assistant.url' => 'https://ha.example.test', 'home_assistant.token' => 'test-token']);
        Http::preventStrayRequests();
    }

    private function admin(): User
    {
        return User::factory()->create(['permission_role_ids' => [AccessProfileSeeder::defaultProfile('administrator')->id]]);
    }

    private function state(string $entity = 'sensor.temperature', string $value = '21.5', array $extra = []): array
    {
        return ['entity_id' => $entity, 'state' => $value, 'attributes' => ['friendly_name' => 'Test Temperature', 'unit_of_measurement' => '°C', 'device_class' => 'temperature'], 'last_updated' => now()->subSeconds(20)->toISOString(), 'last_reported' => now()->subSeconds(10)->toISOString(), ...$extra];
    }

    private function fake(array $states = [], array $devices = []): void
    {
        $states = $states ?: [$this->state()];
        $devices = $devices ?: array_map(fn ($s) => ['entity_id' => $s['entity_id'], 'device_id' => 'physical-device-1', 'name' => 'Test Physical Device', 'manufacturer' => 'Test Manufacturer', 'model' => 'Model A'], $states);
        Http::swap(new Factory);
        Http::preventStrayRequests();
        Http::fake(['https://ha.example.test/api/states' => fn () => Http::response($states), 'https://ha.example.test/api/template' => fn () => Http::response(json_encode($devices)), 'https://ha.example.test/api/states/*' => fn ($request) => Http::response(collect($states)->firstWhere('entity_id', rawurldecode(basename($request->url()))) ?? $states[0]), 'https://ha.example.test/api/' => fn () => Http::response(['message' => 'API running'])]);
    }

    private function workQueuedPolls(): void
    {
        while ($job = Queue::connection()->pop('integrations')) {
            $job->fire();
            $job->delete();
        }
    }

    private function imported(User $admin): HomeAssistantLink
    {
        $this->fake();
        app(RemoteSensorImport::class)->import($admin, ['sensor.temperature']);

        return HomeAssistantLink::sole();
    }

    public function test_device_import_only_creates_the_requested_channels_and_checks_membership(): void
    {
        $this->fake([$this->state(), $this->state('sensor.second'), $this->state('sensor.other')], [
            ['entity_id' => 'sensor.temperature', 'device_id' => 'a'],
            ['entity_id' => 'sensor.second', 'device_id' => 'a'],
            ['entity_id' => 'sensor.other', 'device_id' => 'b'],
        ]);
        $this->actingAs($this->admin());
        $url = '/api/v1/integrations/home-assistant/import';
        $device = ['device_ids' => ['device:a']];
        foreach ([[], ['sensor.temperature', 'sensor.other'], ['sensor.missing']] as $invalid) {
            $this->postJson($url, $device + ['entity_ids' => $invalid])->assertUnprocessable();
        }
        $this->assertDatabaseCount('sensors', 0);
        $this->postJson($url, $device + ['entity_ids' => ['sensor.second']])->assertCreated()->assertJsonPath('data.sensorsCreated', 1);
        $this->assertSame('sensor.second', HomeAssistantLink::sole()->entity_id);
        $this->getJson('/api/v1/integrations/home-assistant/entities?include_channels=1&search=sensor.second')
            ->assertOk()->assertJsonPath('data.0.importedCount', 1)->assertJsonFragment(['id' => 'sensor.second', 'imported' => true]);
        $this->postJson($url, $device + ['entity_ids' => ['sensor.temperature']])->assertCreated()->assertJsonPath('data.devicesCreated', 0);
        $this->assertDatabaseCount('sensors', 2);
    }

    public function test_guests_and_members_cannot_access_integration_or_import(): void
    {
        $this->getJson('/api/v1/integrations/home-assistant')->assertUnauthorized();
        $this->postJson('/api/v1/integrations/home-assistant/import', ['device_ids' => ['device:physical-device-1']])->assertUnauthorized();
        $this->actingAs(User::factory()->create())->getJson('/api/v1/integrations/home-assistant/entities')->assertForbidden();
        $this->postJson('/api/v1/integrations/home-assistant/import', ['device_ids' => ['device:physical-device-1']])->assertForbidden();
        Http::assertNothingSent();
    }

    public function test_status_and_health_never_expose_endpoint_or_token(): void
    {
        $this->fake();
        $this->actingAs($this->admin())->getJson('/api/v1/integrations/home-assistant')->assertJsonPath('data.configured', true)->assertJsonPath('data.sync.enabled', true)->assertJsonPath('data.sync.intervalSeconds', 60);
        $this->postJson('/api/v1/integrations/home-assistant/check')->assertExactJson(['data' => ['connected' => true]]);
        Http::assertSent(fn ($r) => $r->url() === 'https://ha.example.test/api/' && $r->hasHeader('Authorization', 'Bearer test-token'));
    }

    public function test_discovery_is_filtered_paginated_and_excludes_nonnumeric_entities(): void
    {
        $states = [];
        for ($i = 0; $i < 22; $i++) {
            $states[] = $this->state('sensor.temperature_'.$i);
        }$states[] = $this->state('switch.light', 'on');
        $states[] = $this->state('sensor.description', 'text');
        $devices = array_map(fn ($state, $index) => ['entity_id' => $state['entity_id'], 'device_id' => 'physical-'.$index, 'name' => 'Device '.$index], $states, array_keys($states));
        $this->fake($states, $devices);
        $this->actingAs($this->admin())->getJson('/api/v1/integrations/home-assistant/entities')->assertOk()->assertJsonCount(20, 'data')->assertJsonPath('meta.total', 23)->assertJsonMissingPath('data.0.state');
        $this->getJson('/api/v1/integrations/home-assistant/entities?page=2')->assertJsonCount(3, 'data');
        $this->getJson('/api/v1/integrations/home-assistant/entities?per_page=10&page=2')->assertJsonCount(10, 'data')->assertJsonPath('meta.per_page', 10)->assertJsonPath('meta.last_page', 3);
        $this->getJson('/api/v1/integrations/home-assistant/entities?search=temperature_21')->assertJsonCount(1, 'data');
        $this->assertDatabaseCount('assets', 0);
    }

    public function test_selection_creates_real_device_sensor_type_and_mapping_without_placeholders(): void
    {
        $this->fake();
        $this->actingAs($this->admin())->postJson('/api/v1/integrations/home-assistant/import', ['device_ids' => ['device:physical-device-1'], 'name' => 'Forged device', 'unit' => 'Forged'])->assertCreated()->assertJsonPath('data.devicesCreated', 1)->assertJsonPath('data.sensorsCreated', 1)->assertJsonPath('data.typesCreated', 1);
        $this->assertDatabaseHas('assets', ['name' => 'Test Physical Device', 'manufacturer' => 'Test Manufacturer', 'model' => 'Model A']);
        $this->assertDatabaseHas('sensors', ['name' => 'Test Temperature']);
        $this->assertDatabaseCount('measurements', 0);
        $this->postJson('/api/v1/integrations/home-assistant/import', ['device_ids' => ['device:physical-device-1']])->assertCreated()->assertJsonPath('data.alreadyImported', 1)->assertJsonPath('data.devicesCreated', 0);
        $this->assertDatabaseCount('assets', 1);
        $this->assertDatabaseCount('sensors', 1);
    }

    public function test_entities_from_the_same_device_reuse_device_and_measurement_type(): void
    {
        $this->fake([$this->state(), $this->state('sensor.temperature_2')]);
        $result = app(RemoteSensorImport::class)->import($this->admin(), ['sensor.temperature', 'sensor.temperature_2']);
        $this->assertSame(1, $result['devicesCreated']);
        $this->assertSame(1, $result['typesCreated']);
        $this->assertDatabaseCount('sensors', 2);
        $this->assertDatabaseCount('home_assistant_links', 2);
    }

    public function test_entity_without_registry_device_creates_a_real_logical_source_device(): void
    {
        $this->fake([$this->state()], [['entity_id' => 'sensor.temperature', 'device_id' => null, 'name' => null]]);
        app(RemoteSensorImport::class)->import($this->admin(), ['sensor.temperature']);
        $this->assertDatabaseHas('home_assistant_devices', ['source_key' => 'entity:sensor.temperature']);
        $this->assertDatabaseHas('assets', ['name' => 'Test Temperature']);
    }

    public function test_manual_hardware_categories_remain_independent_from_home_assistant(): void
    {
        $admin = $this->admin();
        $this->actingAs($admin);
        foreach (['fan', 'sensor'] as $category) {
            $this->postJson('/api/v1/assets', ['name' => 'Manual '.$category, 'category' => $category, 'status' => 'active'])->assertCreated()->assertJsonPath('data.category', $category)->assertJsonMissingPath('data.kind');
        }
        $this->assertDatabaseCount('assets', 2);
        $this->assertDatabaseCount('home_assistant_devices', 0);
        Http::assertNothingSent();
    }

    public function test_invalid_and_missing_selections_do_not_create_partial_records(): void
    {
        $admin = $this->admin();
        $this->fake();
        $this->actingAs($admin)->postJson('/api/v1/integrations/home-assistant/import', ['device_ids' => ['device:physical-device-1', 'device:missing']])->assertUnprocessable();
        $this->postJson('/api/v1/integrations/home-assistant/import', ['device_ids' => ['device:physical-device-1', 'device:physical-device-1']])->assertUnprocessable();
        $this->postJson('/api/v1/integrations/home-assistant/import', ['device_ids' => ['device:bad{{id}}']])->assertUnprocessable();
        $this->assertDatabaseCount('assets', 0);
    }

    public function test_collection_stores_report_time_exact_value_unit_and_location_snapshot(): void
    {
        $admin = $this->admin();
        $link = $this->imported($admin);
        $asset = $link->sensor->device;
        $site = Site::create(['name' => 'Recorded Site']);
        $this->placeAsset($asset, ['site_id' => $site->id]);
        $this->travel(11)->seconds();
        $state = $this->state();
        $this->fake([$state]);
        $result = app(RemoteSensorCollector::class)->collect($link, $admin);
        $this->assertSame('stored', $result['outcome']);
        $measurement = Measurement::sole();
        $this->assertSame('21.500000000', $measurement->value);
        $this->assertSame($state['last_reported'], $measurement->observed_at->toISOString());
        $this->assertSame('Recorded Site', $measurement->location_snapshot['site']['name']);
        $this->assertSame('°C', $measurement->unit);
        $site->update(['name' => 'Renamed Site']);
        $this->assertSame('Recorded Site', $measurement->fresh()->location_snapshot['site']['name']);
        $this->assertNull($link->fresh()->last_error);
    }

    public function test_provider_quality_restored_values_and_malformed_metadata_are_not_silently_certified(): void
    {
        $link = $this->imported($this->admin());
        $state = $this->state();
        $state['attributes']['restored'] = true;
        $this->fake([$state]);
        $collector = app(RemoteSensorCollector::class);
        $this->assertSame('stored', $collector->collect($link)['outcome']);
        $this->assertSame('suspect', Measurement::sole()->quality);
        $state['attributes']['restored'] = false;
        $state['attributes']['canabicultarr_quality'] = 'good';
        $this->fake([$state]);
        $this->assertSame('measurements.errors.sampleConflict', $collector->collect($link)['code']);
        $state['attributes']['canabicultarr_quality'] = 'bad';
        $this->fake([$state]);
        $this->assertSame('measurements.errors.invalidQuality', $collector->collect($link)['code']);
        $this->assertDatabaseCount('measurements', 1);
    }

    public function test_unchanged_samples_are_idempotent_and_conflicting_values_never_overwrite(): void
    {
        $link = $this->imported($this->admin());
        $state = $this->state();
        $this->fake([$state]);
        $collector = app(RemoteSensorCollector::class);
        $this->assertSame('stored', $collector->collect($link)['outcome']);
        $this->assertSame('duplicate', $collector->collect($link)['outcome']);
        $this->assertDatabaseCount('measurements', 1);
        $this->fake([[...$state, 'state' => '22']]);
        $this->assertSame('measurements.errors.sampleConflict', $collector->collect($link)['code']);
        $this->assertSame('21.500000000', Measurement::sole()->value);
    }

    public function test_unavailable_units_and_invalid_times_are_rejected_without_fake_readings(): void
    {
        $link = $this->imported($this->admin());
        $collector = app(RemoteSensorCollector::class);
        foreach ([[$this->state(value: 'unavailable'), 'invalidValue'], [$this->state(extra: ['attributes' => ['unit_of_measurement' => '°F']]), 'unitMismatch'], [$this->state(extra: ['last_reported' => 'tomorrow']), 'invalidTime'], [$this->state(extra: ['last_reported' => now()->addHour()->toISOString()]), 'invalidTime']] as [$state,$code]) {
            $this->fake([$state]);
            $this->assertSame('measurements.errors.'.$code, $collector->collect($link)['code']);
        }
        $this->assertDatabaseCount('measurements', 0);
    }

    public function test_paused_disabled_and_retired_sources_are_not_requested(): void
    {
        $link = $this->imported($this->admin());
        Http::fake();
        $link->update(['is_enabled' => false]);
        $this->assertSame('skipped', app(RemoteSensorCollector::class)->collect($link)['outcome']);
        $link->update(['is_enabled' => true]);
        $link->sensor->update(['is_enabled' => false]);
        $this->assertSame('skipped', app(RemoteSensorCollector::class)->collect($link)['outcome']);
        $link->sensor->update(['is_enabled' => true]);
        $link->sensor->device->update(['status' => 'retired']);
        $this->assertSame('skipped', app(RemoteSensorCollector::class)->collect($link)['outcome']);
        Http::assertNothingSent();
    }

    public function test_foreign_instance_is_not_contacted_for_existing_mappings(): void
    {
        $link = $this->imported($this->admin());
        Http::fake();
        config(['home_assistant.url' => 'https://other.example.test']);
        $this->assertSame('measurements.errors.instanceChanged', app(RemoteSensorCollector::class)->collect($link)['code']);
        Http::assertNothingSent();
    }

    public function test_adapter_failures_are_sanitized_and_redirects_never_forward_credentials(): void
    {
        foreach ([401, 403, 302, 500] as $status) {
            Http::fake(['*' => Http::response('secret upstream body', $status, ['Location' => 'https://other.example.test'])]);
            try {
                app(HomeAssistantClient::class)->check();
                $this->fail('Provider failure accepted');
            } catch (MeasurementException $e) {
                $this->assertStringStartsWith('measurements.errors.', $e->errorCode);
                $this->assertStringNotContainsString('secret', $e->getMessage());
            }
        }
    }

    public function test_exact_decimal_normalization_handles_exponents_and_rejects_unsupported_precision(): void
    {
        foreach (['1e-3' => '0.001000000', '-0.000' => '0.000000000', '1.2300' => '1.230000000', '999999999999.123456789' => '999999999999.123456789'] as $input => $expected) {
            $this->assertSame($expected, MeasurementValue::normalize($input));
        }
        foreach (['NaN', 'INF', '1e99', '0.0000000001', '1000000000000'] as $input) {
            try {
                MeasurementValue::normalize($input);
                $this->fail('Invalid measurement accepted');
            } catch (MeasurementException) {
                $this->assertTrue(true);
            }
        }
    }

    public function test_history_is_scoped_paginated_and_available_to_active_members(): void
    {
        $admin = $this->admin();
        $link = $this->imported($admin);
        $collector = app(RemoteSensorCollector::class);
        for ($i = 0; $i < 52; $i++) {
            $this->fake([$this->state(extra: ['last_reported' => now()->subMinutes($i + 1)->toISOString()])]);
            $collector->collect($link);
        }
        $this->actingAs(User::factory()->create())->getJson('/api/v1/sensors/'.$link->sensor_id.'/measurements')->assertOk()->assertJsonCount(50, 'data')->assertJsonPath('meta.total', 52)->assertJsonMissingPath('data.0.home_assistant_link_id')->assertJsonPath('summary.status', 'fresh');
        $this->getJson('/api/v1/sensors/'.$link->sensor_id.'/measurements?page=2')->assertJsonCount(2, 'data');
        $this->getJson('/api/v1/sensors/'.$link->sensor_id.'/measurements?per_page=20&page=3')->assertJsonCount(12, 'data')->assertJsonPath('meta.per_page', 20)->assertJsonPath('meta.last_page', 3);
        $this->getJson('/api/v1/sensors/'.$link->sensor_id.'/measurements?per_page=101')->assertUnprocessable();
        $this->getJson('/api/v1/sensors/'.$link->sensor_id.'/measurements?date_from=2020-01-01T00:00:00Z')->assertUnprocessable();
        $this->getJson('/api/v1/integrations/home-assistant/links')->assertForbidden();
    }

    public function test_link_versions_stale_admins_and_auth_sessions_are_enforced(): void
    {
        $admin = $this->admin();
        $link = $this->imported($admin);
        $url = '/api/v1/integrations/home-assistant/links/'.$link->id;
        $this->actingAs($admin)->patchJson($url, ['version' => 1, 'is_enabled' => false])->assertOk()->assertJsonPath('data.version', 2);
        $this->patchJson($url, ['version' => 1, 'is_enabled' => true])->assertConflict();
        $admin->fresh()->permissionRoles()->sync([AccessProfileSeeder::defaultProfile()->id]);
        try {
            app(RemoteSensorImport::class)->import($admin, ['sensor.temperature']);
            $this->fail('Stale administrator accepted');
        } catch (AuthorizationException) {
            $this->assertDatabaseCount('sensors', 1);
        }
    }

    public function test_entity_removal_preserves_history_and_reimport_reuses_the_channel(): void
    {
        $admin = $this->admin();
        $link = $this->imported($admin);
        app(RemoteSensorCollector::class)->collect($link);
        $url = '/api/v1/integrations/home-assistant/links/'.$link->id;
        $this->actingAs($admin)->deleteJson($url)->assertUnprocessable();
        $this->deleteJson($url, ['version' => 2])->assertConflict();
        $this->deleteJson($url, ['version' => 1])->assertNoContent();
        $this->assertSoftDeleted('home_assistant_links', ['id' => $link->id, 'is_enabled' => false, 'version' => 2]);
        $this->assertDatabaseCount('measurements', 1);
        $this->assertDatabaseCount('sensors', 1);
        $this->assertDatabaseCount('assets', 1);
        $this->assertSame($link->id, Measurement::sole()->home_assistant_link_id);
        $this->getJson('/api/v1/integrations/home-assistant/links')->assertOk()->assertJsonCount(0, 'data');
        $this->getJson('/api/v1/integrations/sources')->assertOk()->assertJsonPath('summary.total', 0);
        $this->getJson('/api/v1/integrations/home-assistant/entities')->assertOk()->assertJsonPath('data.0.imported', false);
        $this->getJson('/api/v1/sensors/'.$link->sensor_id.'/measurements')->assertOk()->assertJsonCount(1, 'data');
        $this->assertSame('skipped', app(RemoteSensorCollector::class)->collect($link)['outcome']);
        $this->postJson('/api/v1/integrations/home-assistant/import', ['device_ids' => ['device:physical-device-1']])->assertCreated()->assertJsonPath('data.sensorsCreated', 0);
        $this->assertSame($link->sensor_id, HomeAssistantLink::sole()->sensor_id);
        $this->assertSame(3, HomeAssistantLink::sole()->version);
        $this->deleteJson($url, ['version' => 1])->assertConflict();
        $this->assertDatabaseCount('sensors', 1);
        $this->assertSame('duplicate', app(RemoteSensorCollector::class)->collect(HomeAssistantLink::sole())['outcome']);
    }

    public function test_entity_removal_requires_integration_permission_and_visible_location(): void
    {
        $admin = $this->admin();
        $link = $this->imported($admin);
        $url = '/api/v1/integrations/home-assistant/links/'.$link->id;
        $this->deleteJson($url, ['version' => 1])->assertUnauthorized();
        $this->actingAs(User::factory()->create())->deleteJson($url, ['version' => 1])->assertForbidden();
        $site = Site::create(['name' => 'Private location']);
        $link->sensor->device->update(['site_id' => $site->id]);
        $restricted = User::factory()->create(['permission_grants' => ['integrations.manage'], 'location_access' => []]);
        $this->actingAs($restricted)->deleteJson($url, ['version' => 1])->assertNotFound();
        $this->assertNotNull(HomeAssistantLink::withoutGlobalScope('location_access')->find($link->id));
    }

    public function test_removal_during_a_provider_request_discards_the_in_flight_reading(): void
    {
        $admin = $this->admin();
        $link = $this->imported($admin);
        Http::swap(new Factory);
        Http::fake(['https://ha.example.test/api/states/*' => function () use ($admin, $link) {
            app(RemoteSensorImport::class)->remove($admin, $link, 1);

            return Http::response($this->state());
        }]);
        $this->assertSame('skipped', app(RemoteSensorCollector::class)->collect($link)['outcome']);
        $this->assertDatabaseCount('measurements', 0);
    }

    public function test_removed_entity_cannot_replace_a_new_channel_source_on_reimport(): void
    {
        $admin = $this->admin();
        $link = $this->imported($admin);
        $this->actingAs($admin)->deleteJson('/api/v1/integrations/home-assistant/links/'.$link->id, ['version' => 1])->assertNoContent();
        HttpMeasurementSource::create(['sensor_id' => $link->sensor_id, 'issuer_id' => $admin->id, 'issuer_version' => 0, 'token_hash' => hash('sha256', 'fictional-secret'), 'expires_at' => now()->addDay(), 'is_enabled' => true]);
        $this->postJson('/api/v1/integrations/home-assistant/import', ['device_ids' => ['device:physical-device-1']])->assertConflict()->assertJsonPath('error.code', 'measurements.errors.sourceConflict');
        $this->assertSoftDeleted('home_assistant_links', ['id' => $link->id]);
    }

    public function test_measurements_use_a_real_postgresql_hypertable_with_exact_precision(): void
    {
        if (DB::getDriverName() !== 'pgsql') {
            $this->markTestSkipped('TimescaleDB integration requires PostgreSQL.');
        }
        $link = $this->imported($this->admin());
        $this->fake([$this->state(value: '999999999999.123456789')]);
        app(RemoteSensorCollector::class)->collect($link);
        $this->assertSame('999999999999.123456789', Measurement::sole()->value);
        $this->assertNotNull(DB::selectOne("SELECT hypertable_name FROM timescaledb_information.hypertables WHERE hypertable_name = 'measurements'"));
    }

    public function test_collector_command_schedules_enabled_links_and_deduplicates_polling(): void
    {
        $link = $this->imported($this->admin());
        $this->artisan('measurements:collect')->assertSuccessful();
        $this->assertDatabaseCount('measurements', 0);
        $this->workQueuedPolls();
        $this->assertDatabaseCount('measurements', 1);
        $this->artisan('measurements:collect')->assertSuccessful();
        $this->workQueuedPolls();
        $this->assertDatabaseCount('measurements', 1);
    }

    public function test_provider_failure_updates_only_sanitized_diagnostics(): void
    {
        $link = $this->imported($this->admin());
        Http::swap(new Factory);
        Http::fake(['*' => Http::response('private body and token', 401)]);
        Log::spy();
        $result = app(RemoteSensorCollector::class)->collect($link);
        $this->assertSame('failed', $result['outcome']);
        $this->assertSame('measurements.errors.accessDenied', $link->fresh()->last_error);
        $this->assertDatabaseCount('measurements', 0);
        Log::shouldHaveReceived('info')->with('measurement.collection', ['link_uuid' => $link->id, 'sensor_uuid' => $link->sensor_id, 'outcome' => 'failed', 'code' => 'measurements.errors.accessDenied'])->once();
    }

    public function test_import_rolls_back_all_entities_when_an_existing_device_is_retired(): void
    {
        $admin = $this->admin();
        $link = $this->imported($admin);
        $link->sensor->device->update(['status' => 'retired']);
        $states = [$this->state('sensor.temperature_new'), $this->state('sensor.temperature_other')];
        $this->fake($states, [
            ['entity_id' => 'sensor.temperature_new', 'device_id' => 'new-device', 'name' => 'New device'],
            ['entity_id' => 'sensor.temperature_other', 'device_id' => 'physical-device-1', 'name' => 'Retired device'],
        ]);
        try {
            app(RemoteSensorImport::class)->import($admin, ['sensor.temperature_new', 'sensor.temperature_other']);
            $this->fail('Import into retired device accepted');
        } catch (MeasurementException $exception) {
            $this->assertSame('measurements.errors.deviceRetired', $exception->errorCode);
        }
        $this->assertDatabaseCount('assets', 1);
        $this->assertDatabaseCount('sensors', 1);
        $this->assertDatabaseCount('home_assistant_links', 1);
    }

    public function test_import_marks_substrate_moisture_without_confusing_ambient_humidity(): void
    {
        $this->fake([
            $this->state('sensor.soil', '20', ['attributes' => ['device_class' => 'moisture', 'unit_of_measurement' => '%']]),
            $this->state('sensor.air', '50', ['attributes' => ['device_class' => 'humidity', 'unit_of_measurement' => '%']]),
        ]);
        app(RemoteSensorImport::class)->import($this->admin(), ['sensor.soil', 'sensor.air']);
        $types = MeasurementType::get()->keyBy('name');
        $this->assertSame('substrate_moisture', $types['moisture (%)']->nature);
        $this->assertSame('air_humidity', $types['humidity (%)']->nature);
    }

    public function test_whole_device_import_includes_binary_entities_and_fills_partial_devices(): void
    {
        $states = [$this->state(), $this->state('sensor.humidity', '45', ['attributes' => ['friendly_name' => 'Humidity', 'unit_of_measurement' => '%', 'device_class' => 'humidity']]),
            $this->state('switch.pump', 'off', ['attributes' => ['friendly_name' => 'Pump switch']]), $this->state('sensor.description', 'on')];
        $this->fake([$states[0]]);
        $actor = $this->admin();
        app(RemoteSensorImport::class)->import($actor, ['sensor.temperature']);
        $this->fake($states);
        $this->actingAs($actor)->getJson('/api/v1/integrations/home-assistant/entities?search=humidity')->assertOk()->assertJsonPath('meta.total', 1)
            ->assertJsonPath('data.0.id', 'device:physical-device-1')->assertJsonPath('data.0.entityCount', 3)->assertJsonPath('data.0.importedCount', 1)->assertJsonPath('data.0.imported', false);
        $this->postJson('/api/v1/integrations/home-assistant/import', ['device_ids' => ['device:physical-device-1']])->assertCreated()->assertJsonPath('data.devicesCreated', 0)->assertJsonPath('data.sensorsCreated', 2)->assertJsonPath('data.alreadyImported', 1);
        $this->assertDatabaseCount('assets', 1);
        $this->assertDatabaseCount('sensors', 3);
        $this->assertSame('binary', HomeAssistantLink::where('entity_id', 'switch.pump')->firstOrFail()->sensor->measurementType->nature);
        $this->assertSame('0', app(HomeAssistantClient::class)->states()[2]['state']);
        $link = HomeAssistantLink::where('entity_id', 'switch.pump')->firstOrFail();
        $this->assertSame('stored', app(RemoteSensorCollector::class)->collect($link)['outcome']);
        $this->assertDatabaseHas('measurements', ['sensor_id' => $link->sensor_id, 'value' => '0.000000000']);
        $event = [...$states[2], 'state' => 'on', 'last_reported' => now()->subSecond()->toISOString()];
        $this->assertSame('stored', app(RemoteSensorCollector::class)->collect($link, null, $event)['outcome']);
        $this->assertDatabaseHas('measurements', ['sensor_id' => $link->sensor_id, 'value' => '1.000000000']);

    }

    public function test_converting_an_imported_switch_to_a_pump_binds_it_once_without_starting_it(): void
    {
        $this->fake([$this->state('switch.irrigation', 'off')]);
        $this->actingAs($this->admin())->postJson('/api/v1/integrations/home-assistant/import', ['device_ids' => ['device:physical-device-1']])->assertCreated();
        $link = HomeAssistantLink::sole();
        $url = '/api/v1/assets/'.$link->sensor->asset_id;
        $this->patchJson($url, ['category' => 'pump', 'pump_control' => null])->assertOk()
            ->assertJsonPath('data.pumpControl.entity', 'switch.irrigation')->assertJsonPath('data.pumpControl.mode', 'auto')
            ->assertJsonPath('data.canActivate', true);
        $this->assertDatabaseCount('pump_activations', 0);
        $this->patchJson($url, ['pump_control' => null])->assertOk();
        $this->patchJson($url, ['category' => 'pump', 'name' => 'Renamed pump'])->assertOk()->assertJsonPath('data.pumpControl', null);
        Http::assertNotSent(fn ($request) => str_contains($request->url(), '/services/'));
    }

    public function test_converting_a_switch_does_not_guess_between_outputs_even_with_a_partial_import(): void
    {
        $this->fake([$this->state('switch.first', 'off')]);
        $admin = $this->admin();
        app(RemoteSensorImport::class)->import($admin, ['switch.first']);
        $this->fake([$this->state('switch.first', 'off'), $this->state('switch.second', 'off')]);
        $url = '/api/v1/assets/'.HomeAssistantLink::sole()->sensor->asset_id;
        $this->actingAs($admin)->patchJson($url, ['category' => 'pump'])->assertOk()
            ->assertJsonPath('data.pumpControl', null)->assertJsonPath('data.canActivate', false);
    }

    public function test_water_valve_discovery_import_and_readings_use_the_pump_control_only(): void
    {
        $state = $this->state('valve.irrigation', 'closed', ['attributes' => ['friendly_name' => 'Irrigation', 'device_class' => 'water', 'supported_features' => 3]]);
        $this->fake([$state]);
        $this->actingAs($this->admin())->getJson('/api/v1/integrations/home-assistant/entities?search=irrigation')
            ->assertOk()->assertJsonPath('data.0.category', 'pump')->assertJsonPath('data.0.available', true);
        $this->postJson('/api/v1/integrations/home-assistant/import', ['device_ids' => ['device:physical-device-1']])
            ->assertCreated()->assertJsonPath('data.sensorsCreated', 1);
        $link = HomeAssistantLink::sole();
        $this->assertSame('valve.irrigation', $link->control_entity);
        $this->assertSame('binary', $link->sensor->measurementType->nature);
        $this->assertSame('stored', app(RemoteSensorCollector::class)->collect($link)['outcome']);
        $this->assertDatabaseHas('measurements', ['sensor_id' => $link->sensor_id, 'value' => '0.000000000']);
        $event = [...$state, 'state' => 'open', 'last_reported' => now()->subSecond()->toISOString()];
        $this->assertSame('stored', app(RemoteSensorCollector::class)->collect($link, null, $event)['outcome']);
        $this->assertDatabaseHas('measurements', ['sensor_id' => $link->sensor_id, 'value' => '1.000000000']);
        $controls = app(SensorSwitchControl::class);
        $sensors = $link->sensor->newCollection([$link->sensor]);
        $this->assertTrue($controls->describe($sensors)[$link->sensor_id]['canControl']);
        $this->getJson('/api/v1/integrations/home-assistant/links')->assertOk()
            ->assertJsonPath('data.0.sensor.switchControl.kind', 'pump')
            ->assertJsonPath('data.0.sensor.switchControl.canControl', true);
        $this->patchJson('/api/v1/assets/'.$link->sensor->asset_id, ['pump_control' => [
            'provider' => 'home_assistant', 'entity' => $state['entity_id'], 'mode' => 'timer', 'seconds' => 20,
        ]])->assertOk()->assertJsonPath('data.canActivate', true);
        $link->sensor->refresh();
        $this->assertSame(['kind' => 'pump', 'canControl' => true], $controls->describe($sensors)[$link->sensor_id]);
        $this->getJson('/api/v1/power-targets?provider=home_assistant')->assertOk()->assertJsonCount(0, 'data');
        $this->postJson('/api/v1/integrations/home-assistant/import', ['device_ids' => ['device:physical-device-1']])->assertCreated();
        $this->assertSame('timer', $link->sensor->device->fresh()->pump_control['mode']);
        $this->patchJson('/api/v1/assets/'.$link->sensor->asset_id, ['pump_control' => null])->assertOk();
        $this->postJson('/api/v1/integrations/home-assistant/import', ['device_ids' => ['device:physical-device-1']])->assertCreated();
        $this->assertNull($link->sensor->device->fresh()->pump_control);
        Http::assertNotSent(fn ($request) => str_contains($request->url(), '/services/'));
    }

    public function test_first_valid_valve_poll_restores_control_on_an_already_attached_pump_without_starting_it(): void
    {
        $state = $this->state('valve.irrigation', 'closed', ['attributes' => ['device_class' => 'water', 'supported_features' => 3]]);
        $this->fake([$state]);
        $admin = $this->admin();
        $this->actingAs($admin)->postJson('/api/v1/integrations/home-assistant/import', ['device_ids' => ['device:physical-device-1']])->assertCreated();
        $link = HomeAssistantLink::sole();
        $asset = $link->sensor->device;
        // The previous collector rejected "closed" as an invalid numeric reading.
        $link->update(['control_entity' => null, 'last_error' => 'measurements.errors.invalidValue']);
        $asset->update(['pump_control' => null]);
        $plant = app(PlantTracking::class)->create($admin, ['request_id' => (string) Str::uuid(), 'strain_id' => Strain::create(['name' => 'Test'])->id,
            'location' => ['type' => 'site', 'id' => Site::create(['name' => 'Site'])->id]]);
        $url = '/api/v1/plants/'.$plant->id;
        $this->patchJson($url, ['version' => $plant->version, 'device_ids' => [$asset->id]])->assertOk()->assertJsonPath('data.devices.0.canActivate', false);

        $collector = app(RemoteSensorCollector::class);
        $this->assertSame('stored', $collector->collect($link)['outcome']);
        $this->getJson($url)->assertOk()->assertJsonPath('data.devices.0.id', $asset->id)
            ->assertJsonPath('data.devices.0.canActivate', true)->assertJsonPath('data.measurements.0.switchControl.canControl', true);
        $this->assertSame('valve.irrigation', $asset->fresh()->pump_control['entity']);
        $this->patchJson('/api/v1/assets/'.$asset->id, ['pump_control' => null])->assertOk();
        $collector->collect($link->fresh());
        $this->assertNull($asset->fresh()->pump_control);
        Http::assertNotSent(fn ($request) => str_contains($request->url(), '/services/'));
    }

    public function test_import_does_not_guess_which_valve_to_use_on_a_multiple_output_pump(): void
    {
        $valve = $this->state('valve.first', 'closed', ['attributes' => ['device_class' => 'water', 'supported_features' => 3]]);
        $this->fake([$valve, [...$valve, 'entity_id' => 'valve.second']]);
        $this->actingAs($this->admin())->postJson('/api/v1/integrations/home-assistant/import', ['device_ids' => ['device:physical-device-1']])
            ->assertCreated()->assertJsonPath('data.sensorsCreated', 2);
        $link = HomeAssistantLink::firstOrFail();
        $this->assertNull($link->sensor->device->pump_control);
        $link->update(['control_entity' => null, 'last_error' => 'measurements.errors.invalidValue']);
        $this->assertSame('stored', app(RemoteSensorCollector::class)->collect($link)['outcome']);
        $this->assertNull($link->sensor->device->fresh()->pump_control);
        $this->getJson('/api/v1/integrations/home-assistant/links')->assertOk()
            ->assertJsonPath('data.0.sensor.switchControl.canControl', false)
            ->assertJsonPath('data.1.sensor.switchControl.canControl', false);
    }

    public function test_whole_device_import_accepts_long_orphan_entity_ids_without_overflowing_device_keys(): void
    {
        $entity = 'sensor.'.str_repeat('a', 248);
        $this->fake([$this->state($entity)], [['entity_id' => $entity, 'device_id' => null, 'name' => null]]);
        $key = 'entity:'.hash('sha256', $entity);
        $this->actingAs($this->admin())->getJson('/api/v1/integrations/home-assistant/entities')->assertOk()->assertJsonPath('data.0.id', $key);
        $this->postJson('/api/v1/integrations/home-assistant/import', ['device_ids' => [$key]])->assertCreated()->assertJsonPath('data.sensorsCreated', 1);
        $this->postJson('/api/v1/integrations/home-assistant/import', ['device_ids' => [$key]])->assertCreated()->assertJsonPath('data.alreadyImported', 1);
        $this->assertDatabaseHas('home_assistant_devices', ['source_key' => $key]);
        $this->assertDatabaseCount('assets', 1);
    }

    public function test_location_tiles_skip_detached_channels_until_reimport_or_source_replacement(): void
    {
        $admin = $this->admin();
        $link = $this->imported($admin);
        $site = Site::create(['name' => 'Location']);
        $this->placeAsset($link->sensor->device, ['site_id' => $site->id]);
        $dashboard = app(LocationDashboardMeasurements::class);
        $count = fn () => $dashboard->readings($site, [['type' => 'site', 'id' => $site->id]])['meta'][0]['total'];
        $this->assertSame(1, $count());
        $import = app(RemoteSensorImport::class);
        $import->remove($admin, $link, 1);
        $this->assertSame(0, $count());
        $this->assertFalse($dashboard->locations($site)->exists());
        $import->import($admin, ['sensor.temperature']);
        $this->assertSame(1, $count());
        $import->remove($admin, $link, 3);
        HttpMeasurementSource::create(['sensor_id' => $link->sensor_id, 'issuer_id' => $admin->id, 'issuer_version' => 0, 'token_hash' => hash('sha256', 'fictional-secret'), 'expires_at' => now()->addDay(), 'is_enabled' => true]);
        $this->assertSame(1, $count());
        $this->registry([['physical-device-1', null, 0, 0]]);
        $this->actingAs($admin)->postJson('/api/v1/integrations/home-assistant/devices/check', ['asset_ids' => [$link->sensor->asset_id]])
            ->assertOk()->assertJsonPath('data.0.status', 'missing')->assertJsonPath('data.0.revision', null);
    }

    private function registry(array $rows, int $status = 200): void
    {
        Http::swap(new Factory);
        Http::preventStrayRequests();
        Http::fake(['https://ha.example.test/api/template' => fn () => Http::response($rows, $status)]);
    }

    public function test_registry_absence_is_distinct_from_an_offline_device_and_failed_checks(): void
    {
        $admin = $this->admin();
        $link = $this->imported($admin);
        $id = $link->sensor->asset_id;
        $url = '/api/v1/integrations/home-assistant/devices/check';
        $data = ['asset_ids' => [$id]];
        $this->actingAs(User::factory()->create())->postJson($url, $data)->assertForbidden();
        $restricted = User::factory()->create(['permission_grants' => ['integrations.manage'], 'location_access' => []]);
        $this->actingAs($restricted)->postJson($url, $data)->assertForbidden();
        $this->actingAs($admin);
        $this->registry([['physical-device-1', 'physical-device-1', 1, 0]]);
        $this->postJson($url, $data)->assertOk()->assertJsonPath('data.0.status', 'unavailable')->assertJsonPath('data.0.revision', null);
        $this->registry([['physical-device-1', 'physical-device-1', 0, 0]]);
        $this->postJson($url, $data)->assertOk()->assertJsonPath('data.0.status', 'unavailable');
        $this->registry([['physical-device-1', 'physical-device-1', 2, 1]]);
        $this->postJson($url, $data)->assertOk()->assertJsonCount(0, 'data');
        $this->registry([['other', null, 0, 0]]);
        $this->postJson($url, $data)->assertStatus(503);
        $this->registry([], 503);
        $this->postJson($url, $data)->assertStatus(503);
        $this->assertDatabaseCount('home_assistant_links', 1);
    }

    public function test_absent_device_removal_includes_all_pages_and_paused_channels_and_preserves_history(): void
    {
        $admin = $this->admin();
        $this->fake([$this->state(), $this->state('sensor.second')]);
        $import = app(RemoteSensorImport::class);
        $import->import($admin, ['sensor.temperature', 'sensor.second']);
        $link = HomeAssistantLink::firstOrFail();
        $other = HomeAssistantLink::where('id', '!=', $link->id)->sole();
        $asset = $link->sensor->device;
        $site = Site::create(['name' => 'Location']);
        $this->placeAsset($asset, ['site_id' => $site->id]);
        $plant = app(PlantTracking::class)->create($admin, ['request_id' => (string) Str::uuid(), 'strain_id' => Strain::create(['name' => 'Test'])->id, 'location' => ['type' => 'site', 'id' => $site->id], 'device_ids' => [$asset->id], 'planned' => true]);
        $this->travel(20)->seconds();
        $this->fake([$this->state($link->entity_id)]);
        $this->assertSame('stored', app(RemoteSensorCollector::class)->collect($link)['outcome']);
        $import->toggle($admin, $other, ['version' => 1, 'is_enabled' => false]);
        $this->actingAs($admin)->getJson('/api/v1/integrations/home-assistant/links?per_page=1')->assertJsonCount(1, 'data');
        $this->registry([['physical-device-1', null, 0, 0]]);
        $url = '/api/v1/integrations/home-assistant/devices/';
        $revision = $this->postJson($url.'check', ['asset_ids' => [$asset->id]])->assertOk()
            ->assertJsonPath('data.0.status', 'missing')->assertJsonPath('data.0.channels', 2)->assertJsonPath('data.0.plants', 1)->json('data.0.revision');
        $this->deleteJson($url.$asset->id, ['revision' => $revision])->assertNoContent();
        $this->assertSame(2, HomeAssistantLink::onlyTrashed()->where('is_enabled', false)->count());
        $this->assertSame(0, $asset->sensors()->where('is_enabled', true)->count());
        $this->assertSame('retired', $asset->fresh()->status->value);
        $this->assertSame(0, $asset->locations()->count());
        $this->assertSame(0, $plant->devices()->count());
        $this->assertSame($site->id, Measurement::sole()->location_snapshot['site']['id']);
        $this->assertSame('skipped', app(RemoteSensorCollector::class)->collect($link)['outcome']);
    }

    public function test_removal_rechecks_the_registry_and_rejects_stale_or_unauthorized_requests(): void
    {
        $admin = $this->admin();
        $link = $this->imported($admin);
        $id = $link->sensor->asset_id;
        $this->registry([['physical-device-1', null, 0, 0]]);
        $url = '/api/v1/integrations/home-assistant/devices/';
        $revision = $this->actingAs($admin)->postJson($url.'check', ['asset_ids' => [$id]])->assertOk()->json('data.0.revision');
        $this->actingAs(User::factory()->create())->deleteJson($url.$id, ['revision' => $revision])->assertForbidden();
        $this->actingAs($admin)->deleteJson($url.$id, [])->assertUnprocessable();
        $this->registry([['physical-device-1', 'physical-device-1', 1, 0]]);
        $this->deleteJson($url.$id, ['revision' => $revision])->assertConflict();
        $this->registry([], 503);
        $this->deleteJson($url.$id, ['revision' => $revision])->assertStatus(503);
        $this->registry([['physical-device-1', null, 0, 0]]);
        app(RemoteSensorImport::class)->toggle($admin, $link, ['version' => 1, 'is_enabled' => false]);
        $this->deleteJson($url.$id, ['revision' => $revision])->assertConflict();
        $this->assertSame('active', $link->sensor->device->status->value);
        $this->assertSame(1, HomeAssistantLink::count());
    }

    public function test_after_assignment_an_unchanged_state_uses_a_real_new_report_once(): void
    {
        $link = $this->imported($this->admin());
        $old = $this->state();
        $this->fake([$old]);
        $collector = app(RemoteSensorCollector::class);
        $collector->collect($link);
        $site = Site::create(['name' => 'New location']);
        $this->placeAsset($link->sensor->device, ['site_id' => $site->id]);
        $this->travel(20)->seconds();
        $report = $this->state(extra: ['device_id' => 'physical-device-1']);
        Http::swap(new Factory);
        Http::preventStrayRequests();
        Http::fake([
            '*/api/states/sensor.temperature' => fn () => Http::response($old),
            '*/api/template' => Http::sequence()->push([...$old, 'device_id' => 'physical-device-1'])->push($report),
            '*/api/services/homeassistant/update_entity' => Http::response([]),
        ]);
        $this->assertSame('stored', $collector->collect($link)['outcome']);
        $this->assertSame('duplicate', $collector->collect($link)['outcome']);
        $this->assertDatabaseCount('measurements', 2);
        $latest = Measurement::orderByDesc('observed_at')->firstOrFail();
        $this->assertSame($report['last_reported'], $latest->observed_at->toISOString());
        $this->assertSame($site->id, $latest->location_snapshot['site']['id']);
        $this->assertNull(Measurement::orderBy('observed_at')->firstOrFail()->location_snapshot);
        Http::assertSentCount(5);
    }

    public function test_a_refresh_with_no_new_report_preserves_the_original_time_and_limits_retries(): void
    {
        $admin = $this->admin();
        $old = $this->state('switch.pump', 'off', ['attributes' => ['friendly_name' => 'Pump']]);
        $this->fake([$old]);
        app(RemoteSensorImport::class)->import($admin, ['switch.pump']);
        $link = HomeAssistantLink::sole();
        $this->placeAsset($link->sensor->device, ['site_id' => Site::create(['name' => 'Location'])->id]);
        Http::swap(new Factory);
        Http::preventStrayRequests();
        Http::fake([
            '*/api/states/switch.pump' => fn () => Http::response($old),
            '*/api/template' => fn () => Http::response([...$old, 'device_id' => 'physical-device-1']),
            '*/api/services/homeassistant/update_entity' => fn () => Http::response([]),
        ]);
        $collector = app(RemoteSensorCollector::class);
        $this->assertSame('stored', $collector->collect($link)['outcome']);
        $this->assertSame('duplicate', $collector->collect($link)['outcome']);
        $reading = Measurement::sole();
        $this->assertSame($old['last_reported'], $reading->observed_at->toISOString());
        $this->assertNull($reading->location_snapshot);
        Http::assertSent(fn ($request) => str_ends_with($request->url(), '/homeassistant/update_entity')
            && $request->data() === ['entity_id' => ['switch.pump']]);
        Http::assertSentCount(5);
    }

    public function test_a_stale_or_reassigned_entity_never_fabricates_a_new_measurement(): void
    {
        $link = $this->imported($this->admin());
        $old = $this->state();
        $this->placeAsset($link->sensor->device, ['site_id' => Site::create(['name' => 'New site'])->id]);
        $this->travel(20)->seconds();
        Http::swap(new Factory);
        Http::preventStrayRequests();
        Http::fake(['*/api/states/*' => Http::response($old), '*/api/template' => Http::response($this->state(extra: ['device_id' => 'other']))]);
        $collector = app(RemoteSensorCollector::class);
        $collector->collect($link);
        $collector->collect($link, null, $old);
        $this->assertNull(Measurement::sole()->location_snapshot);
        Http::assertSentCount(2);
    }
}
