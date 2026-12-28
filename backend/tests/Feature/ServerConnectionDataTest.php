<?php

namespace Tests\Feature;

use App\Models\ConnectionSetting;
use App\Models\MeasurementPurgeRun;
use App\Models\User;
use App\Services\ConnectionCheck;
use App\Services\ConnectionConfiguration;
use App\Services\InstanceStatus;
use App\Services\NativeDeviceSessions;
use Database\Seeders\AccessProfileSeeder;
use Illuminate\Foundation\Testing\RefreshDatabase;
use Illuminate\Support\Facades\Http;
use Tests\Support\NativePanels;
use Tests\TestCase;

final class ServerConnectionDataTest extends TestCase
{
    use NativePanels;
    use RefreshDatabase;

    private function connect(): User
    {
        Http::preventStrayRequests();
        $actor = User::factory()->create(['name' => 'private-actor',
            'permission_role_ids' => [AccessProfileSeeder::defaultProfile('administrator')->id]]);
        $this->withToken(app(NativeDeviceSessions::class)->login($actor, 'Test client')['token']);

        return $actor;
    }

    public function test_connection_check_requires_current_administrator_exact_target_and_confirmation(): void
    {
        $actor = $this->connect();
        $this->mock(ConnectionCheck::class)->shouldNotReceive('run');
        foreach (['storage', 'homebridge', 'home_assistant', 'mqtt', 'oidc'] as $group) {
            $this->panel('serverConnection', $group)->assertOk()
                ->assertJsonFragment(['screen' => 'serverCheckConnection', 'id' => $group.':1']);
            $this->panel('serverCheckConnection', $group.':1')->assertOk()->assertJsonPath('data.values', ['confirm' => 'false']);
        }
        foreach (['mail', 'push', 'webhook', 'authentication'] as $group) {
            $this->panel('serverConnection', $group)->assertOk()->assertJsonMissing(['screen' => 'serverCheckConnection']);
            $this->panel('serverCheckConnection', $group.':1', ['confirm' => 'true'])->assertNotFound();
        }
        $this->panel('serverCheckConnection', 'homebridge:1', ['confirm' => 'false'])->assertUnprocessable();
        $this->panel('serverCheckConnection', 'homebridge:1', ['confirm' => 'true', 'url' => 'https://other.invalid'])->assertUnprocessable();
        $this->panel('serverCheckConnection', 'homebridge:2', ['confirm' => 'true'])->assertConflict();
        $this->panel('serverCheckConnection', 'homebridge:1:2', ['confirm' => 'true'])->assertUnprocessable();
        $actor->forceFill(['permission_denials' => ['administration.view']])->save();
        $this->panel('serverCheckConnection', 'homebridge:1', ['confirm' => 'true'])->assertForbidden();
        $this->panel('serverCollectionSettings', 'homebridge:1', ['syncEnabled' => 'false'])->assertForbidden();
    }

    public function test_confirmed_check_only_uses_the_saved_read_endpoint_and_sanitizes_its_status(): void
    {
        $this->connect();
        config(['home_assistant.url' => 'https://private-server.invalid', 'home_assistant.token' => 'private-token']);
        Http::fake(['https://private-server.invalid/api/*' => Http::sequence()->push(['message' => 'private-reply'])
            ->push('private-error', 503)]);
        $this->panel('serverCheckConnection', 'home_assistant:1', ['confirm' => 'true'])->assertOk()
            ->assertExactJson(['data' => ['saved' => true]]);
        $this->panel('serverConnection', 'home_assistant')->assertOk()->assertDontSee('private-')
            ->assertJsonFragment(['label' => 'serverCheckLast', 'badge' => 'serverCheckPassed']);
        $this->panel('serverCheckConnection', 'home_assistant:1', ['confirm' => 'true'])->assertStatus(503)
            ->assertDontSee('private-');
        $this->panel('serverConnection', 'home_assistant')->assertOk()->assertDontSee('private-')
            ->assertJsonFragment(['label' => 'serverCheckLast', 'badge' => 'serverFailed', 'warning' => true]);
        $this->connect();
        $this->panel('serverConnection', 'home_assistant')->assertOk()->assertJsonMissing(['label' => 'serverCheckLast']);
        Http::assertSentCount(2);
        foreach (Http::recorded() as [$request]) {
            $this->assertSame('GET', $request->method());
            $this->assertSame('https://private-server.invalid/api/', $request->url());
        }
    }

