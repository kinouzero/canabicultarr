<?php

namespace Tests\Feature;

use App\Models\LifecycleSetting;
use App\Models\User;
use App\Services\InstanceSettings;
use App\Services\NotificationConfiguration;
use App\Services\SettingsHistory;
use Database\Seeders\AccessProfileSeeder;
use Illuminate\Foundation\Testing\RefreshDatabase;
use Illuminate\Support\Facades\DB;
use Tests\TestCase;

class SettingsHistoryTest extends TestCase
{
    use RefreshDatabase;

    private function admin(): User
    {
        return User::factory()->create(['permission_role_ids' => [AccessProfileSeeder::defaultProfile('administrator')->id]]);
    }

    public function test_only_committed_global_changes_capture_metadata_without_values_or_secrets(): void
    {
        $this->freezeSecond();
        $admin = $this->admin();
        $data = ['date_format' => 'Y-m-d', 'time_format' => '24', 'version' => 1, 'site_title' => 'Fictional Private Name'];
        $this->actingAs(User::factory()->create())->patchJson('/api/v1/instance-settings', $data)->assertForbidden();
        $this->actingAs($admin)->patchJson('/api/v1/instance-settings', $data)->assertOk();
        $this->patchJson('/api/v1/instance-settings', $data)->assertConflict();
        $this->patchJson('/api/v1/instance-settings', [...$data, 'version' => 2])->assertOk();
        config(['connection_settings.homebridge.HOMEBRIDGE_PASSWORD.locked' => false]);
        $credentials = ['HOMEBRIDGE_PASSWORD' => 'private-test-placeholder'];
        foreach ([1, 2] as $version) {
            $this->patchJson('/api/v1/connection-settings/homebridge', ['version' => $version, 'values' => $credentials])->assertOk();
        }
        $this->patchJson('/api/v1/lifecycle-settings', [
            'version' => 1, 'durations' => [...LifecycleSetting::findOrFail(1)->durations, 'growth' => 28],
        ])->assertOk();
        $this->patchJson('/api/v1/notifications/settings', [...NotificationConfiguration::DEFAULTS, 'include_recovery' => false])->assertOk();
        $this->patchJson('/api/v1/notifications/preferences', [...NotificationConfiguration::PREFERENCE_DEFAULTS, 'locale' => 'fr'])->assertOk();

        $expected = fn ($group, $version) => ['group' => $group, 'actor' => $admin->name, 'changedAt' => now()->toISOString(), 'version' => $version];
        $this->assertSame([
            $expected('notifications', 1), $expected('lifecycle', 2), $expected('connections', 2), $expected('instance', 2),
        ], SettingsHistory::recent());
        $raw = DB::table('settings_history')->get()->toJson();
        $this->assertStringNotContainsString($data['site_title'], $raw);
        $this->assertStringNotContainsString($credentials['HOMEBRIDGE_PASSWORD'], $raw);
        $this->assertStringNotContainsString($admin->email, $raw);
    }

    public function test_rollback_limit_and_deleted_actor_keep_the_history_consistent(): void
    {
        $admin = $this->admin();
        DB::beginTransaction();
        try {
            app(InstanceSettings::class)->save($admin, ['date_format' => 'Y-m-d', 'time_format' => '24', 'version' => 1]);
            $this->assertCount(1, SettingsHistory::recent());
        } finally {
            DB::rollBack();
        }
        $this->assertSame([], SettingsHistory::recent());

        $this->freezeSecond();
        for ($version = 1; $version <= 12; $version++) {
            app(InstanceSettings::class)->save($admin, [
                'date_format' => 'Y-m-d', 'time_format' => '24', 'site_title' => "Instance {$version}", 'version' => $version,
            ]);
        }
        $admin->delete();
        $history = SettingsHistory::recent();
        $this->assertSame(range(13, 4), array_column($history, 'version'));
        $this->assertNull($history[0]['actor']);
    }
}
