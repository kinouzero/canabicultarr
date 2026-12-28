<?php

namespace App\Services\Native;

use App\Exceptions\InstanceSettingsException;
use App\Models\User;
use App\Services\ConnectionCheck;
use App\Services\ConnectionConfiguration;
use App\Services\HomeAssistantClient;
use App\Services\HomebridgeClient;
use App\Services\MqttConfiguration;
use App\Services\NotificationAdministration;
use App\Services\NotificationConfiguration;
use App\Services\OidcClient;
use App\Services\RemoteSyncSchedule;
use Illuminate\Support\Facades\Cache;
use Illuminate\Support\Facades\Validator;

final class ServerConnectionPanels
{
    private const CONNECTIONS = [
        'authentication' => 'serverAuthentication', 'oidc' => 'serverOidc', 'mail' => 'serverMail',
        'storage' => 'serverS3', 'home_assistant' => 'serverHomeAssistant', 'homebridge' => 'serverHomebridge',
        'mqtt' => 'serverMqtt', 'webhook' => 'serverWebhook', 'push' => 'serverWebPush',
    ];

    // These checks only read the saved configuration. Mail, push and webhooks make real deliveries.
    private const CHECKS = ['storage', 'oidc', 'home_assistant', 'homebridge', 'mqtt'];

    private const COLLECTION = [
        'syncEnabled' => 'SYNC_ENABLED',
        'intervalSeconds' => 'SYNC_INTERVAL_SECONDS',
        'eventsEnabled' => 'EVENTS_ENABLED',
    ];

    public function __construct(private ConnectionConfiguration $settings) {}

    public function overview(): array
    {
        $notifications = app(NotificationConfiguration::class);
        $ready = [
            'authentication' => (bool) config('auth.local_enabled'),
            'oidc' => app(OidcClient::class)->enabled(),
            'mail' => $notifications->ready('email'),
            'home_assistant' => app(HomeAssistantClient::class)->configured(),
            'homebridge' => app(HomebridgeClient::class)->configured(),
            'mqtt' => app(MqttConfiguration::class)->ready(),
            'webhook' => $notifications->ready('webhook'),
            'push' => $notifications->ready('push'),
        ];
        $rows = [];
        foreach (self::CONNECTIONS as $group => $label) {
            $row = ['screen' => 'serverConnection', 'id' => $group, 'label' => $label];
            if ($group === 'storage') {
                $row['detail'] = config('documents.disk') === 'documents_s3' ? 'S3' : 'local';
            } else {
                $row['badge'] = $ready[$group] ? 'serverSet' : 'serverUnset';
            }
            $rows[] = $row;
        }

        return ['rows' => $rows];
    }

    public function group(User $actor, string $group): array
    {
        abort_unless(isset(self::CONNECTIONS[$group]), 404);
        $config = $this->settings->payload($group);
        $id = $group.':'.$config['version'];
        $rows = [];
        if (in_array($group, self::CHECKS, true)) {
            $rows[] = ['screen' => 'serverCheckConnection', 'id' => $id];
            if ($last = Cache::get($this->receipt($actor, $id))) {
                $rows[] = ['label' => 'serverCheckLast', 'at' => $last['at'],
                    'badge' => $last['ok'] ? 'serverCheckPassed' : 'serverFailed', 'warning' => ! $last['ok']];
            }
        } elseif (in_array($group, ['mail', 'push', 'webhook'], true)) {
            $rows[] = ['label' => 'serverCheckWeb'];
            if ($actor->can('notifications.view') && $actor->can('notifications.manage')) {
                $version = app(NotificationAdministration::class)->status($actor)['settings']['version'];
                $rows[] = ['screen' => 'serverNotifications', 'id' => (string) $version];
            }
        }
        if ($group === 'mqtt' && $this->mqttEnabledField($config) !== null) {
            $rows[] = ['screen' => 'serverMqttSettings', 'id' => $id];
        }
        if ($this->editable($group, $config['fields'])) {
            $rows[] = ['screen' => 'serverCollectionSettings', 'id' => $id];
        }
        if (isset(ServerIntegrations::PROVIDERS[$group]) && $actor->can('integrations.manage')) {
            $rows[] = ['screen' => 'serverSources', 'id' => $group];
        }
        $rows[] = ['label' => collect($config['fields'])->contains('locked', false) ? 'serverConnectionBrowserHint' : 'serverEnvManaged'];
        foreach ($config['fields'] as $field) {
            if ($field['type'] === 'interval') {
                $rows[] = ['label' => 'serverCollectionInterval', 'detail' => (string) (int) $field['value'],
                    'badge' => $field['locked'] ? 'serverLocked' : 'serverEditable'];

                continue;
            }
            // Even non-secret fields (URLs, usernames, paths) may contain private information.
            $badge = $field['type'] === 'boolean'
                ? (filter_var($field['value'], FILTER_VALIDATE_BOOLEAN) ? 'serverEnabled' : 'serverDisabled')
                : ($field['hasValue'] ? 'serverSet' : 'serverUnset');
            $rows[] = ['name' => $field['name'], 'badge' => $badge, ...($field['locked'] ? ['label' => 'serverLocked'] : [])];
        }

        return ['rows' => $rows];
    }

