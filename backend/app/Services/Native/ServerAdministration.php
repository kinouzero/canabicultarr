<?php

namespace App\Services\Native;

use App\Http\Requests\SaveInstanceSettingsRequest;
use App\Http\Requests\SaveLifecycleSettingsRequest;
use App\Models\PermissionRole;
use App\Models\User;
use App\Services\ApplicationInfo;
use App\Services\InstanceSettings;
use App\Services\LifecycleDefinition;
use App\Services\LocationAccess;
use App\Services\PermissionRoleAdministration;
use App\Services\StrainCatalog;
use App\Services\UserAdministration;
use App\Support\ThemePalette;
use Carbon\CarbonImmutable;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Validator;
use Illuminate\Support\Str;

final class ServerAdministration
{
    private const THEME_EDITORS = [
        'serverThemePreset', 'serverThemeLight', 'serverThemeLightActions', 'serverThemeDark', 'serverThemeDarkActions',
    ];

    public const SCREENS = [
        'serverSettings', 'serverUsers', 'serverUser', 'serverProfiles', 'serverProfile', 'serverProfileUsers',
        'serverConnections', 'serverConnection', 'serverInstance', 'serverLifecycle', 'serverStage', 'serverData', 'serverAbout',
        'serverThemes', ...self::THEME_EDITORS,
        'serverCheckConnection', 'serverCollectionSettings', 'serverMqttSettings', 'serverPreviewRetention', 'serverBackups', 'serverRetention', 'serverInstanceStatus',
    ];

    private const PAGE_SIZE = 25;

    public static function links(User $actor): array
    {
        return self::allowed($actor, 'serverSettings') ? [self::link('serverSettings')] : [];
    }

    private static function allowed(User $actor, string $screen): bool
    {
        if (! $actor->is_active || app(LocationAccess::class)->restricted($actor)) {
            return false;
        }

        return match ($screen) {
            'serverUsers', 'serverUser' => $actor->can('viewAny', User::class),
            'serverProfileUsers' => $actor->can('viewAny', User::class) && $actor->can('viewAny', PermissionRole::class),
            'serverProfiles', 'serverProfile' => $actor->can('viewAny', PermissionRole::class),
            'serverLifecycle', 'serverStage' => $actor->can('lifecycle.manage'),
            default => $actor->can('instance-settings.manage'),
        };
    }

    private static function link(string $screen, string $id = '', ?string $label = null): array
    {
        return ['screen' => $screen, 'id' => $id, 'label' => $label ?? $screen];
    }

    public function handle(User $actor, string $screen, string $id, int $page, string $search, ?array $values): array
    {
        abort_unless(in_array($screen, self::SCREENS, true), 404);
        abort_unless(self::allowed($actor, $screen), 403);
        abort_if($page < 1 || $page > 10000 || mb_strlen($search) > 120, 422);
        if (! in_array($screen, ['serverUsers', 'serverProfiles', 'serverProfileUsers'], true)) {
            $paged = $screen === 'serverUser' || ($screen === 'serverLifecycle' && $id === '' && $values === null);
            abort_if($search !== '' || ($page !== 1 && ! $paged), 422);
        }
        if (in_array($screen, self::THEME_EDITORS, true)) {
            return $this->theme($actor, $screen, $id, $values);
        }
        if (in_array($screen, ['serverCheckConnection', 'serverCollectionSettings', 'serverMqttSettings'], true)) {
            return app(ServerConnectionPanels::class)->edit($actor, $screen, $id, $values);
        }
        // A connected client must never submit account, permission, credential or purge mutations.
        abort_if($values !== null && ! in_array($screen, ['serverInstance', 'serverLifecycle', 'serverStage'], true), 422);
        abort_if($id !== '' && in_array($screen, ['serverSettings', 'serverThemes', 'serverUsers', 'serverProfiles', 'serverConnections', 'serverData', 'serverBackups', 'serverRetention', 'serverInstanceStatus', 'serverAbout'], true), 422);

        return match ($screen) {
            'serverSettings' => $this->settings($actor),
            'serverUsers', 'serverProfiles', 'serverProfileUsers' => $this->directory($screen, $id, $page, trim($search)),
            'serverUser' => $this->user($actor, $id, $page),
            'serverProfile' => $this->profile($actor, $id),
            'serverConnections' => app(ServerConnectionPanels::class)->overview(),
            'serverConnection' => app(ServerConnectionPanels::class)->group($actor, $id),
            'serverPreviewRetention' => app(ServerDataPanels::class)->preview($actor, $id),
            'serverData', 'serverBackups', 'serverRetention', 'serverInstanceStatus' => app(ServerDataPanels::class)->show($actor, $screen),
            'serverAbout' => $this->about(),
            'serverInstance' => $this->instance($actor, $id, $values),
            'serverThemes' => $this->themes(),
            'serverLifecycle', 'serverStage' => app(LocationAccess::class)->run($actor,
                fn () => $this->lifecycle($actor, $screen, $id, $values, $page)),
        };
    }

