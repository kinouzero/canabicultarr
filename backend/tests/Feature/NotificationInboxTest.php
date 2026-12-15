<?php

namespace Tests\Feature;

use App\Models\AlertEpisode;
use App\Models\MeasurementType;
use App\Models\Plant;
use App\Models\Site;
use App\Models\Strain;
use App\Models\User;
use App\Services\AssetAdministration;
use App\Services\MonitoringAlerts;
use App\Services\SensorAdministration;
use Database\Seeders\AccessProfileSeeder;
use Illuminate\Foundation\Testing\RefreshDatabase;
use Illuminate\Support\Facades\Cache;
use Illuminate\Support\Str;
use Tests\TestCase;

class NotificationInboxTest extends TestCase
{
    use RefreshDatabase;

    protected function setUp(): void
    {
        parent::setUp();
        Cache::flush();
        $this->travelTo(now()->startOfSecond());
    }

    private function episode(): AlertEpisode
    {
        $admin = User::factory()->create(['permission_role_ids' => [AccessProfileSeeder::defaultProfile('administrator')->id]]);
        $asset = app(AssetAdministration::class)->save($admin, ['name' => 'Fictional Inbox Device']);
        $type = MeasurementType::create(['name' => 'Fictional Type', 'code' => 'inbox', 'unit' => '%']);
        $sensor = app(SensorAdministration::class)->save($admin, ['name' => 'Fictional Probe', 'device_id' => $asset->id, 'measurement_type_id' => $type->id, 'channel_key' => 'probe']);
        $rule = app(MonitoringAlerts::class)->save($admin, ['name' => 'Fictional Dry Alert', 'sensor_id' => $sensor->id, 'kind' => 'threshold', 'severity' => 'warning', 'minimum' => '35', 'max_age_seconds' => 300]);

        return AlertEpisode::create(['alert_rule_id' => $rule->id, 'rule_snapshot' => ['name' => $rule->name, 'sensor' => ['name' => $sensor->name]], 'severity' => 'warning', 'reason' => 'below_minimum', 'opened_at' => now()->subMinute(), 'last_detected_at' => now()]);
    }

    public function test_inbox_requires_an_active_current_session_and_valid_read_cursor(): void
    {
        $this->getJson('/api/v1/notifications/inbox')->assertUnauthorized();
        $this->postJson('/api/v1/notifications/inbox/snooze')->assertUnauthorized();
        $this->postJson('/api/v1/notifications/inbox/read', ['read_through' => now()->toISOString()])->assertUnauthorized();
        $user = User::factory()->create();
        $this->actingAs($user)->getJson('/api/v1/notifications/inbox')->assertOk()->assertJsonPath('data.unreadCount', 0);
        $this->postJson('/api/v1/notifications/inbox/read', ['read_through' => now()->addDay()->toISOString()])->assertUnprocessable();
        $this->postJson('/api/v1/notifications/inbox/read', ['read_through' => 'yesterday'])->assertUnprocessable();
        $this->getJson('/api/v1/notifications/inbox?page=0')->assertUnprocessable();
        $user->forceFill(['is_active' => false])->save();
        $this->getJson('/api/v1/notifications/inbox')->assertUnauthorized();
        $this->postJson('/api/v1/notifications/inbox/snooze')->assertUnauthorized();
    }

    public function test_read_state_is_personal_and_new_recovery_remains_unread_after_an_older_cursor(): void
    {
        $episode = $this->episode();
        $first = User::factory()->create();
        $second = User::factory()->create();
        $feed = $this->actingAs($first)->getJson('/api/v1/notifications/inbox')->assertOk()->assertJsonPath('data.unreadCount', 1)->assertJsonPath('data.items.0.unread', true);
        $through = $feed->json('data.readThrough');
        $this->postJson('/api/v1/notifications/inbox/read', ['read_through' => $through])->assertNoContent();
        $this->getJson('/api/v1/notifications/inbox')->assertOk()->assertJsonPath('data.unreadCount', 0)->assertJsonPath('data.items.0.unread', false);
        $this->assertNull($episode->fresh()->acknowledged_at);
        $this->actingAs($second)->getJson('/api/v1/notifications/inbox?summary=1')->assertOk()->assertJsonPath('data.unreadCount', 1)->assertJsonPath('data.items', []);
        $this->travel(1)->seconds();
        $episode->update(['resolved_at' => now(), 'resolution' => 'within_bounds']);
        $this->actingAs($first)->postJson('/api/v1/notifications/inbox/read', ['read_through' => $through])->assertNoContent();
        $this->getJson('/api/v1/notifications/inbox')->assertOk()->assertJsonPath('data.unreadCount', 1)->assertJsonPath('data.items.0.event', 'recovered');
        $this->postJson('/api/v1/notifications/inbox/read', ['read_through' => now()->toISOString()])->assertNoContent();
        $this->postJson('/api/v1/notifications/inbox/read', ['read_through' => $through])->assertNoContent();
        $this->getJson('/api/v1/notifications/inbox')->assertOk()->assertJsonPath('data.unreadCount', 0);
    }

