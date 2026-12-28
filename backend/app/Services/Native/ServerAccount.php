<?php

namespace App\Services\Native;

use App\Http\Requests\UpdateAccountProfileRequest;
use App\Models\AlertEpisode;
use App\Models\OidcIdentity;
use App\Models\Passkey;
use App\Models\Plant;
use App\Models\User;
use App\Services\AccountProfile;
use App\Services\InventoryLocations;
use App\Services\LocationAccess;
use App\Services\NotificationAdministration;
use App\Services\NotificationConfiguration;
use App\Services\NotificationInbox;
use App\Services\PasskeyAuthentication;
use App\Services\PlantInboxActions;
use App\Services\UiPreferences;
use Carbon\CarbonImmutable;
use Illuminate\Database\Query\Builder;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Gate;
use Illuminate\Support\Facades\Log;
use Illuminate\Support\Facades\Validator;
use Illuminate\Support\Str;
use RedisException;

final class ServerAccount
{
    public const SCREENS = ['serverAccount', 'serverSecurity', 'serverPasskeys', 'serverEditAccount', 'serverDisplayPreferences', 'serverRights', 'serverDevices', 'serverRemoveDevice', 'serverPreferences', 'serverNotifications', 'serverDeliveries', 'serverInbox', 'serverDue', 'serverSnooze', 'serverMarkRead'];

    private const DISPLAY_KEYS = ['layout:dashboard:status', 'layout:dashboard:due', 'layout:dashboard:channels', 'layout:dashboard:phase'];

    private const PERMISSIONS = [
        'administration.view' => 'serverAdministration', 'plants.manage' => 'serverPlantRights', 'strains.manage' => 'serverStrains',
        'locations.manage' => 'serverLocations', 'assets.manage' => 'serverHardware', 'sensors.manage' => 'serverChannels',
        'inventory.manage' => 'serverInventory', 'alerts.manage' => 'serverAlerts', 'integrations.manage' => 'serverSources',
    ];

    public function __construct(private NotificationAdministration $notifications, private NotificationInbox $inbox) {}

    public static function links(User $actor): array
    {
        $rows = [['screen' => 'serverAccount', 'name' => $actor->name]];
        if ($actor->can('notifications.view')) {
            $rows[] = ['screen' => 'serverInbox'];
        }

        return $rows;
    }

    public function handle(User $actor, string $screen, string $id, int $page, string $search, ?array $values): array
    {
        abort_if($search !== '', 422);
        if (! in_array($screen, ['serverPasskeys', 'serverDevices', 'serverDeliveries', 'serverInbox', 'serverDue'], true)) {
            abort_if($page !== 1, 422);
        }
        if (in_array($screen, ['serverEditAccount', 'serverDisplayPreferences'], true)) {
            abort_unless(preg_match('/^[0-9a-f]{16}$/D', $id), 422);
            if ($values === null) {
                return $this->settings($actor, $screen, $id, null);
            }

            return DB::transaction(function () use ($actor, $screen, $id, $values) {
                $current = User::whereKey($actor->id)->lockForUpdate()->firstOrFail();
                abort_unless($current->is_active && $current->session_version === $actor->session_version, 403);

                return $this->settings($current, $screen, $id, $values);
            });
        }
        if (in_array($screen, ['serverPreferences', 'serverNotifications'], true)) {
            return $this->preferences($actor, $screen === 'serverNotifications', $id, $values);
        }
        if ($screen === 'serverRemoveDevice') {
            return $this->removeDevice($actor, $id, $values);
        }
        if (in_array($screen, ['serverSnooze', 'serverMarkRead'], true)) {
            return $this->confirmInbox($actor, $screen, $id, $values);
        }
        abort_if($values !== null || $id !== '', 422);

        return match ($screen) {
            'serverAccount' => $this->account($actor),
            'serverSecurity' => $this->security($actor),
            'serverPasskeys' => $this->passkeys($actor, $page),
            'serverRights' => ['rows' => self::accessRows($actor)],
            'serverDevices' => $this->devices($actor, $page),
            'serverDeliveries' => $this->deliveries($actor, $page),
            'serverInbox' => $this->feed($actor, $page),
            'serverDue' => $this->pending($actor, $page),
            default => abort(422),
        };
    }