    private function settings(User $actor): array
    {
        $rows = [self::link('serverInstance', (string) app(InstanceSettings::class)->get()->version)];
        foreach (['serverThemes', 'serverUsers', 'serverProfiles', 'serverConnections', 'serverLifecycle', 'serverData', 'serverAbout'] as $screen) {
            if (self::allowed($actor, $screen)) {
                $rows[] = self::link($screen);
            }
        }

        return ['rows' => $rows];
    }

    private function about(): array
    {
        $info = app(ApplicationInfo::class)->get();
        $update = $info['update'];
        $status = match ($update['status']) {
            'available' => 'serverAboutAvailable',
            'current' => 'serverAboutCurrent',
            'unknownVersion' => 'serverAboutUnknown',
            'noRelease' => 'serverAboutNoRelease',
            'inaccessible' => 'serverAboutInaccessible',
            'limited' => 'serverAboutLimited',
            default => 'serverAboutUnavailable',
        };
        $rows = [
            ['label' => 'serverAboutInstalled', ...($info['version'] === 'unknown'
                ? ['badge' => 'serverAboutUnknown'] : ['detail' => $info['version']])],
            ['label' => 'serverAboutChecked', 'at' => CarbonImmutable::parse($update['checkedAt'])->getTimestampMs(),
                'badge' => $status, 'warning' => $update['status'] !== 'current'],
        ];
        if ($update['latestVersion'] !== null) {
            $rows[] = ['label' => 'serverAboutLatest', 'detail' => $update['latestVersion'],
                'badge' => $update['prerelease'] ? 'serverAboutPreview' : ''];
        }
        $rows[] = ['name' => 'GitHub', 'detail' => ApplicationInfo::REPOSITORY];
        $rows[] = ['name' => 'PHP', 'detail' => $info['runtime']['php']];
        $rows[] = ['name' => 'Laravel', 'detail' => $info['runtime']['laravel']];
        $rows[] = ['label' => 'serverAboutWeb', 'detail' => 'Vue · TypeScript · Naive UI · Vite · Chart.js · Lucide'];
        $database = match (DB::connection()->getDriverName()) {
            'pgsql' => 'PostgreSQL', 'sqlite' => 'SQLite', default => null,
        };
        if ($database) {
            $rows[] = ['label' => 'serverAboutDatabase', 'detail' => $database];
        }
        if (config('cache.stores.'.config('cache.default').'.driver') === 'redis') {
            $rows[] = ['label' => 'serverAboutCache', 'detail' => 'Redis'];
        }
        $rows[] = ['label' => 'serverAboutFiles', ...(config('documents.disk') === 'documents_s3'
            ? ['detail' => 'S3'] : ['badge' => 'serverAboutDisk'])];

        return ['subject' => 'Canabicultarr', 'rows' => $rows];
    }

    private function directory(string $screen, string $id, int $page, string $search): array
    {
        $criteria = ['page' => $page, 'per_page' => self::PAGE_SIZE, 'search' => $search];
        $subject = '';
        if ($screen === 'serverProfileUsers') {
            abort_unless(Str::isUuid($id), 404);
            $profile = PermissionRole::findOrFail($id);
            $criteria['permission_role_id'] = $profile->id;
            $subject = $profile->name;
        }
        $records = $screen === 'serverProfiles'
            ? app(PermissionRoleAdministration::class)->search($criteria + ['status' => 'all'])
            : app(UserAdministration::class)->search($criteria);
        $rows = [];
        foreach ($records as $record) {
            $rows[] = $record instanceof User ? [
                'screen' => 'serverUser', 'id' => $record->uuid, 'name' => $record->name, 'detail' => $record->email,
                'badge' => $record->is_active ? 'serverEnabled' : 'serverDisabled',
            ] : [
                'screen' => 'serverProfile', 'id' => $record->id, 'name' => $record->name,
                'detail' => Str::limit((string) $record->description, 200),
                'badge' => $record->is_archived ? 'serverArchived' : 'serverActive',
            ];
        }

        return ['subject' => $subject, 'rows' => $rows, 'hasNext' => $records->hasMorePages(), 'searchable' => true];
    }