    public function test_mqtt_collection_changes_only_the_unlocked_switch_and_retention_preview_never_authorizes_deletion(): void
    {
        $this->connect();
        config(['connection_settings.mqtt.MQTT_ENABLED.locked' => false, 'mqtt.enabled' => false]);
        $this->panel('serverConnection', 'mqtt')->assertOk()->assertJsonFragment(['screen' => 'serverMqttSettings', 'id' => 'mqtt:1']);
        $this->panel('serverMqttSettings', 'mqtt:1')->assertOk()->assertJsonPath('data.values.enabled', 'false');
        $fields = ['enabled' => 'true', 'confirm' => 'true'];
        $this->panel('serverMqttSettings', 'mqtt:1', $fields + ['MQTT_TLS' => 'false'])->assertUnprocessable();
        $this->panel('serverMqttSettings', 'mqtt:1', $fields)->assertOk();
        $this->assertSame(['MQTT_ENABLED' => true], ConnectionSetting::findOrFail('mqtt')->values);
        $this->panel('serverMqttSettings', 'mqtt:1', $fields)->assertConflict();
        config(['connection_settings.mqtt.MQTT_ENABLED.locked' => true]);
        $this->panel('serverMqttSettings', 'mqtt:2', $fields)->assertForbidden();
        $this->panel('serverRetention', '')->assertOk()->assertJsonFragment(['screen' => 'serverPreviewRetention', 'id' => '90:1']);
        $this->panel('serverPreviewRetention', '90:1')->assertOk()->assertDontSee('token')
            ->assertJsonFragment(['label' => 'serverRetentionCount', 'detail' => '0']);
        $this->panel('serverPreviewRetention', '90:1', ['confirm' => 'true'])->assertUnprocessable();
        $this->panel('serverPreviewRetention', '90:2')->assertConflict();
        $this->assertSame(0, MeasurementPurgeRun::count());
    }

    public function test_check_limit_cannot_be_bypassed_by_switching_paired_devices_or_groups(): void
    {
        $actor = $this->connect();
        $this->mock(ConnectionCheck::class)->shouldReceive('run')->times(12)->andReturn('connectionSettings.connected');
        for ($i = 0; $i < 12; $i++) {
            $this->panel('serverCheckConnection', 'mqtt:1', ['confirm' => 'true'])->assertOk();
        }
        $this->withToken(app(NativeDeviceSessions::class)->login($actor, 'Second client')['token']);
        $this->panel('serverCheckConnection', 'storage:1')->assertOk();
        $this->panel('serverCheckConnection', 'storage:1', ['confirm' => 'true'])->assertTooManyRequests();
        Http::assertNothingSent();
    }

    public function test_collection_configuration_is_versioned_shared_with_the_web_and_env_locks_win(): void
    {
        $this->connect();
        $config = app(ConnectionConfiguration::class);
        $row = ConnectionSetting::findOrFail('homebridge');
        $row->update(['values' => ['HOMEBRIDGE_PASSWORD' => 'private-password', 'HOMEBRIDGE_USERNAME' => 'private-user']]);
        config(['connection_settings.homebridge.HOMEBRIDGE_SYNC_ENABLED.locked' => false,
            'connection_settings.homebridge.HOMEBRIDGE_SYNC_INTERVAL_SECONDS.locked' => false,
            'connection_settings.homebridge.HOMEBRIDGE_EVENTS_ENABLED.locked' => true]);
        $config->apply();
        $this->panel('serverConnection', 'homebridge')->assertOk()->assertDontSee('private-')
            ->assertJsonFragment(['screen' => 'serverSources', 'id' => 'homebridge'])
            ->assertJsonFragment(['id' => 'homebridge:1', 'screen' => 'serverCollectionSettings']);
        $fields = $this->panel('serverCollectionSettings', 'homebridge:1')->assertOk()->assertDontSee('private-')->json('data.values');
        $this->assertSame(['syncEnabled', 'intervalSeconds'], array_keys($fields));
        foreach (['0', '30', '61', '120.0', '86460'] as $invalid) {
            $this->panel('serverCollectionSettings', 'homebridge:1', [...$fields, 'intervalSeconds' => $invalid])->assertUnprocessable();
        }
        foreach ([['syncEnabled' => 'false'], [...$fields, 'syncEnabled' => 'on'], [...$fields, 'eventsEnabled' => 'true'],
            [...$fields, 'HOMEBRIDGE_PASSWORD' => 'other'], [...$fields, 'reset' => 'true']] as $invalid) {
            $this->panel('serverCollectionSettings', 'homebridge:1', $invalid)->assertUnprocessable();
        }
        $this->panel('serverCollectionSettings', 'mqtt:1', $fields)->assertNotFound();
        $this->panel('serverCollectionSettings', 'homebridge:1', ['syncEnabled' => 'false', 'intervalSeconds' => '120'])
            ->assertOk()->assertJsonPath('data.saved', true);
        $this->panel('serverCollectionSettings', 'homebridge:1', $fields)->assertConflict();
        $this->assertSame('private-password', $row->fresh()->values['HOMEBRIDGE_PASSWORD']);
        $this->assertFalse(config('homebridge.sync_enabled'));
        $this->assertSame(120, collect($config->payload('homebridge')['fields'])->firstWhere('name', 'HOMEBRIDGE_SYNC_INTERVAL_SECONDS')['value']);
        $this->assertDatabaseCount('settings_history', 1);
        config(['connection_settings.homebridge.HOMEBRIDGE_SYNC_ENABLED.locked' => true,
            'connection_settings.homebridge.HOMEBRIDGE_SYNC_INTERVAL_SECONDS.locked' => true]);
        $this->panel('serverConnection', 'homebridge')->assertOk()->assertJsonMissing(['screen' => 'serverCollectionSettings']);
        $this->panel('serverCollectionSettings', 'homebridge:2', $fields)->assertForbidden();
        Http::assertNothingSent();
    }

