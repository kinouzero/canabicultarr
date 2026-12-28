<?php

namespace Tests\Feature;

use App\Models\Plant;
use App\Models\Site;
use App\Models\Strain;
use App\Models\User;
use App\Services\NativeDeviceSessions;
use App\Services\PlantTracking;
use Illuminate\Foundation\Testing\RefreshDatabase;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Str;
use Tests\Support\NativePanels;
use Tests\TestCase;

final class ServerOfflineWorkspaceTest extends TestCase
{
    use NativePanels, RefreshDatabase;

    private const API = 'https://localhost/api/v1/native/workspace';

    private function connect(User $user): array
    {
        $session = app(NativeDeviceSessions::class)->login($user, 'Test');
        $this->withToken($session['token']);

        return $session;
    }

    private function plant(User $actor): Plant
    {
        return app(PlantTracking::class)->createBatch($actor, [
            'request_id' => (string) Str::uuid(), 'name' => 'Fictional', 'planned' => true,
            'strain_id' => Strain::create(['name' => 'Trial'])->id,
            'location' => ['type' => 'site', 'id' => Site::create(['name' => 'Test'])->id],
        ])[0];
    }

    public function test_retry_returns_only_the_acknowledgment_even_after_a_confirmed_delete(): void
    {
        $actor = User::factory()->create(['permission_grants' => ['plants.manage']]);
        $plant = $this->plant($actor);
        $session = $this->connect($actor);
        $edit = ['screen' => 'serverEditPlant', 'id' => $plant->id.':1', 'save' => true,
            'values' => ['name' => 'Updated', 'notes' => 'An observation'], 'operationId' => (string) Str::uuid()];
        $ack = ['data' => ['saved' => true]];
        $this->postJson(self::API, $edit)->assertOk()->assertExactJson($ack);
        $this->postJson(self::API, [
            ...$edit, 'values' => array_reverse($edit['values']), 'operationId' => strtoupper($edit['operationId']),
        ])->assertOk()->assertExactJson($ack);
        $this->assertSame(2, $plant->fresh()->version);
        $this->assertSame(2, $plant->events()->count());
        foreach ([
            ['id' => $plant->id.':2'],
            ['screen' => 'serverMovePlant'],
            ['values' => [...$edit['values'], 'name' => 'Other']],
            ['operationId' => (string) Str::uuid()],
        ] as $change) {
            $this->postJson(self::API, $change + $edit)->assertConflict();
        }
        $this->connect($actor);
        $this->postJson(self::API, $edit)->assertConflict();
        $this->withToken($session['token']);
        $delete = ['screen' => 'serverDeletePlant', 'id' => $plant->id.':2', 'save' => true,
            'values' => ['confirm' => 'true'], 'operationId' => (string) Str::uuid()];
        $this->postJson(self::API, $delete)->assertOk()->assertExactJson($ack);
        $this->postJson(self::API, $delete)->assertOk()->assertExactJson($ack);
        $this->assertModelMissing($plant);
        $this->assertDatabaseCount('native_workspace_receipts', 2);
        DB::table('mobile_devices')->where('id', $session['deviceId'])->delete();
        $this->postJson(self::API, $delete)->assertUnauthorized();
    }

    public function test_replay_is_limited_to_validated_authorized_record_changes(): void
    {
        $actor = User::factory()->create(['permission_grants' => ['plants.manage']]);
        $plant = $this->plant($actor);
        $reader = User::factory()->create();
        $this->connect($reader);
        $operation = (string) Str::uuid();
        $edit = ['screen' => 'serverEditPlant', 'id' => $plant->id.':1', 'save' => true,
            'values' => ['name' => 'Updated', 'notes' => ''], 'operationId' => $operation];
        $this->postJson(self::API, $edit)->assertForbidden();
        $this->postJson(self::API, ['screen' => 'serverHome', 'operationId' => $operation])->assertUnprocessable();
        foreach (['serverEditAccount', 'serverScanBluetooth', 'serverPreviewRetention', 'serverCheckConnection'] as $screen) {
            $this->postJson(self::API, ['screen' => $screen] + $edit)->assertUnprocessable();
        }
        $this->connect($actor);
        $this->postJson(self::API, ['operationId' => 'invalid'] + $edit)->assertUnprocessable();
        $this->postJson(self::API, ['values' => ['name' => 'bad']] + $edit)->assertUnprocessable();
        $this->assertDatabaseCount('native_workspace_receipts', 0);
        $this->postJson(self::API, $edit)->assertOk();
        $this->connect($reader);
        $this->postJson(self::API, $edit)->assertForbidden();
        $this->assertDatabaseCount('native_workspace_receipts', 1);
    }