    private function security(User $actor): array
    {
        Gate::forUser($actor)->authorize('account.security');
        $linked = OidcIdentity::where('user_id', $actor->id)->where('issuer', config('oidc.issuer'))->exists();
        $passkeys = app(PasskeyAuthentication::class)->keys($actor, request())->count();

        return ['rows' => [
            ['label' => 'serverLocalPassword', 'badge' => config('auth.local_enabled') && filled($actor->password) ? 'serverSet' : 'serverUnset'],
            ['label' => 'serverOidc', 'badge' => $linked ? 'serverAlreadyLinked' : 'serverUnset'],
            ['screen' => 'serverPasskeys', 'detail' => (string) $passkeys],
            ['screen' => 'serverDevices'],
            ['label' => 'serverSecurityHint'],
        ]];
    }

    private function passkeys(User $actor, int $page): array
    {
        Gate::forUser($actor)->authorize('account.security');
        $keys = app(PasskeyAuthentication::class)->keys($actor, request())
            ->latest()->orderBy('id')->simplePaginate(20, ['name', 'created_at', 'last_used_at'], 'page', $page);
        $rows = $keys->map(fn (Passkey $key) => [
            'name' => $key->name, 'at' => ($key->last_used_at ?? $key->created_at)->getTimestampMs(),
            'badge' => $key->last_used_at ? 'serverKeyUsed' : 'serverKeyAdded',
        ])->all();

        return ['rows' => $rows, 'hasNext' => $keys->hasMorePages()];
    }

    private function account(User $actor): array
    {
        $rows = [self::emailRow($actor)];
        if ($actor->can('account.profile')) {
            $rows[] = ['screen' => 'serverEditAccount', 'id' => self::profileRevision($actor)];
            if ($actor->can('dashboard.view') && ($snapshot = self::snapshot($actor)) !== null) {
                $rows[] = ['screen' => 'serverDisplayPreferences', 'id' => self::revision($actor, $snapshot)];
            }
        }
        $rows[] = ['screen' => 'serverRights'];
        if ($actor->can('account.security')) {
            $rows[] = ['screen' => 'serverSecurity'];
        }
        $rows[] = ['screen' => 'serverDevices'];
        if ($actor->can('notifications.view')) {
            $rows[] = ['screen' => 'serverPreferences', 'id' => (string) $this->notifications->preferences($actor)['version']];
            $rows[] = ['screen' => 'serverDeliveries'];
            if ($actor->can('notifications.manage')) {
                $rows[] = ['screen' => 'serverNotifications', 'id' => (string) $this->notifications->status($actor)['settings']['version']];
            }
        }

        return ['subject' => $actor->name, 'rows' => $rows];
    }

    private static function emailRow(User $actor): array
    {
        return ['label' => 'serverAccountEmail', 'name' => $actor->email, 'badge' => $actor->email_verified_at ? 'serverVerified' : 'serverUnverified'];
    }

    private static function revision(User $actor, array $state): string
    {
        return substr(hash('sha256', json_encode([$actor->uuid, $state], JSON_THROW_ON_ERROR)), 0, 16);
    }

    private static function profileRevision(User $actor): string
    {
        return self::revision($actor, [$actor->name, $actor->email, $actor->getRawOriginal('updated_at')]);
    }

    private static function snapshot(User $actor): ?array
    {
        if (config('database.redis.client') === 'phpredis' && ! extension_loaded('redis')) {
            return null;
        }
        try {
            return app(UiPreferences::class)->snapshot($actor, self::DISPLAY_KEYS);
        } catch (RedisException) {
            return null;
        }
    }

