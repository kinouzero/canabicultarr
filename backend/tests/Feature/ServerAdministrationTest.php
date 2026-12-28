<?php

namespace Tests\Feature;

use App\Models\InstanceSetting;
use App\Models\LifecycleSetting;
use App\Models\PermissionRole;
use App\Models\User;
use App\Services\Native\ServerAdministration;
use App\Services\NativeDeviceSessions;
use App\Support\ThemePalette;
use Database\Seeders\AccessProfileSeeder;
use Illuminate\Foundation\Testing\RefreshDatabase;
use Illuminate\Support\Facades\Http;
use Illuminate\Testing\TestResponse;
use Tests\TestCase;

final class ServerAdministrationTest extends TestCase
{
    use RefreshDatabase;

    private function connect(?User $actor = null): User
    {
        $actor ??= User::factory()->create(['permission_role_ids' => [AccessProfileSeeder::defaultProfile('administrator')->id]]);
        $this->withToken(app(NativeDeviceSessions::class)->login($actor, 'Test client')['token']);

        return $actor;
    }

    private function panel(string $screen, string $id = '', ?array $values = null, string $search = '', int $page = 1): TestResponse
    {
        return $this->postJson('https://localhost/api/v1/native/workspace', [
            'screen' => $screen, 'id' => $id, 'page' => $page, 'search' => $search,
            'save' => $values !== null, 'values' => $values ?? [],
        ]);
    }

    public function test_direct_routes_and_home_recheck_current_access_even_for_an_already_paired_device(): void
    {
        $this->panel('serverSettings')->assertUnauthorized();
        $actor = $this->connect();
        $this->panel('serverHome')->assertOk()->assertJsonFragment(['screen' => 'serverSettings']);
        $actor->forceFill(['permission_denials' => ['administration.view']])->save();
        $this->panel('serverHome')->assertOk()->assertJsonMissing(['screen' => 'serverSettings']);
        foreach (ServerAdministration::SCREENS as $screen) {
            $this->panel($screen)->assertForbidden();
        }

        $this->connect(User::factory()->create(['permission_grants' => ['integrations.manage'], 'location_access' => []]));
        $this->panel('serverConnection', 'homebridge')->assertForbidden();
        $this->panel('serverStage', 'growth:1', ['days' => '7'])->assertForbidden();
    }

    public function test_about_shares_the_web_update_check_without_exposing_urls_or_connection_settings(): void
    {
        Http::preventStrayRequests();
        Http::fake(['https://api.github.com/repos/kinouzero/canabicultarr/releases*' => Http::response([[
            'draft' => false, 'published_at' => '2026-07-14T00:00:00Z', 'tag_name' => 'v0.3.0-beta.1',
            'prerelease' => true, 'html_url' => 'https://private-host.invalid/release', 'body' => 'private-body',
        ]])]);
        config(['app.version' => '0.2.0', 'documents.disk' => 'documents_s3', 'filesystems.disks.documents_s3.key' => 'private-key']);
        $this->connect();
        $this->panel('serverSettings')->assertOk()->assertJsonFragment(['screen' => 'serverAbout']);
        $this->panel('serverAbout', 'untrusted')->assertUnprocessable();
        $this->panel('serverAbout', values: ['refresh' => 'true'])->assertUnprocessable();
        Http::assertNothingSent();
        $this->panel('serverAbout')->assertOk()->assertDontSee('private-')
            ->assertJsonFragment(['label' => 'serverAboutInstalled', 'detail' => '0.2.0'])
            ->assertJsonFragment(['label' => 'serverAboutChecked', 'badge' => 'serverAboutAvailable', 'warning' => true])
            ->assertJsonFragment(['label' => 'serverAboutLatest', 'detail' => '0.3.0-beta.1', 'badge' => 'serverAboutPreview'])
            ->assertJsonFragment(['name' => 'PHP', 'detail' => PHP_VERSION])
            ->assertJsonFragment(['name' => 'Laravel', 'detail' => app()->version()])
            ->assertJsonFragment(['label' => 'serverAboutDatabase'])
            ->assertJsonFragment(['label' => 'serverAboutFiles', 'detail' => 'S3']);
        $this->panel('serverAbout')->assertOk();
        Http::assertSentCount(1);
    }

