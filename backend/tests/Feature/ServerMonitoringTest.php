<?php

namespace Tests\Feature;

use App\Models\AlertEpisode;
use App\Models\AlertRule;
use App\Models\Asset;
use App\Models\HomeAssistantLink;
use App\Models\HomebridgeLink;
use App\Models\Measurement;
use App\Models\MeasurementType;
use App\Models\MqttMeasurementSource;
use App\Models\Sensor;
use App\Models\Site;
use App\Models\User;
use App\Services\AlertEvaluator;
use App\Services\HttpSourceAdministration;
use App\Services\MonitoringAlerts;
use App\Services\SensorAdministration;
use App\Services\SourceInterruptions;
use App\Services\UiPreferences;
use Database\Seeders\AccessProfileSeeder;
use Illuminate\Foundation\Testing\RefreshDatabase;
use Illuminate\Support\Facades\Http;
use Illuminate\Support\Facades\Redis;
use Illuminate\Support\Str;
use Illuminate\Testing\TestResponse;
use PHPUnit\Framework\Attributes\RequiresPhpExtension;
use Tests\TestCase;

final class ServerMonitoringTest extends TestCase
{
    use RefreshDatabase;

    private const API = 'https://localhost/api/v1/native';

    private User $admin;

    private Site $site;

    private Asset $asset;

    private Sensor $sensor;

    private HomeAssistantLink $link;

    protected function setUp(): void
    {
        parent::setUp();
        Http::preventStrayRequests();
        $this->travelTo(now()->startOfSecond());
        $this->admin = User::factory()->create(['permission_role_ids' => [AccessProfileSeeder::defaultProfile('administrator')->id]]);
        $this->site = Site::create(['name' => 'North']);
        $this->asset = $this->placeAsset(Asset::create(['name' => 'Test lamp', 'category' => 'light']), [
            'site_id' => $this->site->id,
            'power_control' => ['mode' => 'auto', 'on_at' => '12:00', 'off_at' => '18:00', 'timezone' => 'Europe/Paris',
                'entity' => 'light.private_target', 'provider' => 'home_assistant'],
        ]);
        $type = MeasurementType::create(['name' => 'Test type', 'code' => 'test_type', 'unit' => '°C']);
        $this->sensor = app(SensorAdministration::class)->save($this->admin, [
            'device_id' => $this->asset->id, 'name' => 'Temperature', 'channel_key' => 'probe', 'measurement_type_id' => $type->id,
        ]);
        $this->link = HomeAssistantLink::create(['sensor_id' => $this->sensor->id,
            'instance_key' => hash('sha256', 'private_instance'), 'entity_id' => 'sensor.private_target', 'last_error' => 'private_error']);
    }

    private function connect(User $user): void
    {
        $login = $this->postJson(self::API.'/login', ['email' => $user->email, 'password' => 'password', 'label' => 'Desktop']);
        $this->withToken($login->assertCreated()->json('data.token'));
    }

    private function panel(string $screen, string $id = '', string $search = '', int $page = 1, ?array $values = null): TestResponse
    {
        return $this->postJson(self::API.'/workspace', [
            'screen' => $screen, 'id' => $id, 'search' => $search, 'page' => $page,
            'values' => $values ?? [], 'save' => $values !== null,
        ]);
    }

    private function sample(int $age, string $value, ?Site $site = null, string $quality = 'good'): void
    {
        Measurement::create([
            'sensor_id' => $this->sensor->id, 'home_assistant_link_id' => $this->link->id, 'quality' => $quality,
            'value' => $value, 'unit' => '°C', 'observed_at' => now()->subSeconds($age), 'received_at' => now(),
            'location_snapshot' => ['type' => 'site', 'site' => ['id' => ($site ?? $this->site)->id]],
        ]);
    }

    private function alert(): AlertEpisode
    {
        $rule = app(MonitoringAlerts::class)->save($this->admin, [
            'name' => 'Test limit', 'kind' => 'threshold', 'sensor_id' => $this->sensor->id,
            'severity' => 'critical', 'maximum' => '20', 'max_age_seconds' => 300,
        ]);
        $this->sample(1, '26');
        app(AlertEvaluator::class)->evaluate($rule);

        return AlertEpisode::sole();
    }