    public static function dashboardPreferences(User $actor): array
    {
        return self::displayValues(self::snapshot($actor) ?? []);
    }

    private static function displayValues(array $snapshot): array
    {
        // The web dashboard always switches to active plants when showing actions due.
        return [
            'status' => match (true) {
                ($snapshot['layout:dashboard:due'] ?? '') === 'true' => 'due',
                ($snapshot['layout:dashboard:status'] ?? '') === '"planned"' => 'planned',
                default => 'active',
            },
            'channels' => ($snapshot['layout:dashboard:channels'] ?? '') === 'false' ? 'false' : 'true',
        ];
    }

    private function settings(User $actor, string $screen, string $id, ?array $values): array
    {
        Gate::forUser($actor)->authorize('account.profile');
        if ($screen === 'serverEditAccount') {
            abort_unless($id === self::profileRevision($actor), 409);
            if ($values === null) {
                return ['rows' => [self::emailRow($actor)], 'values' => ['name' => $actor->name]];
            }
            // Only a browser session may start an email change. Never trust a paired device with the recovery address.
            abort_unless(array_keys($values) === ['name'] && ! str_contains($values['name'], "\0"), 422);
            $request = new UpdateAccountProfileRequest;
            $request->setUserResolver(fn () => $actor);
            $data = Validator::make(['name' => trim($values['name']), 'email' => $actor->email], $request->rules())->validate();
            DB::transaction(function () use ($actor, $id, $data) {
                $current = User::whereKey($actor->getKey())->lockForUpdate()->firstOrFail();
                abort_unless($id === self::profileRevision($current), 409);
                app(AccountProfile::class)->update($actor, $data);
            });

            return ['saved' => true];
        }

        Gate::forUser($actor)->authorize('dashboard.view');
        $snapshot = self::snapshot($actor) ?? abort(503);
        abort_unless($id === self::revision($actor, $snapshot), 409);
        if ($values === null) {
            return ['values' => self::displayValues($snapshot)];
        }
        abort_unless(count($values) === 2 && in_array($values['status'] ?? null, ['active', 'planned', 'due'], true)
            && in_array($values['channels'] ?? null, ['true', 'false'], true), 422);
        try {
            app(UiPreferences::class)->updateSnapshot($actor, $snapshot, [
                'layout:dashboard:status' => $values['status'] === 'planned' ? 'planned' : 'active',
                'layout:dashboard:due' => $values['status'] === 'due',
                'layout:dashboard:channels' => $values['channels'] === 'true',
                // Awaiting sowing disables the phase picker on the web dashboard.
                ...$values['status'] === 'planned' ? ['layout:dashboard:phase' => ''] : [],
            ]);
        } catch (RedisException) {
            abort(503);
        }

        return ['saved' => true];
    }

    public static function accessRows(User $user, bool $showOverrides = false): array
    {
        $rows = self::permissionRows($user->effectiveOperationalPermissions(), $showOverrides ? $user : null);
        $scopes = [
            'serverScope' => app(LocationAccess::class)->describe($user),
            'serverStorage' => app(InventoryLocations::class)->describe($user),
        ];
        foreach ($scopes as $label => $scope) {
            $names = array_filter(array_column($scope ?? [], 'name'), filled(...));
            $rows[] = ['label' => $label, ...($names
                ? ['detail' => Str::limit(implode(' · ', $names), 2000)]
                : ['badge' => $scope === null ? 'serverAll' : 'serverNone'])];
        }

        return $rows;
    }

    public static function permissionRows(array $effective, ?User $overrides = null): array
    {
        $rows = [];
        $grants = $overrides?->delegatedPermissions() ?? [];
        $denials = $overrides?->deniedPermissions() ?? [];
        foreach (self::PERMISSIONS as $key => $label) {
            $rows[] = ['label' => $label, 'badge' => match (true) {
                in_array($key, $denials, true) => 'serverDirectDenial',
                in_array($key, $grants, true) => 'serverDirectGrant',
                in_array($key, $effective, true) => 'serverGranted',
                default => 'serverDenied',
            }];
        }

        return $rows;
    }