    public function test_offline_care_records_the_original_event_time_and_rejects_rewrites(): void
    {
        $actor = User::factory()->create(['permission_grants' => ['plants.manage']]);
        $plant = $this->plant($actor);
        $plant->update(['phase' => 'growth', 'started_at' => now(), 'phase_started_at' => now()]);
        $this->travel(3)->days();
        $this->connect($actor);
        $captured = now()->subDay()->startOfSecond()->getTimestampMs();
        $request = ['save' => true, 'screen' => 'serverMaintainPlant', 'id' => $plant->id.':1:'.Str::uuid(),
            'values' => ['careType' => 'Inspection', 'comment' => 'Observation'], 'occurredAt' => $captured];
        $this->postJson(self::API, $request)->assertUnprocessable();
        $request['operationId'] = (string) Str::uuid();
        foreach ([(string) $captured, now()->subDays(5)->getTimestampMs(), now()->addDay()->getTimestampMs()] as $invalid) {
            $this->postJson(self::API, ['occurredAt' => $invalid] + $request)->assertUnprocessable();
        }
        $this->assertDatabaseCount('native_workspace_receipts', 0);
        $this->postJson(self::API, $request)->assertOk();
        $this->postJson(self::API, $request)->assertOk();
        $this->postJson(self::API, ['occurredAt' => $captured + 1] + $request)->assertConflict();
        $event = $plant->events()->where('kind', 'maintained')->sole();
        $this->assertSame($captured, $event->occurred_at->getTimestampMs());
    }

    public function test_queued_cuttings_and_batch_care_use_capture_times_and_do_not_duplicate_history(): void
    {
        $actor = User::factory()->create(['permission_grants' => ['plants.manage']]);
        $plant = $this->plant($actor);
        $plant->update(['phase' => 'growth', 'is_mother' => true, 'started_at' => now(), 'phase_started_at' => now()]);
        $this->connect($actor);
        $key = collect($this->panel('serverPlant', $plant->id)->assertOk()->json('data.rows'))->sole('screen', 'serverTakeCuttings')['id'];
        $this->travel(3)->days();
        $cut = ['save' => true, 'screen' => 'serverTakeCuttings', 'id' => $key,
            'values' => ['amount' => '2', 'confirm' => 'true', 'prefix' => 'Sample'],
            'operationId' => (string) Str::uuid(), 'occurredAt' => now()->subDays(2)->startOfSecond()->getTimestampMs()];
        $this->postJson(self::API, $cut)->assertOk();
        $this->postJson(self::API, $cut)->assertOk();
        $children = Plant::where('source_plant_id', $plant->id)->get();
        $this->assertCount(2, $children);
        foreach ($children as $child) {
            $this->assertSame($cut['occurredAt'], $child->started_at->getTimestampMs());
        }
        $care = ['save' => true, 'screen' => 'serverCareBatch', 'id' => (string) Str::uuid(),
            'values' => ['plant_'.$plant->id.'_'.$plant->fresh()->version => 'true', 'careType' => 'Inspection', 'comment' => ''],
            'operationId' => (string) Str::uuid(), 'occurredAt' => now()->subDay()->startOfSecond()->getTimestampMs()];
        $this->postJson(self::API, $care)->assertOk();
        $this->postJson(self::API, $care)->assertOk();
        $this->assertSame($care['occurredAt'], $plant->events()->where('kind', 'maintained')->sole()->occurred_at->getTimestampMs());
    }