    public function test_browse_and_search_equipment_and_paginate_only_authorized_readings(): void
    {
        for ($i = 1; $i <= 21; $i++) {
            $this->sample($i, (string) $i);
        }
        $this->sample(0, '987.65', Site::create(['name' => 'South']));
        $this->connect(User::factory()->create(['location_access' => [['type' => 'site', 'id' => $this->site->id]]]));
        $this->panel('serverMonitoring')->assertOk()->assertJsonMissing(['screen' => 'serverSources']);
        $this->panel('serverHardware', search: 'Lamp')->assertOk()->assertJsonPath('data.rows.0.id', $this->asset->id);
        $this->panel('serverDevice', $this->asset->id)->assertOk()->assertJsonFragment(['detail' => 'North'])
            ->assertJsonFragment(['screen' => 'serverChannels', 'id' => $this->asset->id]);
        $this->panel('serverChannels', $this->asset->id, 'THERM')->assertOk()->assertJsonCount(0, 'data.rows');
        $this->panel('serverChannels', $this->asset->id, 'TEMP')->assertOk()->assertJsonPath('data.rows.0.detail', '1 °C');
        $this->panel('serverChannel', $this->sensor->id)->assertOk()->assertJsonFragment(['detail' => '1 °C'])
            ->assertJsonFragment(['screen' => 'serverReadings', 'id' => $this->sensor->id]);
        $this->panel('serverReadings', $this->sensor->id)->assertOk()->assertJsonCount(20, 'data.rows')
            ->assertJsonPath('data.hasNext', true)->assertJsonPath('data.rows.0.name', '1 °C')
            ->assertJsonPath('data.rows.0.at', now()->subSecond()->getTimestampMs());
        $this->panel('serverReadings', $this->sensor->id, page: 2)->assertOk()
            ->assertJsonPath('data.hasNext', false)->assertJsonPath('data.rows.0.name', '21 °C');
        $this->panel('serverSources')->assertForbidden();
        $this->panel('serverDiagnostics')->assertForbidden();
        $this->panel('serverSource', 'home_assistant:'.$this->link->id)->assertForbidden();
    }

    public function test_favorites_filter_before_pagination_and_recheck_current_and_historical_locations(): void
    {
        $outside = Site::create(['name' => 'Outside']);
        $member = User::factory()->create(['location_access' => [['type' => 'site', 'id' => $this->site->id]]]);
        $this->sample(1, '12.30');
        $this->sample(0, '99', $outside);
        $ids = [$this->sensor->id];
        foreach (range(1, 21) as $index) {
            $sensor = $this->sensor->replicate();
            $sensor->fill(['name' => 'Channel '.$index, 'channel_key' => 'channel_'.$index])->save();
            if ($index <= 20) {
                $ids[] = $sensor->id;
            }
        }
        config(['database.redis.client' => 'mock']);
        Redis::shouldReceive('hget')->with('ui-preferences:'.$member->uuid, 'measurements:pins')
            ->andReturn(json_encode([...$ids, $ids[0], 'invalid', (string) Str::uuid()]));
        $this->connect($member);
        $this->panel('serverMonitoring')->assertOk()->assertJsonFragment(['screen' => 'serverFavorites']);
        $this->panel('serverFavorites')->assertOk()->assertJsonCount(20, 'data.rows')->assertJsonPath('data.hasNext', true);
        $last = $this->panel('serverFavorites', page: 2)->assertOk()->assertJsonCount(1, 'data.rows')
            ->assertJsonPath('data.hasNext', false)->assertJsonPath('data.rows.0.detail', '12.3 °C')->json('data.rows');
        $this->panel('serverFavorites', search: 'TEMP')->assertOk()->assertJsonPath('data.rows', $last);
        $this->panel('serverFavorites', search: '%')->assertOk()->assertJsonCount(0, 'data.rows');
        $this->panel('serverFavorites', $ids[0])->assertUnprocessable();
        $this->panel('serverChannel', $ids[0])->assertOk()->assertJsonFragment(['screen' => 'serverUnpinChannel'])
            ->assertJsonFragment(['screen' => 'serverCompareChannels', 'id' => $ids[0]])->assertJsonMissing(['screen' => 'serverPinChannel']);
        $this->sensor->measurementType->update(['nature' => 'binary']);
        $this->panel('serverChannel', $ids[0])->assertOk()->assertJsonMissing(['screen' => 'serverCompareChannels']);

        $this->placeAsset($this->asset, ['site_id' => $outside->id]);
        $this->panel('serverFavorites')->assertOk()->assertJsonCount(0, 'data.rows');
        foreach (['serverPinChannel', 'serverUnpinChannel'] as $screen) {
            $this->panel($screen, $ids[0])->assertNotFound();
            $this->panel($screen, $ids[0], values: ['confirm' => 'true'])->assertNotFound();
        }
    }