    public function test_about_keeps_local_version_information_when_releases_are_unavailable(): void
    {
        Http::preventStrayRequests();
        Http::fake(['https://api.github.com/repos/kinouzero/canabicultarr/releases*' => Http::failedConnection()]);
        $this->connect();
        $this->panel('serverAbout')->assertOk()->assertJsonFragment(['label' => 'serverAboutInstalled'])
            ->assertJsonFragment(['badge' => 'serverAboutUnavailable'])->assertJsonMissing(['label' => 'serverAboutLatest']);
    }

    public function test_account_and_profile_search_is_paginated_and_never_grants_write_access(): void
    {
        $this->connect();
        $role = PermissionRole::create(['name' => 'North_Desk', 'permissions' => ['plants.manage']]);
        $target = User::factory()->create(['name' => 'Operator %', 'permission_role_ids' => [$role->id]]);
        User::factory()->count(25)->create(['name' => 'Operator']);
        $this->panel('serverUsers', search: 'operator')->assertOk()->assertJsonPath('data.hasNext', true);
        $this->panel('serverUsers', search: 'operator', page: 2)->assertOk()->assertJsonPath('data.hasNext', false);
        $this->panel('serverUsers', search: '%')->assertOk()->assertJsonCount(1, 'data.rows')
            ->assertJsonPath('data.rows.0.id', $target->uuid)->assertDontSee($target->password);
        $this->panel('serverUser', $target->uuid)->assertOk()->assertJsonFragment(['id' => $role->id])
            ->assertDontSee($target->password)->assertJsonMissingPath('data.values');
        $this->panel('serverProfiles', search: '_Desk')->assertOk()->assertJsonPath('data.rows.0.id', $role->id);
        $this->panel('serverProfile', $role->id)->assertOk()->assertJsonPath('data.subject', $role->name);
        $this->panel('serverUser', $target->uuid, ['permission_grants' => 'administration.view'])->assertUnprocessable();
        $this->panel('serverProfile', $role->id, ['permissions' => 'administration.view'])->assertUnprocessable();
        $this->assertFalse($target->fresh()->isAdministrator());
    }

    public function test_profile_member_filter_is_scoped_and_individual_grants_and_denials_are_visible(): void
    {
        $this->connect();
        $role = PermissionRole::create(['name' => 'Operator', 'permissions' => ['plants.manage']]);
        $target = User::factory()->create(['name' => 'Jordan', 'permission_role_ids' => [$role->id],
            'permission_grants' => ['assets.manage'], 'permission_denials' => ['plants.manage']]);
        User::factory()->create(['name' => 'Jordan Other']);
        $this->panel('serverProfile', $role->id)->assertOk()
            ->assertJsonFragment(['screen' => 'serverProfileUsers', 'id' => $role->id]);
        $this->panel('serverProfileUsers', $role->id, search: 'Jordan')->assertOk()
            ->assertJsonCount(1, 'data.rows')->assertJsonPath('data.rows.0.id', $target->uuid);
        $this->panel('serverProfileUsers', $role->id, ['permissions' => 'administration.view'])->assertUnprocessable();
        $this->panel('serverUser', $target->uuid)->assertOk()
            ->assertJsonFragment(['label' => 'serverPlantRights', 'badge' => 'serverDirectDenial'])
            ->assertJsonFragment(['label' => 'serverHardware', 'badge' => 'serverDirectGrant']);
        $this->connect($target);
        $this->panel('serverProfileUsers', $role->id)->assertForbidden();
    }

    public function test_connection_overview_exposes_presence_and_locks_without_probing_or_returning_values(): void
    {
        $this->connect();
        Http::fake();
        config(['homebridge.url' => 'https://private-host.example.test', 'homebridge.username' => 'private-login',
            'homebridge.password' => 'private-password', 'connection_settings.homebridge.HOMEBRIDGE_PASSWORD.locked' => true]);
        $this->panel('serverConnections')->assertOk()->assertDontSee('private-')
            ->assertJsonFragment(['id' => 'homebridge', 'badge' => 'serverSet']);
        $this->panel('serverConnection', 'homebridge')->assertOk()->assertDontSee('private-')
            ->assertJsonFragment(['name' => 'HOMEBRIDGE_PASSWORD', 'badge' => 'serverSet', 'label' => 'serverLocked']);
        $this->panel('serverConnection', 'homebridge', ['HOMEBRIDGE_PASSWORD' => 'new'])->assertUnprocessable();
        $this->panel('serverConnection', 'unknown')->assertNotFound();
        $this->panel('serverData')->assertOk()->assertJsonFragment(['label' => 'serverRetention'])->assertDontSee('private-');
        $this->panel('serverData', values: ['purge' => 'true'])->assertUnprocessable();
        Http::assertNothingSent();
    }