    public function test_a_failed_receipt_commit_rolls_back_the_business_change_and_allows_retry(): void
    {
        $actor = User::factory()->create(['permission_grants' => ['plants.manage']]);
        $plant = $this->plant($actor);
        $this->connect($actor);
        $request = ['operationId' => (string) Str::uuid(), 'save' => true, 'screen' => 'serverEditPlant',
            'id' => $plant->id.':1', 'values' => ['name' => 'Updated', 'notes' => '']];

        $failOnce = true;
        DB::listen(static function ($query) use (&$failOnce) {
            if ($failOnce && str_starts_with($query->sql, 'insert') && str_contains($query->sql, 'native_workspace_receipts')) {
                $failOnce = false;
                abort(503);
            }
        });
        $this->postJson(self::API, $request)->assertStatus(503);
        $this->assertSame(1, $plant->fresh()->version);
        $this->assertSame(1, $plant->events()->count());
        $this->assertDatabaseCount('native_workspace_receipts', 0);
        $this->postJson(self::API, $request)->assertOk();
        $this->assertSame(2, $plant->fresh()->version);
        $this->assertDatabaseCount('native_workspace_receipts', 1);
    }

    public function test_personal_reminder_search_runs_before_pagination_and_escapes_wildcards(): void
    {
        $plant = $this->plant(User::factory()->create(['permission_grants' => ['plants.manage']]));
        $this->connect(User::factory()->create());
        foreach (range(1, 21) as $day) {
            $this->panel('serverAddReminder', $plant->id, [
                'name' => $day === 21 ? '20%' : "Inspect $day", 'date' => sprintf('2027-01-%02d', $day),
            ])->assertOk();
        }
        $this->panel('serverReminders', '')->assertOk()->assertJsonCount(20, 'data.rows')->assertJsonPath('data.hasNext', true);
        $this->panel('serverReminders', '', page: 2)->assertOk()->assertJsonCount(1, 'data.rows')->assertJsonPath('data.hasNext', false)
            ->assertJsonPath('data.rows.0.name', '20%');
        $this->panel('serverReminders', '', search: '20%')->assertOk()->assertJsonCount(1, 'data.rows')->assertJsonPath('data.rows.0.name', '20%');
        $this->panel('serverPlantReminders', $plant->id, search: '%')->assertOk()->assertJsonCount(1, 'data.rows');
    }

    public function test_personal_reminders_are_versioned_dated_and_replayed_once(): void
    {
        $plant = $this->plant(User::factory()->create(['permission_grants' => ['plants.manage']]));
        $this->connect(User::factory()->create());
        $this->travelTo(now()->setDate(2026, 12, 27)->setTime(23, 30)->utc());
        config(['app.display_timezone' => 'Europe/Paris']);
        $this->panel('serverHome', '')->assertOk()->assertJsonFragment(['screen' => 'serverReminders']);
        $this->panel('serverPlant', $plant->id)->assertOk()->assertJsonFragment(['screen' => 'serverPlantReminders']);
        $this->panel('serverAddReminder', $plant->id)->assertOk()->assertJsonPath('data.values.date', '2026-12-28');
        $create = ['screen' => 'serverAddReminder', 'id' => $plant->id, 'save' => true,
            'values' => ['name' => 'Inspect 50%', 'date' => '2026-12-28'], 'operationId' => (string) Str::uuid()];
        $this->postJson(self::API, ['values' => ['date' => '2026-02-29'] + $create['values']] + $create)->assertUnprocessable();
        $this->postJson(self::API, ['values' => ['user_id' => '20'] + $create['values']] + $create)->assertUnprocessable();
        $this->postJson(self::API, $create)->assertOk();
        $this->postJson(self::API, $create)->assertOk();
        $this->assertDatabaseCount('native_plant_reminders', 1);
        $this->panel('serverPlantReminders', $plant->id)->assertOk()->assertJsonPath('data.rows.0.screen', 'serverAddReminder');
        $this->panel('serverReminders', '', search: 'fictional')->assertOk()->assertJsonCount(1, 'data.rows');
        $this->panel('serverReminders', '', search: '51%')->assertOk()->assertJsonCount(0, 'data.rows');
        $key = $this->panel('serverReminders', '', search: '50%')->assertOk()->assertJsonPath('data.rows.0.warning', true)->json('data.rows.0.id');
        $this->panel('serverEditReminder', $key)->assertOk()->assertJsonPath('data.values.date', '2026-12-28');
        $this->panel('serverEditReminder', $key, ['date' => '2026-12-30', 'name' => 'Inspect'])->assertOk();
        $this->panel('serverRemoveReminder', $key, ['confirm' => 'true'])->assertConflict();
        $updated = $this->panel('serverReminder', $key)->assertOk()->json('data.rows.1.id');
        $this->assertNotSame($key, $updated);
        $this->panel('serverCompleteReminder', $updated, ['confirm' => 'false'])->assertUnprocessable();
        $this->panel('serverCompleteReminder', $updated, ['confirm' => 'true'])->assertOk();
        $done = $this->panel('serverReminders', '')->assertOk()->assertJsonPath('data.rows.0.badge', 'serverReminderCompleted')
            ->assertJsonPath('data.rows.0.warning', false)->json('data.rows.0.id');
        $this->panel('serverEditReminder', $done)->assertConflict();
        $this->panel('serverRemoveReminder', $done, ['confirm' => 'true'])->assertOk();
        $this->assertDatabaseCount('native_plant_reminders', 0);
        $this->assertSame(1, $plant->fresh()->version);
    }