    public function test_pin_confirmation_is_explicit_idempotent_and_retries_concurrent_changes(): void
    {
        $this->connect($this->admin);
        config(['database.redis.client' => 'mock']);
        $id = $this->sensor->id;
        $other = (string) Str::uuid();
        $pins = [];
        $conflict = true;
        $key = app(UiPreferences::class)->key($this->admin);
        Redis::shouldReceive('hget')->with($key, 'measurements:pins')->andReturnUsing(function () use (&$pins) {
            return json_encode($pins);
        });
        Redis::shouldReceive('eval')->times(3)->andReturnUsing(function (...$args) use (&$pins, &$conflict, $other) {
            if ($conflict) {
                $conflict = false;
                $pins = [$other];

                return -1;
            }
            [$guard, $previous, $key, $value] = array_slice($args, -4);
            $this->assertSame(['measurements:pins', json_encode($pins), 'measurements:pins'], [$guard, $previous, $key]);
            $pins = json_decode($value, true);

            return 1;
        });
        $this->panel('serverChannel', $id)->assertOk()->assertJsonFragment(['screen' => 'serverPinChannel', 'id' => $id]);
        foreach (['serverPinChannel' => [$other, $id], 'serverUnpinChannel' => [$other]] as $screen => $expected) {
            $this->panel($screen, $id)->assertOk()->assertJsonPath('data.subject', 'Temperature · Test lamp')
                ->assertJsonPath('data.values.confirm', 'false');
            $this->panel($screen, $id, values: ['confirm' => 'false'])->assertUnprocessable();
            $this->panel($screen, $id, values: ['confirm' => 'true', 'id' => $other])->assertUnprocessable();
            for ($attempt = 0; $attempt < 2; $attempt++) {
                $this->panel($screen, $id, values: ['confirm' => 'true'])->assertOk()->assertJsonPath('data.saved', true);
                $this->assertSame($expected, $pins);
            }
        }
    }

    #[RequiresPhpExtension('redis')]
    public function test_native_pins_share_the_web_preference_and_its_budget_without_displacing_unrelated_values(): void
    {
        $this->connect($this->admin);
        $preferences = app(UiPreferences::class);
        $key = $preferences->key($this->admin);
        $ids = array_map(fn () => (string) Str::uuid(), range(1, 100));
        try {
            $this->panel('serverFavorites')->assertOk()->assertJsonPath('data.rows', [
                ['label' => 'serverNoFavorites', 'screen' => 'serverChannels'],
            ]);
            $preferences->update($this->admin, [
                ['key' => 'measurements:pins', 'value' => $ids],
                ['key' => 'measurements:site', 'value' => $this->site->id],
            ]);
            $bytes = (int) Redis::get($key.':bytes');
            $this->panel('serverPinChannel', $this->sensor->id, values: ['confirm' => 'true'])->assertOk();
            $values = $preferences->read($this->admin);
            $this->assertSame([...array_slice($ids, 1), $this->sensor->id], $values['measurements:pins']);
            $this->assertSame($this->site->id, $values['measurements:site']);
            $this->assertSame($bytes, (int) Redis::get($key.':bytes'));
            $this->panel('serverUnpinChannel', $this->sensor->id, values: ['confirm' => 'true'])->assertOk();
            $this->assertSame(array_slice($ids, 1), $preferences->read($this->admin)['measurements:pins']);
            $this->assertLessThan($bytes, (int) Redis::get($key.':bytes'));
        } finally {
            Redis::del($key, $key.':bytes');
        }
    }