    public function test_instance_editor_only_changes_valid_branding_and_clock_settings_at_the_expected_revision(): void
    {
        $this->connect();
        $links = $this->panel('serverSettings')->assertOk()->json('data.rows');
        $id = collect($links)->firstWhere('screen', 'serverInstance')['id'];
        $fields = $this->panel('serverInstance', $id)->assertOk()->json('data.values');
        $this->panel('serverInstance', $id, [...$fields, 'time24' => 'not-a-boolean'])->assertUnprocessable();
        $this->panel('serverInstance', $id, [...$fields, 'siteTitle' => str_repeat('a', 81)])->assertUnprocessable();
        $this->panel('serverInstance', $id, [...$fields, 'oidc_provider_name' => 'Other'])->assertUnprocessable();
        $this->assertSame('d/m/Y', $fields['dateFormat']);
        $this->panel('serverInstance', $id, [...$fields, 'dateFormat' => 'invalid'])->assertUnprocessable();
        $this->panel('serverInstance', $id, ['siteTitle' => 'New', 'siteSubtitle' => '', 'time24' => 'false', 'dateFormat' => 'localized-long'])
            ->assertOk()->assertJsonPath('data.saved', true);
        $this->panel('serverInstance', $id, $fields)->assertConflict();
        $settings = InstanceSetting::findOrFail(1);
        $this->assertSame('New', $settings->site_title);
        $this->assertNull($settings->site_subtitle);
        $this->assertSame('12', $settings->time_format);
        $this->assertSame('localized-long', $settings->date_format);
    }

    public function test_theme_menu_and_presets_share_the_web_palettes_and_instance_revision(): void
    {
        $actor = $this->connect();
        $this->panel('serverSettings')->assertOk()->assertJsonPath('data.rows.0.screen', 'serverInstance')
            ->assertJsonPath('data.rows.1.screen', 'serverThemes')->assertJsonPath('data.rows.1.id', '');
        $menu = $this->panel('serverThemes')->assertOk()->assertJsonMissingPath('data.values')->json('data.rows');
        $this->assertSame(['serverThemePreset', 'serverThemeLight', 'serverThemeLightActions', 'serverThemeDark', 'serverThemeDarkActions'],
            array_column($menu, 'screen'));
        $this->assertSame(array_fill(0, 5, '1'), array_column($menu, 'id'));
        $this->panel('serverThemePreset', '1')->assertOk()->assertJsonPath('data.values', ['preset' => 'botanical']);
        $presets = json_decode(file_get_contents(resource_path('theme-presets.json')), true, 8, JSON_THROW_ON_ERROR);
        $version = 1;
        foreach (['ocean', 'terracotta', 'slate', 'botanical', 'custom'] as $name) {
            $this->panel('serverThemePreset', (string) $version, ['preset' => $name])->assertOk()->assertJsonPath('data.saved', true);
            $settings = InstanceSetting::findOrFail(1);
            $this->assertSame(++$version, $settings->version);
            $this->assertSame(['preset' => $name, ...$presets[$name === 'custom' ? 'botanical' : $name]], $settings->theme);
        }
        $this->panel('serverInstance', '1')->assertConflict();
        $this->panel('serverThemeDark', '1')->assertConflict();
        $this->panel('serverThemePreset', '1', ['preset' => 'ocean'])->assertConflict();
        $this->assertDatabaseHas('settings_history', ['setting_group' => 'instance', 'version' => $version, 'actor_id' => $actor->id]);
    }

