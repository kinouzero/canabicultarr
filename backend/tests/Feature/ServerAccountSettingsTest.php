<?php

namespace Tests\Feature;

use App\Models\OidcIdentity;
use App\Models\Passkey;
use App\Models\User;
use App\Services\NativeDeviceSessions;
use App\Services\UiPreferences;
use Illuminate\Foundation\Testing\RefreshDatabase;
use Illuminate\Support\Facades\Mail;
use Illuminate\Support\Facades\Notification;
use Tests\Support\NativePanels;
use Tests\TestCase;

final class ServerAccountSettingsTest extends TestCase
{
    use NativePanels;
    use RefreshDatabase;

    private function connect(User $actor): void
    {
        $this->withToken(app(NativeDeviceSessions::class)->login($actor, 'Test client')['token']);
    }

    private function target(string $screen): string
    {
        $rows = $this->panel('serverAccount', '')->assertOk()->json('data.rows');

        return collect($rows)->sole('screen', $screen)['id'];
    }

    public function test_security_status_never_returns_or_changes_credentials(): void
    {
        $actor = User::factory()->create();
        $this->connect($actor);
        config(['oidc.issuer' => 'https://issuer.example.test']);
        OidcIdentity::create(['user_id' => $actor->id, 'issuer' => config('oidc.issuer'), 'subject' => 'private-subject']);
        $this->panel('serverSecurity', '')->assertOk()->assertDontSee('private-subject')->assertDontSee($actor->password)
            ->assertJsonFragment(['label' => 'serverOidc', 'badge' => 'serverAlreadyLinked'])
            ->assertJsonFragment(['screen' => 'serverDevices']);
        config(['oidc.issuer' => 'https://other.example.test']);
        $this->panel('serverSecurity', '')->assertOk()->assertJsonFragment(['label' => 'serverOidc', 'badge' => 'serverUnset']);
        $this->panel('serverSecurity', '', ['confirm' => 'true'])->assertUnprocessable();
    }

    public function test_passkey_inventory_only_lists_names_and_dates_for_the_current_user_and_origin(): void
    {
        $actor = User::factory()->create();
        $this->connect($actor);
        $other = User::factory()->create();
        foreach ([[$actor, 'localhost', 'Phone'], [$actor, 'other.invalid', 'Other host'], [$other, 'localhost', 'Other account']] as [$owner, $host, $name]) {
            Passkey::create(['user_id' => $owner->id, 'rp_id' => $host, 'name' => $name,
                'credential_hash' => hash('sha256', $name), 'credential' => ['private-field']]);
        }
        $this->panel('serverSecurity', '')->assertOk()->assertJsonFragment(['screen' => 'serverPasskeys', 'detail' => '1']);
        $this->panel('serverPasskeys', '')->assertOk()->assertJsonCount(1, 'data.rows')
            ->assertJsonFragment(['name' => 'Phone', 'badge' => 'serverKeyAdded'])
            ->assertDontSee('private-field')->assertDontSee(hash('sha256', 'Phone'));
        $this->panel('serverPasskeys', $other->uuid)->assertUnprocessable();
        $this->panel('serverPasskeys', '', ['confirm' => 'true'])->assertUnprocessable();
    }

    public function test_paired_devices_can_only_change_their_own_display_name(): void
    {
        Mail::fake();
        Notification::fake();
        config(['database.redis.client' => 'mock']);
        $this->mock(UiPreferences::class)->shouldReceive('snapshot')->andReturn([]);
        $actor = User::factory()->create(['name' => 'Original']);
        $other = User::factory()->create(['name' => 'Other']);
        $identity = OidcIdentity::create(['user_id' => $actor->id, 'issuer' => 'https://identity.example.test', 'subject' => 'example']);
        $this->connect($actor);
        $id = $this->target('serverEditAccount');
        $this->panel('serverEditAccount', $id)->assertOk()->assertJsonPath('data.values', ['name' => 'Original'])
            ->assertJsonFragment(['label' => 'serverAccountEmail', 'name' => $actor->email, 'badge' => 'serverVerified'])
            ->assertJsonMissingPath('data.values.email');
        foreach ([['name' => '  '], ['name' => "a\0b"], ['name' => str_repeat('x', 121)], ['name' => 'New', 'email' => 'other@example.test'],
            ['name' => 'New', 'permission_role_ids' => '1'], ['name' => 'New', 'user_id' => $other->uuid]] as $fields) {
            $this->panel('serverEditAccount', $id, $fields)->assertUnprocessable();
        }
        $this->assertSame('Original', $actor->fresh()->name);
        $this->panel('serverEditAccount', $id, ['name' => '   New name   '])->assertOk()->assertJsonPath('data.saved', true);
        $this->panel('serverEditAccount', $id, ['name' => 'Stale'])->assertConflict();
        $this->panel('serverAccount', '')->assertOk()->assertJsonPath('data.subject', 'New name');
        $current = $actor->fresh();
        $this->assertSame($actor->email, $current->email);
        $this->assertEquals($actor->email_verified_at, $current->email_verified_at);
        $this->assertSame($actor->session_version, $current->session_version);
        $this->assertSame($actor->permission_role_ids, $current->permission_role_ids);
        $this->assertNull($current->pendingEmailChange);
        $this->assertSame($actor->id, $identity->fresh()->user_id);
        $this->connect($other);
        $this->panel('serverEditAccount', $id, ['name' => 'Wrong account'])->assertConflict();
        $this->assertSame('Other', $other->fresh()->name);
        Notification::assertNothingSent();
        Mail::assertNothingOutgoing();
    }