    public function test_alert_acknowledgment_requires_confirmation_and_preserves_audit_identity(): void
    {
        $episode = $this->alert();
        $member = User::factory()->create();
        $this->connect($member);
        $this->panel('serverAlerts', search: 'LIMIT')->assertOk()->assertJsonPath('data.rows.0.id', $episode->id);
        $this->panel('serverAlerts', search: '%')->assertOk()->assertJsonCount(0, 'data.rows');
        $this->panel('serverRules', $this->sensor->id, 'test')->assertOk()->assertJsonPath('data.rows.0.id', $episode->alert_rule_id);
        $this->panel('serverRule', $episode->alert_rule_id)->assertOk()->assertJsonFragment(['detail' => '20 °C'])
            ->assertJsonMissing(['screen' => 'serverEditThreshold']);
        $this->panel('serverEditThreshold', $episode->alert_rule_id.':1')->assertForbidden();
        $this->panel('serverAlert', $episode->id)->assertOk()->assertJsonFragment(['screen' => 'serverAcknowledge']);
        $this->panel('serverAcknowledge', $episode->id)->assertOk()->assertJsonPath('data.values.confirm', 'false');
        $this->panel('serverAcknowledge', $episode->id, values: ['confirm' => 'false'])->assertUnprocessable();
        $this->panel('serverAlert', $episode->id, values: ['confirm' => 'true'])->assertUnprocessable();
        $this->assertNull($episode->fresh()->acknowledged_at);
        $this->panel('serverAcknowledge', $episode->id, values: ['confirm' => 'true'])->assertOk()->assertJsonPath('data.saved', true);
        $this->assertSame($member->id, $episode->fresh()->acknowledged_by);
        $this->panel('serverAlert', $episode->id)->assertOk()->assertJsonMissing(['screen' => 'serverAcknowledge'])
            ->assertJsonFragment(['label' => 'serverAcknowledged']);
    }

    public function test_operators_edit_thresholds_and_missing_reading_delays_with_optimistic_locking(): void
    {
        $episode = $this->alert();
        $missing = app(MonitoringAlerts::class)->save($this->admin, [
            'name' => 'Missing sample', 'kind' => 'missing', 'sensor_id' => $this->sensor->id,
            'severity' => 'warning', 'delay_seconds' => 600,
        ]);
        $this->connect(User::factory()->create(['permission_grants' => ['alerts.manage'],
            'location_access' => [['type' => 'site', 'id' => $this->site->id]]]));
        $id = $episode->alert_rule_id.':1';
        $this->panel('serverRule', $episode->alert_rule_id)->assertOk()->assertJsonFragment(['screen' => 'serverEditThreshold', 'id' => $id]);
        $this->panel('serverEditMissing', $id)->assertUnprocessable();
        $fields = $this->panel('serverEditThreshold', $id)->assertOk()->assertJsonPath('data.values.minimum', '')
            ->assertJsonPath('data.values.maximum', '20')->json('data.values');
        foreach ([
            ['minimum' => '22'], ['maximum' => ''], ['is_enabled' => 'yes'], ['severity' => 'other'],
            ['sensor_id' => $this->sensor->id], ['max_age_seconds' => '119'], ['name' => ''],
        ] as $invalid) {
            $this->panel('serverEditThreshold', $id, values: [...$fields, ...$invalid])->assertUnprocessable();
        }
        $this->assertNull($episode->fresh()->resolved_at);
        $valid = [...$fields, 'minimum' => '-2,5', 'maximum' => '', 'severity' => 'info', 'max_age_seconds' => '450'];
        $this->panel('serverEditThreshold', $id, values: $valid)->assertOk()->assertJsonPath('data.saved', true);
        $this->panel('serverEditThreshold', $id, values: $valid)->assertConflict();
        $this->assertSame('rule_changed', $episode->fresh()->resolution);
        $this->assertDatabaseHas('alert_rules', [
            'id' => $episode->alert_rule_id, 'minimum' => '-2.500000000', 'maximum' => null,
            'severity' => 'info', 'max_age_seconds' => 450, 'version' => 2,
        ]);
        $id = $missing->id.':1';
        $fields = $this->panel('serverEditMissing', $id)->assertOk()->assertJsonPath('data.values.delay_seconds', '600')->json('data.values');
        $this->panel('serverEditMissing', $id, values: [...$fields, 'delay_seconds' => '86401'])->assertUnprocessable();
        $this->panel('serverEditMissing', $id, values: [...$fields, 'is_enabled' => 'false', 'delay_seconds' => '720'])->assertOk();
        $this->assertFalse($missing->fresh()->is_enabled);
        $this->assertSame(720, $missing->fresh()->delay_seconds);
        Http::assertNothingSent();
        $this->assertDatabaseCount('device_commands', 0);
    }