    public function test_planning_includes_only_own_reminders_in_the_selected_location(): void
    {
        $actor = User::factory()->create(['permission_grants' => ['plants.manage']]);
        $plant = $this->plant($actor);
        $site = 'site:'.$plant->site_id;
        $other = 'site:'.Site::create(['name' => 'Elsewhere'])->id;
        $date = now()->addDays(3)->toDateString();
        $this->connect(User::factory()->create());
        $this->panel('serverAddReminder', $plant->id, ['name' => 'Private', 'date' => $date])->assertOk();
        $this->connect($actor);
        $this->panel('serverAddReminder', $plant->id, ['name' => 'Review', 'date' => $date])->assertOk();
        $this->panel('serverPlanningWeek', $site.':'.$date)->assertOk()->assertJsonFragment(['name' => $date, 'detail' => '0 / 1']);
        $this->panel('serverPlanningDay', $other.':'.$date)->assertOk()->assertJsonMissing(['screen' => 'serverReminder']);
        $this->panel('serverPlanningUpcoming', '')->assertOk()->assertJsonFragment(['name' => 'Review'])->assertJsonMissing(['name' => 'Private']);
        $rows = $this->panel('serverPlanningDay', $site.':'.$date)->assertOk()->assertJsonMissing(['label' => 'serverNoTasks'])
            ->assertJsonMissing(['name' => 'Private'])->json('data.rows');
        $id = collect($rows)->firstWhere('screen', 'serverReminder')['id'];
        $this->panel('serverCompleteReminder', $id, ['confirm' => 'true'])->assertOk();
        $this->panel('serverPlanningUpcoming', '')->assertOk()->assertJsonMissing(['screen' => 'serverReminder']);
        $this->panel('serverPlanningMonth', $date)->assertOk()->assertJsonFragment(['name' => $date, 'detail' => '1 / 1']);
    }

    public function test_reminders_are_private_and_follow_current_location_access(): void
    {
        $plant = $this->plant(User::factory()->create(['permission_grants' => ['plants.manage']]));
        $user = User::factory()->create();
        $this->connect($user);
        $this->panel('serverAddReminder', $plant->id, ['name' => 'Private', 'date' => '2027-01-03'])->assertOk();
        $id = $this->panel('serverReminders', '')->assertOk()->json('data.rows.0.id');
        $this->connect(User::factory()->create());
        $this->panel('serverReminders', '')->assertOk()->assertJsonCount(0, 'data.rows');
        $this->panel('serverReminder', $id)->assertNotFound();
        $this->panel('serverRemoveReminder', $id, ['confirm' => 'true'])->assertNotFound();
        $user->forceFill(['location_access' => []])->save();
        $this->connect($user);
        $this->panel('serverReminders', '', search: 'Fictional')->assertOk()->assertJsonCount(0, 'data.rows');
        $this->panel('serverReminder', $id)->assertNotFound();
        $this->panel('serverCompleteReminder', $id, ['confirm' => 'true'])->assertNotFound();
        $this->panel('serverAddReminder', $plant->id)->assertNotFound();
    }
}
