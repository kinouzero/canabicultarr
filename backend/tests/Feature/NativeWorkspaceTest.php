<?php

namespace Tests\Feature;

use App\Models\Plant;
use App\Models\Site;
use App\Models\Strain;
use App\Models\User;
use App\Services\NativeDeviceSessions;
use Database\Seeders\AccessProfileSeeder;
use Illuminate\Foundation\Testing\RefreshDatabase;
use Illuminate\Support\Str;
use Illuminate\Testing\TestResponse;
use Tests\TestCase;

final class NativeWorkspaceTest extends TestCase
{
    use RefreshDatabase;

    private const API = 'https://localhost/api/v1/native';

    private function panel(string $screen, string $id = '', ?array $values = null): TestResponse
    {
        return $this->postJson(self::API.'/workspace', [
            'screen' => $screen, 'id' => $id, 'search' => '', 'page' => 1,
            'save' => $values !== null, 'values' => $values ?? [],
        ]);
    }

    private function connect(User $user, string $label = 'Phone'): array
    {
        $session = app(NativeDeviceSessions::class)->login($user, $label);
        $this->withToken($session['token']);

        return $session;
    }

    public function test_workspace_is_native_only_and_uses_current_permissions(): void
    {
        $this->panel('serverHome')->assertUnauthorized();
        $user = User::factory()->create(['permission_grants' => ['plants.manage', 'assets.manage'], 'permission_denials' => ['assets.manage']]);
        $this->connect($user);
        $this->getJson(self::API.'/offline-sites')->assertOk()->assertJsonPath('data.workspaceEnabled', true);
        $this->postJson('http://localhost/api/v1/native/workspace', ['screen' => 'serverHome'])->assertForbidden();
        $rows = $this->panel('serverHome')->assertOk()->assertHeaderMissing('Set-Cookie')->json('data.rows');
        $this->assertContains('serverAccount', array_column($rows, 'screen'));
        $this->assertNotContains('serverSettings', array_column($rows, 'screen'));
        $this->panel('serverRights')->assertOk()->assertJsonFragment(['label' => 'serverPlantRights', 'badge' => 'serverGranted'])
            ->assertJsonFragment(['label' => 'serverHardware', 'badge' => 'serverDenied']);
        $this->panel('serverNotifications', '0')->assertForbidden();
        $this->panel('serverAccount')->assertOk()->assertJsonFragment(['name' => $user->email])->assertJsonMissing(['screen' => 'serverNotifications']);
        $this->panel('serverHome', '', ['confirm' => 'true'])->assertUnprocessable();
        $this->panel('serverAccount', '', ['email' => 'other@example.test'])->assertUnprocessable();
        $this->panel('localDelete')->assertUnprocessable();
        $this->postJson(self::API.'/workspace', ['screen' => 'serverInbox', 'save' => 'false'])->assertUnprocessable();
        $this->postJson(self::API.'/workspace', ['screen' => 'serverAccount', 'user_id' => 1])->assertUnprocessable();
        $user->increment('session_version');
        $this->panel('serverHome')->assertUnauthorized();
    }

    public function test_revocation_requires_an_explicit_confirmation_and_another_owned_device(): void
    {
        $user = User::factory()->create();
        $stranger = $this->connect(User::factory()->create(), 'Invisible');
        $other = $this->connect($user, 'Second');
        $mine = $this->connect($user);
        $this->panel('serverDevices')->assertOk()->assertJsonCount(2, 'data.rows')
            ->assertJsonFragment(['badge' => 'serverCurrent'])->assertDontSee('Invisible')
            ->assertDontSee('token')->assertDontSee('digest')->assertDontSee($other['token']);
        $this->panel('serverRemoveDevice', $other['deviceId'])->assertOk()->assertJsonPath('data.values.confirm', 'false');
        $yes = ['confirm' => 'true'];
        $this->panel('serverRemoveDevice', $other['deviceId'], ['confirm' => 'false'])->assertUnprocessable();
        $this->panel('serverRemoveDevice', $stranger['deviceId'], $yes)->assertNotFound();
        $this->panel('serverRemoveDevice', $mine['deviceId'], $yes)->assertForbidden();
        $this->panel('serverRemoveDevice', strtoupper($mine['deviceId']), $yes)->assertForbidden();
        $this->panel('serverRemoveDevice', $other['deviceId'], $yes)->assertExactJson(['data' => ['saved' => true]]);
        $this->panel('serverDevices')->assertJsonCount(1, 'data.rows');
        $this->withToken($other['token']);
        $this->panel('serverAccount')->assertUnauthorized();
        $this->withToken($stranger['token']);
        $this->panel('serverAccount')->assertOk();
    }