    public function test_rule_creation_from_both_entry_points_uses_the_selected_channel_and_web_defaults(): void
    {
        $this->connect(User::factory()->create(['permission_grants' => ['alerts.manage'],
            'location_access' => [['type' => 'site', 'id' => $this->site->id]]]));
        $this->panel('serverRules')->assertOk()->assertJsonPath('data.rows.0.screen', 'serverChooseRuleChannel');
        $this->panel('serverChooseRuleChannel', search: '%')->assertOk()->assertJsonCount(0, 'data.rows');
        $id = $this->panel('serverChooseRuleChannel', search: 'LAMP')->assertOk()->assertJsonPath('data.searchable', true)
            ->assertJsonPath('data.rows.0.screen', 'serverNewRule')->assertJsonPath('data.rows.0.detail', 'Test lamp · °C')
            ->assertDontSee('private_target')->json('data.rows.0.id');
        $this->assertSame($this->sensor->id, $id);
        $this->panel('serverNewRule', $id)->assertOk()->assertJsonFragment(['screen' => 'serverAddThreshold', 'id' => $id])
            ->assertJsonFragment(['screen' => 'serverAddMissing', 'id' => $id]);
        $fields = $this->panel('serverAddThreshold', $id)->assertOk()->assertJsonPath('data.subject', 'Temperature °C')
            ->assertJsonPath('data.values', [
                'name' => '', 'severity' => 'warning', 'is_enabled' => 'true',
                'minimum' => '', 'maximum' => '', 'max_age_seconds' => '600',
            ])->json('data.values');
        $this->panel('serverAddThreshold', $id, values: [...$fields, 'name' => 'Low', 'minimum' => '-1,5'])
            ->assertOk()->assertJsonPath('data.saved', true);
        $this->assertDatabaseHas('alert_rules', [
            'sensor_id' => $id, 'name' => 'Low', 'kind' => 'threshold', 'minimum' => '-1.500000000',
            'maximum' => null, 'max_age_seconds' => 600, 'delay_seconds' => null,
            'severity' => 'warning', 'version' => 1, 'last_result' => 'waiting',
        ]);
        $this->panel('serverChannel', $id)->assertOk()->assertJsonFragment(['screen' => 'serverRules', 'id' => $id]);
        $this->panel('serverRules', $id)->assertOk()->assertJsonPath('data.rows.0.screen', 'serverNewRule')
            ->assertJsonPath('data.rows.0.id', $id)->assertJsonPath('data.rows.1.name', 'Low');
        $fields = $this->panel('serverAddMissing', $id)->assertOk()->assertJsonPath('data.values', [
            'name' => '', 'severity' => 'warning', 'is_enabled' => 'true', 'delay_seconds' => '300',
        ])->json('data.values');
        $this->panel('serverAddMissing', $id, values: [...$fields, 'name' => 'Silent', 'severity' => 'info', 'is_enabled' => 'false'])
            ->assertOk()->assertJsonPath('data.saved', true);
        $this->assertDatabaseHas('alert_rules', [
            'sensor_id' => $id, 'name' => 'Silent', 'kind' => 'missing', 'delay_seconds' => 300,
            'max_age_seconds' => null, 'severity' => 'info', 'version' => 1, 'last_result' => 'disabled',
        ]);
        $this->assertDatabaseCount('alert_episodes', 0);
        $this->assertDatabaseCount('device_commands', 0);
        Http::assertNothingSent();
    }