    public function edit(User $actor, string $screen, string $id, ?array $values): array
    {
        abort_unless(preg_match('/^([a-z_]+):([1-9][0-9]{0,9})$/D', $id, $match), 422);
        [, $group, $version] = $match;
        $check = $screen === 'serverCheckConnection';
        $groups = match ($screen) {
            'serverMqttSettings' => ['mqtt'],
            'serverCheckConnection' => self::CHECKS,
            default => ['home_assistant', 'homebridge'],
        };
        abort_unless(in_array($group, $groups, true), 404);
        $config = $this->settings->payload($group);
        abort_unless((string) $config['version'] === $version, 409);
        if ($check) {
            return $this->check($actor, $group, $id, $values);
        }

        if ($screen === 'serverMqttSettings') {
            $enabled = $this->mqttEnabledField($config);
            abort_if($enabled === null, 403);
            if ($values === null) {
                return ['rows' => [['label' => 'serverMqttHint']], 'values' => ['enabled' => $enabled ? 'true' : 'false', 'confirm' => 'false']];
            }
            abort_unless(count($values) === 2 && ($values['confirm'] ?? null) === 'true'
                && in_array($values['enabled'] ?? null, ['true', 'false'], true), 422);
            $next = $values['enabled'] === 'true';
            if ($next !== $enabled) {
                $this->settings->save($actor, 'mqtt', ['version' => $config['version'], 'values' => ['MQTT_ENABLED' => $next]]);
            }

            return ['saved' => true];
        }

        $editable = $this->editable($group, $config['fields']);
        abort_unless($editable, 403);
        if ($values === null) {
            return ['rows' => [['label' => self::CONNECTIONS[$group]], ['label' => 'serverCollectionHint']],
                'values' => array_column($editable, 'current', 'key')];
        }

        abort_if(array_diff_key($values, $editable) || array_diff_key($editable, $values), 422);
        $changes = [];
        foreach ($editable as $key => $field) {
            $value = $values[$key];
            if ($key === 'intervalSeconds') {
                Validator::make(['interval' => $value], ['interval' => ['bail', 'required', 'string', 'regex:/^[1-9][0-9]{1,4}$/D',
                    'integer', 'min:'.RemoteSyncSchedule::MIN_INTERVAL,
                    'max:'.RemoteSyncSchedule::MAX_INTERVAL, 'multiple_of:'.RemoteSyncSchedule::MIN_INTERVAL]])->validate();
            } else {
                abort_unless(in_array($value, ['true', 'false'], true), 422);
            }
            if ($field['current'] !== $value) {
                $changes[$field['name']] = $key === 'intervalSeconds' ? (int) $value : $value === 'true';
            }
        }
        if ($changes) {
            $this->settings->save($actor, $group, ['version' => $config['version'], 'values' => $changes]);
        }

        return ['saved' => true];
    }

    private function mqttEnabledField(array $config): ?bool
    {
        $field = collect($config['fields'])->firstWhere('name', 'MQTT_ENABLED');

        return ! $field || $field['locked'] ? null : filter_var($field['value'], FILTER_VALIDATE_BOOLEAN);
    }

    private function editable(string $group, array $fields): array
    {
        if (! in_array($group, ['home_assistant', 'homebridge'], true)) {
            return [];
        }
        $fields = array_column($fields, null, 'name');
        $editable = [];
        foreach (self::COLLECTION as $key => $suffix) {
            $name = strtoupper($group).'_'.$suffix;
            $field = $fields[$name] ?? null;
            if (! $field || $field['locked']) {
                continue;
            }
            $current = $key === 'intervalSeconds' ? (string) (int) $field['value']
                : (filter_var($field['value'], FILTER_VALIDATE_BOOLEAN) ? 'true' : 'false');
            $editable[$key] = compact('key', 'name', 'current');
        }

        return $editable;
    }

    private function receipt(User $actor, string $id): string
    {
        return 'native:connection-check:'.$actor->id.':'.$actor->session_version.':'.$id;
    }

    private function check(User $actor, string $group, string $id, ?array $values): array
    {
        if ($values === null) {
            return ['rows' => [['label' => self::CONNECTIONS[$group]],
                ['label' => $group === 'oidc' ? 'serverCheckOidcHint' : 'serverCheckHint']], 'values' => ['confirm' => 'false']];
        }
        abort_unless($values === ['confirm' => 'true'], 422);
        // Only a short-lived outcome for this administrator and configuration, never response content.
        $ok = false;
        try {
            app(ConnectionCheck::class)->run($group, $actor, '', 'en');
            $ok = true;
        } catch (InstanceSettingsException) {
            abort(503);
        } finally {
            Cache::put($this->receipt($actor, $id), ['ok' => $ok, 'at' => now()->getTimestampMs()], 600);
        }

        return ['saved' => true];
    }
}