    private function user(User $actor, string $id, int $page): array
    {
        abort_unless(Str::isUuid($id), 404);
        $user = User::with('permissionRoles')->where('uuid', $id)->firstOrFail();
        $rows = [
            ['label' => 'serverAccountEmail', 'detail' => $user->email, 'badge' => $user->email_verified_at ? 'serverVerified' : 'serverUnverified'],
            ['label' => 'serverAccount', 'badge' => $user->is_active ? 'serverEnabled' : 'serverDisabled'],
            ...ServerAccount::accessRows($user, showOverrides: true),
        ];
        $roles = self::allowed($actor, 'serverProfile') ? $user->permissionRoles : collect();
        foreach ($roles->forPage($page, self::PAGE_SIZE) as $role) {
            $rows[] = ['screen' => 'serverProfile', 'id' => $role->id, 'name' => $role->name,
                'badge' => $role->is_archived ? 'serverArchived' : 'serverActive'];
        }

        return ['subject' => $user->name, 'rows' => $rows, 'hasNext' => $roles->count() > $page * self::PAGE_SIZE];
    }

    private function profile(User $actor, string $id): array
    {
        abort_unless(Str::isUuid($id), 404);
        $role = PermissionRole::withCount('users')->findOrFail($id);
        $rows = [
            ['label' => 'serverUsers', 'detail' => (string) $role->users_count,
                ...(self::allowed($actor, 'serverProfileUsers') ? ['screen' => 'serverProfileUsers', 'id' => $role->id] : [])],
            ...ServerAccount::permissionRows($role->grants()),
        ];
        if (filled($role->description)) {
            $rows[] = ['label' => 'serverDescription', 'detail' => $role->description];
        }

        return ['subject' => $role->name, 'rows' => $rows];
    }

    private function instance(User $actor, string $id, ?array $values): array
    {
        $service = app(InstanceSettings::class);
        $settings = $service->get();
        abort_unless((string) $settings->version === $id, 409);
        $fields = ['siteTitle' => $settings->site_title, 'siteSubtitle' => (string) $settings->site_subtitle,
            'dateFormat' => $settings->date_format, 'time24' => $settings->time_format === '24' ? 'true' : 'false'];
        if ($values === null) {
            return ['values' => $fields, 'rows' => [
                ['label' => 'serverTimeZone', 'detail' => config('app.display_timezone') ?? 'UTC'],
            ]];
        }
        $this->checkFields($fields, $values);
        $data = Validator::make([
            'version' => $settings->version, 'site_title' => trim($values['siteTitle']),
            'site_subtitle' => trim($values['siteSubtitle']) === '' ? null : trim($values['siteSubtitle']),
            'date_format' => $values['dateFormat'], 'time_format' => $values['time24'] === 'true' ? '24' : '12',
        ], (new SaveInstanceSettingsRequest)->rules())->validate();
        $service->save($actor, $data);

        return ['saved' => true];
    }

    private function themes(): array
    {
        $version = (string) app(InstanceSettings::class)->get()->version;

        return ['rows' => array_map(static fn (string $screen) => self::link($screen, $version), self::THEME_EDITORS)];
    }