    public function test_shared_dashboard_choices_are_scoped_validated_and_protected_against_stale_edits(): void
    {
        config(['database.redis.client' => 'mock']);
        $actor = User::factory()->create();
        $other = User::factory()->create();
        $this->connect($actor);
        $stored = ['layout:dashboard:phase' => '"growth"'];
        $preferences = $this->mock(UiPreferences::class);
        $preferences->shouldReceive('snapshot')->andReturnUsing(function (User $user, array $keys) use (&$stored) {
            return array_intersect_key($stored, array_flip($keys)) + array_fill_keys($keys, '');
        });
        $preferences->shouldReceive('updateSnapshot')->twice()
            ->andReturnUsing(function (User $user, array $snapshot, array $changes) use (&$stored, $actor) {
                $this->assertSame($actor->id, $user->id);
                $this->assertEqualsCanonicalizing(['layout:dashboard:status', 'layout:dashboard:due', 'layout:dashboard:channels', 'layout:dashboard:phase'], array_keys($snapshot));
                foreach ($changes as $key => $value) {
                    $this->assertSame($stored[$key] ?? '', $snapshot[$key]);
                    $stored[$key] = json_encode($value, JSON_THROW_ON_ERROR);
                }
            });
        $screen = 'serverDisplayPreferences';
        $id = $this->target($screen);
        $this->panel($screen, $id)->assertOk()->assertJsonPath('data.values', ['status' => 'active', 'channels' => 'true']);
        $display = ['status' => 'due', 'channels' => 'false'];
        foreach ([['channels' => 'false'], ['status' => 'planned', 'channels' => '0'],
            ['status' => 'archived', 'channels' => 'true'], $display + ['user_id' => $other->uuid]] as $invalid) {
            $this->panel($screen, $id, $invalid)->assertUnprocessable();
        }
        $this->connect($other);
        $this->panel($screen, $id, $display)->assertConflict();
        $this->connect($actor);
        $this->panel($screen, $id, $display)->assertOk()->assertJsonPath('data.saved', true);
        $this->assertSame('"active"', $stored['layout:dashboard:status']);
        $this->assertSame('true', $stored['layout:dashboard:due']);
        $this->assertSame('false', $stored['layout:dashboard:channels']);
        $this->panel($screen, $id, $display)->assertConflict();
        $current = $this->target($screen);
        $this->panel($screen, $current)->assertOk()->assertJsonPath('data.values', $display);
        $this->assertSame('"growth"', $stored['layout:dashboard:phase']);
        $stored['layout:dashboard:phase'] = '"flowering"';
        $planned = ['status' => 'planned', 'channels' => 'true'];
        $this->panel($screen, $current, $planned)->assertConflict();
        $this->panel($screen, $this->target($screen), $planned)->assertOk();
        $this->assertSame('"planned"', $stored['layout:dashboard:status']);
        $this->assertSame('false', $stored['layout:dashboard:due']);
        $this->assertSame('true', $stored['layout:dashboard:channels']);
        $this->assertSame('""', $stored['layout:dashboard:phase']);
    }

    public function test_missing_preferences_store_keeps_the_profile_available_without_accepting_changes(): void
    {
        config(['database.redis.client' => 'phpredis']);
        if (extension_loaded('redis')) {
            $this->mock(UiPreferences::class)->shouldReceive('snapshot')->andThrow(new \RedisException('Unavailable'));
        }
        $this->connect(User::factory()->create());
        $this->panel('serverAccount', '')->assertOk()->assertJsonFragment(['screen' => 'serverEditAccount'])
            ->assertJsonMissing(['screen' => 'serverDisplayPreferences']);
        $this->panel('serverDisplayPreferences', '0123456789abcdef', ['status' => 'active', 'channels' => 'false'])->assertStatus(503);
    }
}