    private function paired(User $actor): Builder
    {
        return DB::table('mobile_devices')->where('user_id', $actor->id)->whereNotNull('paired_at')
            ->where(fn ($query) => $query->whereNull('expires_at')->orWhere('expires_at', '>', now()));
    }

    private function devices(User $actor, int $page): array
    {
        $current = request()->attributes->get('native_device_id');
        $devices = $this->paired($actor)->orderByDesc('paired_at')->orderBy('id')->simplePaginate(20, ['id', 'label', 'paired_at'], 'page', $page);

        return ['rows' => $devices->map(fn ($device) => [
            'name' => $device->label, 'at' => CarbonImmutable::parse($device->paired_at)->getTimestampMs(),
            ...($current === $device->id ? ['badge' => 'serverCurrent'] : ['screen' => 'serverRemoveDevice', 'id' => $device->id]),
        ])->all(), 'hasNext' => $devices->hasMorePages()];
    }

    private function removeDevice(User $actor, string $id, ?array $values): array
    {
        abort_unless(Str::isUuid($id), 422);
        $id = strtolower($id);
        abort_if($id === request()->attributes->get('native_device_id'), 403);
        $device = $this->paired($actor)->where('id', $id);
        if ($values === null) {
            $label = $device->value('label');
            abort_if($label === null, 404);

            return ['subject' => $label, 'rows' => [['label' => 'serverRevokeWarning', 'warning' => true]], 'values' => ['confirm' => 'false']];
        }
        abort_unless($values === ['confirm' => 'true'], 422);
        abort_unless($device->delete(), 404);
        Log::notice('native.device.revoked', ['user_uuid' => $actor->uuid, 'device_id' => $id]);

        return ['saved' => true];
    }

    private function preferences(User $actor, bool $instance, string $id, ?array $values): array
    {
        Gate::forUser($actor)->authorize($instance ? 'notifications.manage' : 'notifications.view');
        abort_unless(preg_match('/^(0|[1-9]\d{0,9})$/D', $id), 422);
        $defaults = $instance ? NotificationConfiguration::DEFAULTS : NotificationConfiguration::PREFERENCE_DEFAULTS;
        unset($defaults['version']);
        if ($values === null) {
            $data = $instance ? $this->notifications->status($actor)['settings'] : $this->notifications->preferences($actor);
            abort_unless((string) $data['version'] === $id, 409);
            $result = [];
            foreach ($defaults as $key => $default) {
                $result[$key] = is_bool($default) ? ($data[$key] ? 'true' : 'false') : $data[$key];
            }

            return ['values' => $result];
        }

        abort_if(array_diff_key($values, $defaults) || array_diff_key($defaults, $values), 422);
        $data = ['version' => (int) $id];
        foreach ($values as $key => $value) {
            if (is_bool($defaults[$key])) {
                abort_unless(in_array($value, ['true', 'false'], true), 422);
                $data[$key] = $value === 'true';
            } else {
                abort_unless(in_array($value, $key === 'locale' ? ['en', 'fr'] : ['info', 'warning', 'critical'], true), 422);
                $data[$key] = $value;
            }
        }
        if ($instance) {
            $this->notifications->saveSettings($actor, $data);
        } else {
            $this->notifications->savePreferences($actor, $data);
        }

        return ['saved' => true];
    }

    private function deliveries(User $actor, int $page): array
    {
        $items = $this->notifications->deliveries($actor, $page);

        return ['rows' => $items->map(fn ($item) => [
            'label' => match ($item->channel) {
                'email' => 'serverEmail', 'push' => 'serverPush', 'webhook' => 'serverWebhook', default => 'serverUnknown',
            },
            'badge' => match ($item->status) {
                'sent' => 'serverSent', 'failed' => 'serverFailed', 'cancelled' => 'serverCancelled', default => 'serverWaiting',
            },
            'at' => $item->created_at->getTimestampMs(), 'warning' => $item->status === 'failed',
        ])->all(), 'hasNext' => $items->hasMorePages()];
    }