    public function test_theme_edits_only_change_the_selected_colors_and_preserve_unrelated_instance_settings(): void
    {
        $this->connect();
        $settings = InstanceSetting::findOrFail(1);
        $settings->update(['site_title' => 'Private title', 'date_format' => 'Y-m-d', 'time_format' => '12',
            'oidc_provider_name' => 'Private provider']);
        $unchanged = $settings->except(['theme', 'version', 'created_at', 'updated_at']);
        $theme = $settings->theme;
        $version = $settings->version;
        foreach (['light', 'dark'] as $mode) {
            foreach (['' => array_slice(ThemePalette::KEYS, 0, 13), 'Actions' => array_slice(ThemePalette::KEYS, 13)] as $suffix => $keys) {
                $screen = 'serverTheme'.ucfirst($mode).$suffix;
                $fields = $this->panel($screen, (string) $version)->assertOk()->assertDontSee('Private')->json('data.values');
                $this->assertSame($keys, array_keys($fields));
                $this->assertSame(array_intersect_key($theme[$mode], $fields), $fields);
                $this->panel($screen, (string) $version, array_map(strtoupper(...), $fields))->assertOk();
                $this->assertSame($theme, $settings->fresh()->theme);
                $fields[$keys[0]] = '#AABBCC';
                $this->panel($screen, (string) $version, $fields)->assertOk()->assertJsonPath('data.saved', true);
                $theme['preset'] = 'custom';
                $theme[$mode][$keys[0]] = '#aabbcc';
                $this->assertSame(++$version, $settings->refresh()->version);
                $this->assertSame($theme, $settings->theme);
                $this->assertSame($unchanged, $settings->except(['theme', 'version', 'created_at', 'updated_at']));
            }
        }
        $this->panel('serverThemePreset', (string) $version, ['preset' => 'custom'])->assertOk();
        $this->assertSame($theme, $settings->refresh()->theme);
        $this->assertSame($version, $settings->version);
    }

    public function test_theme_writes_require_complete_valid_fields_and_current_administrator_rights(): void
    {
        $actor = $this->connect();
        $screen = 'serverThemeLight';
        $fields = $this->panel($screen, '1')->assertOk()->json('data.values');
        $this->panel('serverThemes', '1')->assertUnprocessable();
        $this->panel('serverThemes', values: ['preset' => 'custom'])->assertUnprocessable();
        $this->panel('serverThemePreset', '1', ['preset' => 'unknown'])->assertUnprocessable();
        $this->panel('serverThemePreset', '1', ['preset' => 'custom', 'theme' => 'x'])->assertUnprocessable();
        $this->panel($screen, '1', [...$fields, 'oidc_provider_name' => 'Override'])->assertUnprocessable();
        $this->panel($screen, '1', [...$fields, 'overlay' => '#112233'])->assertUnprocessable();
        $this->panel($screen, '1', array_slice($fields, 1))->assertUnprocessable();
        foreach (['', '#abc', '112233', '#zzzzzz', 'url(example)'] as $bad) {
            $this->panel($screen, '1', [...$fields, 'accent' => $bad])->assertUnprocessable();
        }
        $actor->forceFill(['permission_denials' => ['administration.view']])->save();
        $this->panel($screen, '1', [...$fields, 'accent' => '#123456'])->assertForbidden();
        $this->assertSame(1, InstanceSetting::findOrFail(1)->version);
        $this->assertDatabaseCount('settings_history', 0);
    }

    public function test_lifecycle_defaults_and_timed_stages_share_validation_and_revision_control(): void
    {
        $this->connect();
        $settings = LifecycleSetting::findOrFail(1);
        $rows = collect($this->panel('serverLifecycle')->assertOk()->json('data.rows'));
        $defaults = $rows->firstWhere('label', 'serverDefaults')['id'];
        $stage = $rows->firstWhere('label', 'growth')['id'];
        $planned = $rows->firstWhere('label', 'planned')['id'];
        $this->panel('serverStage', $planned)->assertOk()->assertJsonMissingPath('data.values');
        $this->panel('serverStage', $planned, ['days' => '2'])->assertUnprocessable();
        $this->panel('serverStage', $stage, ['days' => '0'])->assertUnprocessable();
        $this->panel('serverStage', $stage, ['days' => '12', 'stage' => 'planned'])->assertUnprocessable();
        $this->panel('serverStage', $stage, ['days' => '12'])->assertOk()->assertJsonPath('data.saved', true);
        $this->panel('serverLifecycle', $defaults)->assertConflict();
        $this->panel('serverStage', $stage, ['days' => '15'])->assertConflict();
        $defaults = $this->panel('serverLifecycle')->assertOk()->json('data.rows.0.id');
        $values = $this->panel('serverLifecycle', $defaults)->assertOk()->json('data.values');
        $this->panel('serverLifecycle', $defaults, [...$values, 'moistureThreshold' => '100.01'])->assertUnprocessable();
        $this->panel('serverLifecycle', $defaults, [...$values, 'moistureThreshold' => '32.5', 'flushDays' => '0'])
            ->assertOk()->assertJsonPath('data.saved', true);
        $updated = $settings->fresh();
        $this->assertSame(32.5, $updated->watering_moisture_threshold);
        $this->assertEquals([...$settings->durations, 'growth' => 12, 'flush' => 0], $updated->durations);
        $this->assertEquals($settings->stages, $updated->stages);
    }
}