    public function test_creating_rules_rejects_spoofed_fields_invalid_bounds_and_misrouted_submissions(): void
    {
        $this->connect($this->admin);
        $id = $this->sensor->id;
        $threshold = $this->panel('serverAddThreshold', $id)->assertOk()->json('data.values');
        $threshold['name'] = 'Limit';
        foreach ([
            [], ['minimum' => '10', 'maximum' => '9'], ['maximum' => 'NaN'],
            ['maximum' => '4', 'max_age_seconds' => '119'], ['maximum' => '4', 'is_enabled' => 'yes'],
            ['maximum' => '4', 'version' => '99'], ['maximum' => '4', 'kind' => 'missing'],
        ] as $invalid) {
            $this->panel('serverAddThreshold', $id, values: [...$threshold, ...$invalid])->assertUnprocessable();
        }
        $missing = $this->panel('serverAddMissing', $id)->assertOk()->json('data.values');
        $missing['name'] = 'Silent';
        foreach ([['delay_seconds' => '86401'], ['sensor_id' => $id], ['maximum' => '10'], ['severity' => 'bad']] as $invalid) {
            $this->panel('serverAddMissing', $id, values: [...$missing, ...$invalid])->assertUnprocessable();
        }
        $this->panel('serverAddMissing', $id.':1', values: $missing)->assertUnprocessable();
        $this->panel('serverChooseRuleChannel', $id)->assertUnprocessable();
        $this->panel('serverNewRule', $id, values: $missing)->assertUnprocessable();
        $this->panel('serverAddMissing', $id, page: 2)->assertUnprocessable();
        unset($missing['is_enabled']);
        $this->panel('serverAddMissing', $id, values: $missing)->assertUnprocessable();
        $this->assertDatabaseCount('alert_rules', 0);
    }

    public function test_channel_choices_are_paged_and_permissions_and_location_scope_apply_to_direct_links(): void
    {
        for ($i = 1; $i <= 20; $i++) {
            app(SensorAdministration::class)->save($this->admin, [
                'name' => "Sample $i", 'device_id' => $this->asset->id, 'channel_key' => "probe-$i",
                'measurement_type_id' => $this->sensor->measurement_type_id,
            ]);
        }
        $id = $this->sensor->id;
        $this->connect($this->admin);
        $this->panel('serverChooseRuleChannel')->assertOk()->assertJsonCount(20, 'data.rows')->assertJsonPath('data.hasNext', true);
        $this->panel('serverChooseRuleChannel', page: 2)->assertOk()->assertJsonCount(1, 'data.rows')->assertJsonPath('data.rows.0.id', $id);
        $this->panel('serverRules', page: 2)->assertOk()->assertJsonCount(0, 'data.rows');
        $values = $this->panel('serverAddMissing', $id)->assertOk()->json('data.values');
        $values['name'] = 'Unauthorized';
        $this->connect(User::factory()->create());
        $this->panel('serverRules')->assertOk()->assertJsonCount(0, 'data.rows');
        $this->panel('serverRules', $id)->assertOk()->assertJsonCount(0, 'data.rows');
        $this->panel('serverChooseRuleChannel')->assertForbidden();
        $this->panel('serverNewRule', $id)->assertForbidden();
        $this->panel('serverAddThreshold', $id)->assertForbidden();
        $this->panel('serverAddMissing', $id, values: $values)->assertForbidden();
        $this->connect(User::factory()->create(['permission_grants' => ['alerts.manage'], 'location_access' => []]));
        $this->panel('serverChooseRuleChannel')->assertOk()->assertJsonCount(0, 'data.rows');
        $this->panel('serverNewRule', $id)->assertNotFound();
        $this->panel('serverAddThreshold', $id)->assertNotFound();
        $this->panel('serverAddMissing', $id, values: $values)->assertNotFound();
        $this->assertDatabaseCount('alert_rules', 0);
    }