    private function feed(User $actor, int $page): array
    {
        $feed = $this->inbox->feed($actor, $page);
        $rows = [['screen' => 'serverDue', 'name' => (string) $feed['actions']['total']], ['screen' => 'serverDeliveries']];
        if ($feed['unreadCount']) {
            $rows[] = ['screen' => 'serverMarkRead', 'id' => $feed['readThrough'], 'name' => (string) $feed['unreadCount'], 'badge' => 'serverUnread'];
        }
        $mayOpen = $actor->can('viewAny', AlertEpisode::class);
        foreach ($feed['items'] as $item) {
            $rows[] = [...($mayOpen ? ['screen' => 'serverAlert', 'id' => $item['id']] : []),
                'name' => $item['name'], 'detail' => $item['sensorName'] ?? '',
                'badge' => $item['event'] === 'recovered' ? 'serverResolved' : 'serverOpen',
                'label' => $item['unread'] ? 'serverUnread' : '', 'warning' => $item['unread'],
                'at' => CarbonImmutable::parse($item['occurredAt'])->getTimestampMs()];
        }

        return ['rows' => $rows, 'hasNext' => $page < $feed['lastPage']];
    }

    private function pending(User $actor, int $page): array
    {
        $feed = app(PlantInboxActions::class)->feed(
            $this->notifications->actor($actor), CarbonImmutable::now('UTC'), $page, false, 'urgency',
        );
        $rows = [];
        foreach ($feed['items'] as $item) {
            $rows[] = ['screen' => 'serverSnooze', 'id' => $item['id'].':'.$item['version'],
                'label' => $item['wateringDue'] ? 'serverWatering' : 'serverLifecycle',
                'name' => $item['name'], 'detail' => $item['lifecycle']['action']['name'] ?? '',
                'at' => isset($item['lifecycle']['dueAt']) ? CarbonImmutable::parse($item['lifecycle']['dueAt'])->getTimestampMs() : null];
        }

        return ['rows' => $rows, 'hasNext' => $page < $feed['lastPage']];
    }

    private function confirmInbox(User $actor, string $screen, string $id, ?array $values): array
    {
        Gate::forUser($actor)->authorize('notifications.view');
        if ($screen === 'serverMarkRead') {
            abort_unless(preg_match('/^\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d\.\d{6}Z$/D', $id)
                && CarbonImmutable::canBeCreatedFromFormat($id, 'Y-m-d\TH:i:s.u\Z'), 422);
        } else {
            [$plant, $version] = array_pad(explode(':', $id, 2), 2, '');
            abort_unless(Str::isUuid($plant) && preg_match('/^[1-9]\d{0,9}$/D', $version), 422);
        }
        if ($values === null) {
            $subject = '';
            $rows = [];
            if ($screen === 'serverSnooze') {
                $subject = app(LocationAccess::class)->run($actor, function () use ($plant, $version, $actor) {
                    $target = Plant::with('strain:id,name')->whereKey($plant)->where('version', $version)->firstOrFail();
                    Gate::forUser($actor)->authorize('view', $target);

                    return $target->displayName();
                });
                $rows[] = ['screen' => 'serverPlant', 'id' => $plant];
            }

            return ['subject' => $subject, 'rows' => $rows, 'values' => ['confirm' => 'false']];
        }
        abort_unless($values === ['confirm' => 'true'], 422);
        if ($screen === 'serverMarkRead') {
            $this->inbox->markRead($actor, $id);
        } else {
            $this->inbox->snooze($actor, $plant, (int) $version);
        }

        return ['saved' => true];
    }
}