    private function theme(User $actor, string $screen, string $id, ?array $values): array
    {
        $service = app(InstanceSettings::class);
        $settings = $service->get();
        abort_unless((string) $settings->version === $id, 409);
        $theme = ThemePalette::resolve($settings->theme);
        $preset = $screen === 'serverThemePreset';
        if ($preset) {
            $fields = ['preset' => $theme['preset']];
        } else {
            $mode = str_starts_with($screen, 'serverThemeLight') ? 'light' : 'dark';
            $keys = str_ends_with($screen, 'Actions') ? array_slice(ThemePalette::KEYS, 13) : array_slice(ThemePalette::KEYS, 0, 13);
            $fields = [];
            foreach ($keys as $key) {
                $fields[$key] = $theme[$mode][$key];
            }
        }
        if ($values === null) {
            $rows = [['label' => 'serverThemeHint']];
            if (! $preset) {
                $rows[] = ['label' => 'serverColorHint'];
            }

            return ['values' => $fields, 'rows' => $rows];
        }
        $this->checkFields($fields, $values);
        if ($preset) {
            $selection = $values['preset'];
            $theme = $selection === 'custom' ? [...$theme, 'preset' => 'custom'] : ThemePalette::preset($selection) ?? abort(422);
        } else {
            $colors = array_map(strtolower(...), $values);
            if (array_diff_assoc($colors, array_map(strtolower(...), $fields))) {
                $theme['preset'] = 'custom';
                $theme[$mode] = array_replace($theme[$mode], $colors);
            }
        }
        $data = Validator::make([
            'version' => $settings->version, 'date_format' => $settings->date_format,
            'time_format' => $settings->time_format, 'theme' => $theme,
        ], (new SaveInstanceSettingsRequest)->rules())->validate();
        $service->save($actor, $data);

        return ['saved' => true];
    }

    private function lifecycle(User $actor, string $screen, string $id, ?array $values, int $page): array
    {
        $catalog = app(StrainCatalog::class);
        $settings = $catalog->settings();
        $durations = $settings->durations;
        if ($screen === 'serverLifecycle' && $id === '') {
            abort_if($values !== null, 422);
            // Keep each stage with its removal action within the 50-row native panel limit.
            $perPage = 20;
            $rows = $page === 1 ? [self::link('serverLifecycle', (string) $settings->version, 'serverDefaults')] : [];
            foreach (array_slice($settings->stages, ($page - 1) * $perPage, $perPage) as $stage) {
                $rows[] = ['screen' => 'serverStageSummary', 'id' => $stage['id'].':'.$settings->version, ...ServerStageSettings::stageLabel($stage)];
                if (ServerStageSettings::removable($stage)) {
                    $rows[] = ['screen' => 'serverRemoveStage', 'id' => $stage['id'].':'.$settings->version,
                        'detail' => $stage['name'] ?: $stage['id'], 'warning' => true];
                }
            }

            return ['rows' => $rows, 'hasNext' => count($settings->stages) > $page * $perPage];
        }
        $rows = [];
        if ($screen === 'serverStage') {
            [$key, $version] = array_pad(explode(':', $id, 2), 2, null);
            abort_unless((string) $settings->version === $version, 409);
            $stage = LifecycleDefinition::stage($key, $settings) ?? abort(404);
            $rows[] = ServerStageSettings::stageLabel($stage);
            foreach (['watering', 'maintenance'] as $option) {
                $rows[] = ['label' => $option, 'badge' => $stage[$option] ? 'serverEnabled' : 'serverDisabled'];
            }
            if (! isset($durations[$key])) {
                abort_if($values !== null, 422);

                return ['rows' => $rows];
            }
            $fields = ['days' => (string) $durations[$key]];
        } else {
            abort_unless((string) $settings->version === $id, 409);
            $fields = ['automaticRelocation' => $settings->automatic_relocation ? 'true' : 'false',
                'alertDays' => (string) $settings->watering_alert_days,
                'moistureThreshold' => (string) $settings->watering_moisture_threshold,
                'flushDays' => (string) $durations['flush']];
        }
        if ($values === null) {
            return ['values' => $fields, 'rows' => $rows];
        }
        $this->checkFields($fields, $values);
        $data = ['version' => $settings->version, 'durations' => $durations];
        if ($screen === 'serverStage') {
            $data['durations'][$key] = $values['days'];
        } else {
            $data['automatic_relocation'] = $values['automaticRelocation'] === 'true';
            $data['watering_alert_days'] = $values['alertDays'];
            $data['watering_moisture_threshold'] = $values['moistureThreshold'];
            $data['durations']['flush'] = $values['flushDays'];
        }
        $validated = Validator::make($data, (new SaveLifecycleSettingsRequest)->rules())->validate();
        $catalog->saveSettings($actor, $validated);

        return ['saved' => true];
    }

    private function checkFields(array $fields, array $values): void
    {
        abort_if(array_diff_key($values, $fields) || array_diff_key($fields, $values), 422);
        foreach ($values as $key => $value) {
            abort_unless(is_string($value), 422);
            if (in_array($key, ['time24', 'automaticRelocation'], true)) {
                abort_unless(in_array($value, ['true', 'false'], true), 422);
            }
        }
    }
}