    public function test_web_and_native_rule_writes_share_the_account_limit_and_read_access_is_preserved(): void
    {
        $this->connect($this->admin);
        $id = $this->sensor->id;
        $fields = $this->panel('serverAddMissing', $id)->assertOk()->json('data.values');
        for ($i = 1; $i <= 29; $i++) {
            $this->panel('serverAddMissing', $id, values: $fields)->assertUnprocessable();
        }
        $this->actingAs($this->admin)->postJson('/api/v1/alert-rules', [
            'name' => 'From web', 'sensor_id' => $id, 'kind' => 'missing', 'severity' => 'warning', 'delay_seconds' => 300,
        ])->assertCreated();
        $rule = AlertRule::sole();
        $fields['name'] = 'From mobile';
        $this->panel('serverAddMissing', $id, values: $fields)->assertStatus(429)->assertHeader('Retry-After');
        $this->panel('serverEditMissing', $rule->id.':1', values: $fields)->assertStatus(429);
        $this->panel('serverRules')->assertOk()->assertJsonFragment(['name' => 'From web']);
        $this->assertDatabaseCount('alert_rules', 1);
        $this->travel(61)->seconds();
        $this->panel('serverAddMissing', $id, values: $fields)->assertOk();
    }

    public function test_diagnostics_use_scoped_provider_statistics_and_safe_collection_metadata(): void
    {
        $channel = fn (string $key) => app(SensorAdministration::class)->save($this->admin, [
            'name' => $key, 'device_id' => $this->asset->id, 'channel_key' => $key,
            'measurement_type_id' => $this->sensor->measurement_type_id,
        ]);
        $this->link->update(['last_attempt_at' => now()->subSecond(), 'last_success_at' => now()->subMinute()]);
        $key = hash('sha256', 'hidden-instance');
        $bridge = HomebridgeLink::create(['sensor_id' => $channel('bridge')->id, 'instance_key' => $key,
            'entity_id' => 'private-target', 'is_enabled' => false]);
        $mqtt = MqttMeasurementSource::create(['sensor_id' => $channel('mqtt')->id, 'instance_key' => $key,
            'topic' => 'private-topic', 'last_error' => 'mqtt.errors.invalidSample', 'last_received_at' => now()]);
        [$http, $token] = app(HttpSourceAdministration::class)->apply($this->admin, [
            'sensor_id' => $channel('http')->id, 'expires_days' => 90,
        ]);
        $this->connect(User::factory()->create(['permission_grants' => ['integrations.manage'],
            'location_access' => [['type' => 'site', 'id' => $this->site->id]]]));
        $stats = $this->panel('serverDiagnostics')->assertOk()->assertJsonPath('data.rows.0.detail', '4')->json('data.rows');
        $providers = ['home_assistant' => $this->link, 'homebridge' => $bridge, 'mqtt' => $mqtt, 'http' => $http];
        foreach ($providers as $kind => $source) {
            $this->assertSame('1', collect($stats)->firstWhere('id', $kind)['detail']);
            $this->panel('serverSources', $kind)->assertOk()->assertJsonCount(1, 'data.rows')
                ->assertJsonPath('data.rows.0.id', $kind.':'.$source->id);
        }
        $this->panel('serverSources', 'issues')->assertOk()->assertJsonMissing(['id' => 'homebridge:'.$bridge->id]);
        $this->panel('serverSources', 'invalid')->assertUnprocessable();
        $this->panel('serverSource', 'home_assistant:'.$this->link->id)->assertOk()
            ->assertJsonFragment(['label' => 'serverLastAttempt', 'at' => now()->subSecond()->getTimestampMs()])
            ->assertJsonFragment(['label' => 'serverLastSuccess', 'at' => now()->subMinute()->getTimestampMs()])
            ->assertJsonFragment(['label' => 'serverLastError', 'badge' => 'serverUnknown'])->assertDontSee('private_error');
        $this->panel('serverSource', 'homebridge:'.$bridge->id)->assertOk()->assertJsonFragment(['badge' => 'serverPaused'])
            ->assertDontSee('private-target');
        $this->panel('serverSource', 'http:'.$http->id)->assertOk()->assertJsonFragment(['badge' => 'enabled'])
            ->assertDontSee($token)->assertDontSee($http->token_hash);
        $this->panel('serverSource', 'mqtt:'.$mqtt->id)->assertOk()->assertJsonFragment(['badge' => 'serverInvalidSample'])
            ->assertJsonFragment(['label' => 'serverLastReceived'])->assertDontSee('private-topic')->assertDontSee($key);
        Http::assertNothingSent();
    }