    public function test_counts_and_paginated_items_respect_captured_location_access(): void
    {
        $episode = $this->episode();
        $site = Site::create(['name' => 'Fictional Allowed Site']);
        $snapshot = $episode->rule_snapshot;
        $snapshot['location'] = ['site' => ['id' => $site->id, 'name' => $site->name]];
        $episode->update(['rule_snapshot' => $snapshot, 'resolved_at' => now()->subSeconds(20)]);
        for ($i = 1; $i <= 20; $i++) {
            $copy = $episode->replicate();
            $copy->opened_at = now()->subMinutes($i + 1);
            $copy->resolved_at = now()->subSeconds(20 + $i);
            $copy->save();
        }
        $hidden = $episode->replicate();
        $hidden->rule_snapshot = ['name' => 'Hidden Alert'];
        $hidden->save();
        $reader = User::factory()->create(['location_access' => [['type' => 'site', 'id' => $site->id]]]);
        $this->actingAs($reader)->getJson('/api/v1/notifications/inbox')->assertOk()->assertJsonPath('data.unreadCount', 21)->assertJsonCount(20, 'data.items')->assertJsonPath('data.lastPage', 2)->assertJsonPath('data.items.0.id', $episode->id)->assertDontSee('Hidden Alert');
        $this->getJson('/api/v1/notifications/inbox?page=2')->assertOk()->assertJsonCount(1, 'data.items');
        $reader->forceFill(['location_access' => []])->save();
        $this->getJson('/api/v1/notifications/inbox')->assertOk()->assertJsonPath('data.unreadCount', 0)->assertJsonPath('data.items', []);
    }

    public function test_due_plant_reminders_are_scoped_paginated_and_independent_from_read_state(): void
    {
        $allowed = Site::create(['name' => 'Allowed Site']);
        $hidden = Site::create(['name' => 'Hidden Site']);
        $strain = Strain::create(['name' => 'Inbox Strain']);
        $plant = fn (string $name, array $attributes = []) => Plant::create([
            'name' => $name, 'creation_key' => (string) Str::uuid(), 'creation_hash' => str_repeat('a', 64),
            'strain_id' => $strain->id, 'site_id' => $allowed->id, 'phase' => 'growth',
            'started_at' => now()->subDays(4), 'phase_started_at' => now()->subDays(4),
            'phase_due_at' => now()->subMinute(), 'duration_snapshot' => [],
            ...$attributes,
        ]);
        $both = $plant('A Both');
        $watering = $plant('B Watering', ['phase_due_at' => now()->addDay()]);
        $lifecycle = $plant('C Lifecycle', ['started_at' => now()->subDay()]);
        $plant('Hidden Plant', ['site_id' => $hidden->id]);
        $plant('Future Plant', ['started_at' => now()->subDay(), 'phase_due_at' => now()->addDay()]);
        $plant('Planned Plant', ['phase' => 'planned']);
        $plant('Archived Plant', ['phase' => 'archived']);
        for ($i = 1; $i <= 18; $i++) {
            $plant(sprintf('Scheduled %02d', $i));
        }

        $reader = User::factory()->create(['location_access' => [['type' => 'site', 'id' => $allowed->id]]]);
        $this->actingAs($reader)->getJson('/api/v1/notifications/inbox?summary=1')
            ->assertOk()->assertJsonPath('data.actions.total', 21)->assertJsonPath('data.actions.items', []);

        $feed = $this->getJson('/api/v1/notifications/inbox')->assertOk()
            ->assertJsonCount(20, 'data.actions.items')->assertJsonPath('data.actions.lastPage', 2)
            ->assertJsonPath('data.actions.items.0.id', $both->id)->assertJsonPath('data.actions.items.0.location.site.id', $allowed->id)
            ->assertJsonPath('data.actions.items.0.wateringDue', true)->assertJsonPath('data.actions.items.0.lifecycle.action.id', 'repot_flowering')
            ->assertJsonPath('data.actions.items.1.id', $watering->id)->assertJsonPath('data.actions.items.1.wateringDue', true)
            ->assertJsonPath('data.actions.items.1.lifecycle', null)
            ->assertJsonPath('data.actions.items.1.wateringReason', ['type' => 'elapsed', 'days' => 3, 'dueAt' => now()->subDay()->toISOString()])
            ->assertJsonPath('data.actions.items.2.wateringReason', null)
            ->assertJsonPath('data.actions.items.2.id', $lifecycle->id)->assertJsonPath('data.actions.items.2.wateringDue', false)
            ->assertJsonPath('data.actions.items.2.lifecycle.action.id', 'repot_flowering');

        $this->postJson('/api/v1/notifications/inbox/read', ['read_through' => $feed->json('data.readThrough')])->assertNoContent();
        $this->getJson('/api/v1/notifications/inbox?action_page=2')->assertOk()
            ->assertJsonPath('data.unreadCount', 0)->assertJsonPath('data.actions.total', 21)
            ->assertJsonPath('data.actions.page', 2)->assertJsonPath('data.actions.offset', 20)->assertJsonCount(1, 'data.actions.items')
            ->assertJsonPath('data.actions.items.0.name', 'Scheduled 18');

        $lifecycle->update(['phase_due_at' => now()->addDay()]);
        $this->getJson('/api/v1/notifications/inbox?action_page=2')->assertOk()
            ->assertJsonPath('data.actions.total', 20)->assertJsonPath('data.actions.page', 1)->assertDontSee('C Lifecycle');
        $this->getJson('/api/v1/notifications/inbox?action_page=0')->assertUnprocessable();
        $this->getJson('/api/v1/notifications/inbox?action_group=other')->assertUnprocessable();
        $this->getJson('/api/v1/notifications/inbox?action_group=urgency')
            ->assertOk()->assertJsonPath('data.actions.items.19.id', $watering->id);
        $this->getJson('/api/v1/notifications/inbox?action_group=location')
            ->assertOk()->assertJsonPath('data.actions.items.1.id', $watering->id);
    }