    public function test_personal_and_instance_preferences_keep_separate_revisions(): void
    {
        $actor = User::factory()->create(['permission_role_ids' => [AccessProfileSeeder::defaultProfile('administrator')->id]]);
        $this->connect($actor);
        $initial = $this->panel('serverPreferences', '0')->assertOk()->json('data.values');
        $this->assertEquals(['email_enabled' => 'false', 'push_enabled' => 'false', 'locale' => 'en'], $initial);
        $this->panel('serverPreferences', '0', $initial + ['webhook_enabled' => 'true'])->assertUnprocessable();
        $this->panel('serverPreferences', '0', [...$initial, 'locale' => 'fr'])->assertOk()->assertJsonPath('data.saved', true);
        $this->panel('serverPreferences', '0', $initial)->assertConflict();
        $this->panel('serverPreferences', '0')->assertConflict();
        $this->panel('serverPreferences', '1')->assertOk()->assertJsonPath('data.values.locale', 'fr');
        $global = $this->panel('serverNotifications', '0')->assertOk()->json('data.values');
        $this->assertSame('en', $global['locale']);
        $global['minimum_severity'] = 'critical';
        $this->panel('serverNotifications', '0', $global)->assertOk()->assertJsonPath('data.saved', true);
        $this->panel('serverNotifications', '1')->assertOk()->assertJsonPath('data.values.minimum_severity', 'critical');
        $this->connect(User::factory()->create());
        $this->panel('serverNotifications', '1', $global)->assertForbidden();
        $this->panel('serverPreferences', '0')->assertJsonPath('data.values.locale', 'en');
    }

    public function test_the_reminder_confirmation_is_scoped_and_only_snoozes_for_its_actor(): void
    {
        $site = Site::create(['name' => 'East']);
        $plant = Plant::create([
            'name' => 'Reminder', 'creation_key' => (string) Str::uuid(), 'creation_hash' => str_repeat('b', 64),
            'strain_id' => Strain::create(['name' => 'Example'])->id, 'site_id' => $site->id, 'phase' => 'growth',
            'started_at' => now()->subDays(5), 'phase_started_at' => now()->subDays(5),
            'phase_due_at' => now()->subDays(3), 'duration_snapshot' => [],
        ]);
        $reader = User::factory()->create(['location_access' => [['type' => 'site', 'id' => $site->id]]]);
        $this->connect($reader);
        $this->panel('serverRights')->assertJsonFragment(['label' => 'serverScope', 'detail' => 'East']);
        $id = $this->panel('serverDue')->assertOk()->assertJsonPath('data.rows.0.screen', 'serverSnooze')->json('data.rows.0.id');
        $this->panel('serverSnooze', $id)->assertOk()->assertJsonPath('data.subject', $plant->displayName());
        $this->panel('serverSnooze', $id, ['confirm' => 'true'])->assertOk();
        $this->panel('serverDue')->assertJsonCount(0, 'data.rows');
        $this->connect(User::factory()->create(['location_access' => []]));
        $this->panel('serverSnooze', $id)->assertNotFound();
        $this->panel('serverSnooze', $id, ['confirm' => 'true'])->assertNotFound();
        $this->connect(User::factory()->create());
        $this->panel('serverDue')->assertJsonCount(1, 'data.rows');
        $plant->increment('version');
        $this->panel('serverSnooze', $id, ['confirm' => 'true'])->assertNotFound();
    }

    public function test_inbox_rejects_future_cursors_and_never_acknowledges_by_opening(): void
    {
        $actor = User::factory()->create();
        $this->connect($actor);
        $this->panel('serverInbox')->assertOk()->assertJsonFragment(['screen' => 'serverDue']);
        $this->panel('serverDue')->assertOk()->assertJsonCount(0, 'data.rows');
        $this->panel('serverDeliveries')->assertOk()->assertJsonCount(0, 'data.rows');
        $through = now('UTC')->subMinute()->toISOString();
        $this->panel('serverMarkRead', $through)->assertJsonPath('data.values.confirm', 'false');
        $this->panel('serverMarkRead', now('UTC')->addHour()->toISOString(), ['confirm' => 'true'])->assertUnprocessable();
        $this->assertDatabaseMissing('notification_preferences', ['user_id' => $actor->id]);
        $this->panel('serverMarkRead', $through, ['confirm' => 'true'])->assertOk();
        $this->assertDatabaseHas('notification_preferences', ['user_id' => $actor->id]);
    }
}