    public function test_schedule_and_source_diagnostics_are_read_only_and_never_expose_provider_data(): void
    {
        SourceInterruptions::observe('home_assistant', $this->link->id, $this->sensor, 'private_error');
        $this->connect($this->admin);
        $id = 'home_assistant:'.$this->link->id;
        $this->panel('serverAutomation', search: 'lamp')->assertOk()->assertJsonPath('data.rows.0.id', $this->asset->id)
            ->assertJsonPath('data.rows.0.detail', '12:00 – 18:00 · Europe/Paris')->assertDontSee('private_target');
        $this->panel('serverSchedule', $this->asset->id)->assertOk()->assertJsonFragment(['label' => 'serverOn'])->assertDontSee('private_target');
        $this->panel('serverSchedule', $this->asset->id, values: ['confirm' => 'true'])->assertUnprocessable();
        $this->panel('serverSources', search: 'temperature')->assertOk()->assertJsonPath('data.rows.0.id', $id)
            ->assertJsonPath('data.rows.0.warning', true)->assertDontSee('private_error')->assertDontSee('private_target');
        $this->panel('serverSource', $id)->assertOk()->assertJsonFragment(['label' => 'serverOutage'])
            ->assertDontSee('private_target')->assertDontSee($this->link->instance_key)->assertDontSee('private_error');
        $this->panel('serverSource', 'unsupported:'.$this->link->id)->assertUnprocessable();
        Http::assertNothingSent();
        $this->assertDatabaseCount('device_commands', 0);
    }

    public function test_hidden_location_cannot_be_accessed_by_direct_links_or_acknowledged(): void
    {
        $episode = $this->alert();
        $this->connect(User::factory()->create(['permission_grants' => ['integrations.manage'], 'location_access' => []]));
        foreach (['serverAlerts', 'serverRules', 'serverHardware', 'serverChannels', 'serverAutomation', 'serverSources'] as $screen) {
            $this->panel($screen)->assertOk()->assertJsonCount(0, 'data.rows');
        }
        foreach ([
            'serverDevice' => $this->asset->id, 'serverSchedule' => $this->asset->id, 'serverChannel' => $this->sensor->id,
            'serverReadings' => $this->sensor->id, 'serverAlert' => $episode->id, 'serverRule' => $episode->alert_rule_id,
            'serverSource' => 'home_assistant:'.$this->link->id,
        ] as $screen => $id) {
            $this->panel($screen, $id)->assertNotFound();
        }
        $this->panel('serverAcknowledge', $episode->id, values: ['confirm' => 'true'])->assertNotFound();
        $this->panel('serverEditThreshold', $episode->alert_rule_id.':1')->assertNotFound();
        $this->panel('serverDiagnostics')->assertOk()->assertJsonPath('data.rows.0.detail', '0');
        $this->assertNull($episode->fresh()->acknowledged_at);
    }
}