    public function test_a_snooze_is_personal_time_limited_and_tied_to_the_visible_plant_version(): void
    {
        $site = Site::create(['name' => 'Allowed Site']);
        $plant = Plant::create([
            'name' => 'Reminder', 'creation_key' => (string) Str::uuid(), 'creation_hash' => str_repeat('b', 64),
            'strain_id' => Strain::create(['name' => 'Reminder Strain'])->id, 'site_id' => $site->id, 'phase' => 'growth',
            'started_at' => now()->subDays(5), 'phase_started_at' => now()->subDays(5),
            'phase_due_at' => now()->subDays(3), 'duration_snapshot' => [],
        ]);
        $reader = User::factory()->create(['location_access' => [['type' => 'site', 'id' => $site->id]]]);
        $admin = User::factory()->create(['permission_role_ids' => [AccessProfileSeeder::defaultProfile('administrator')->id]]);
        $path = '/api/v1/notifications/inbox';
        $snooze = $path.'/snooze';
        $request = ['plant_id' => $plant->id, 'version' => $plant->version];

        $this->actingAs(User::factory()->create(['location_access' => []]))->postJson($snooze, $request)->assertNotFound();
        $this->actingAs($reader)->getJson($path)->assertJsonPath('data.actions.items.0.canManage', false)
            ->assertJsonPath('data.actions.items.0.version', $plant->version);
        $this->postJson($snooze, ['plant_id' => 'invalid'])->assertUnprocessable();
        $this->postJson($snooze, $request)->assertNoContent();
        $this->getJson($path.'?summary=1')->assertJsonPath('data.actions.total', 0);
        $this->actingAs($admin)->getJson($path)->assertJsonPath('data.actions.items.0.canManage', true);
        $this->travel(59)->minutes();
        $this->actingAs($reader)->getJson($path)->assertJsonPath('data.actions.items', []);
        $this->travel(1)->minute();
        $this->getJson($path)->assertJsonPath('data.actions.items.0.id', $plant->id);
        $this->postJson($snooze, $request)->assertNoContent();
        $plant->increment('version');
        $this->getJson($path)->assertJsonPath('data.actions.total', 1);
        $this->postJson($snooze, $request)->assertNotFound();
        $plant->update(['phase' => 'archived']);
        $this->postJson($snooze, ['plant_id' => $plant->id, 'version' => $plant->version])->assertNotFound();
    }
}