    public function test_health_and_backups_expose_aggregate_state_only_without_starting_operations(): void
    {
        $this->connect();
        $status = ['storage' => ['driver' => 'local', 'freeBytes' => 12582913], 'database' => 'sqlite',
            'queue' => ['synchronous' => false, 'size' => 3, 'failed' => 1],
            'changes' => [['group' => 'connections', 'actor' => 'private-user', 'version' => 4, 'changedAt' => '2025-01-01T10:00:00Z']],
            'backups' => ['enabled' => true, 'recipient' => true, 'frequency' => 'weekly',
                'archives' => ['count' => 5, 'unchecked' => 3, 'latestAt' => '2025-01-01T00:00:00Z', 'path' => 'private-backups'],
                'integrity' => ['at' => '2025-01-02T00:00:00Z', 'verified' => 1, 'failed' => 1]]];
        $this->mock(InstanceStatus::class)->shouldReceive('summary')->times(4)->andReturn(
            $status, $status, $status, [...$status, 'backups' => null],
        );
        foreach (['serverInstanceStatus', 'serverRetention', 'serverBackups'] as $screen) {
            $this->panel($screen, 'malformed')->assertUnprocessable();
            $this->panel($screen, '', ['confirm' => 'true'])->assertUnprocessable();
        }
        $this->panel('serverData', '')->assertOk()->assertJsonFragment(['screen' => 'serverBackups', 'warning' => true])
            ->assertJsonFragment(['screen' => 'serverInstanceStatus'])->assertJsonFragment(['screen' => 'serverRetention']);
        $this->panel('serverInstanceStatus', '')->assertOk()->assertDontSee('private-')
            ->assertJsonFragment(['label' => 'serverQueueFailed', 'warning' => true])
            ->assertJsonFragment(['label' => 'serverStorageFree', 'detail' => '12'])
            ->assertJsonFragment(['label' => 'serverConnections', 'detail' => '#4']);
        $this->panel('serverBackups', '')->assertOk()->assertDontSee('private-')
            ->assertJsonFragment(['label' => 'serverBackupSchedule', 'badge' => 'serverBackupWeekly'])
            ->assertJsonFragment(['label' => 'serverBackupArchives', 'detail' => '5', 'at' => 1735689600000])
            ->assertJsonFragment(['label' => 'serverBackupFailed', 'detail' => '1', 'warning' => true]);
        $this->panel('serverBackups', '')->assertOk()->assertJsonFragment(['label' => 'serverBackupDesktop']);
        Http::assertNothingSent();
    }

    public function test_retention_status_shows_actual_jobs_without_tokens_actors_or_raw_errors(): void
    {
        $actor = $this->connect();
        MeasurementPurgeRun::create(['confirmation_key' => 'private-proof', 'actor_uuid' => $actor->uuid,
            'actor_session_version' => $actor->session_version, 'mode' => 'manual', 'invalid_only' => true, 'days' => 35,
            'policy_version' => 1, 'cutoff_at' => now()->subDays(35), 'status' => 'failed', 'deleted_count' => 24, 'error_code' => 'private-error']);
        $this->panel('serverRetention', '')->assertOk()->assertDontSee('private-')->assertDontSee($actor->uuid)
            ->assertJsonFragment(['label' => 'serverRetentionOnce', 'badge' => 'serverFailed', 'warning' => true])
            ->assertJsonFragment(['label' => 'serverRetentionRemoved', 'detail' => '24'])
            ->assertJsonFragment(['label' => 'serverRetentionInvalid']);
        $this->assertDatabaseCount('measurement_purge_runs', 1);
    }
}
