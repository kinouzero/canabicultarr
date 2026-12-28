<?php

namespace App\Services\Native;

use App\Enums\AssetStatus;
use App\Models\BluetoothDevice;
use App\Models\BluetoothLink;
use App\Models\HomeAssistantLink;
use App\Models\HomebridgeLink;
use App\Models\HttpMeasurementSource;
use App\Models\MqttMeasurementSource;
use App\Models\Sensor;
use App\Models\User;
use App\Services\BluetoothDevices;
use App\Services\HomeAssistantClient;
use App\Services\HomebridgeClient;
use App\Services\HttpSourceAdministration;
use App\Services\IntegrationChannelFilters;
use App\Services\LocationAccess;
use App\Services\MqttConfiguration;
use App\Services\MqttSourceAdministration;
use App\Services\PlantChanges;
use App\Services\RemoteSensorImport;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Gate;
use Illuminate\Support\Str;

final class ServerIntegrations
{
    public const SCREENS = ['serverIntegrations', 'serverBluetooth', 'serverBluetoothDevice', 'serverEditSource'];

    public const PROVIDERS = [
        'home_assistant' => [HomeAssistantLink::class, 'Home Assistant'],
        'homebridge' => [HomebridgeLink::class, 'Homebridge'],
        'http' => [HttpMeasurementSource::class, 'HTTP'],
        'mqtt' => [MqttMeasurementSource::class, 'MQTT'],
    ];

    public function __construct(private LocationAccess $access) {}

    public static function links(User $actor): array
    {
        return $actor->can('integrations.manage') ? [['screen' => 'serverIntegrations']] : [];
    }

    public function handle(User $actor, string $screen, string $id, int $page, string $search, ?array $values): array
    {
        Gate::forUser($actor)->authorize('integrations.manage');
        abort_unless(in_array($screen, self::SCREENS, true), 404);
        abort_if($page < 1 || $page > 10000 || mb_strlen($search) > 120, 422);
        abort_if($screen !== 'serverBluetooth' && ($page !== 1 || $search !== ''), 422);
        abort_if($screen !== 'serverEditSource' && $values !== null, 422);
        if ($screen === 'serverIntegrations') {
            abort_if($id !== '', 422);

            return $this->menu($actor);
        }
        if ($screen === 'serverEditSource') {
            if ($values === null) {
                return $this->access->run($actor, fn () => $this->source($actor, $id, null));
            }
            abort_unless(count($values) === 2 && ($values['confirm'] ?? null) === 'true'
                && in_array($values['is_enabled'] ?? null, ['true', 'false'], true), 422);

            return DB::transaction(function () use ($actor, $id, $values) {
                $user = app(PlantChanges::class)->lockActor($actor);
                $this->access->clear();
                Gate::forUser($user)->authorize('integrations.manage');

                return $this->access->run($user, fn () => $this->source($user, $id, $values['is_enabled'] === 'true'));
            });
        }
        $this->access->assertGlobal($actor);

        return $this->access->run($actor, fn () => $screen === 'serverBluetooth'
            ? $this->bluetooth($actor, $id, $page, trim($search))
            : $this->bluetoothDevice($id));
    }

    private function menu(User $actor): array
    {
        $rows = [];
        foreach (self::PROVIDERS as $kind => [, $name]) {
            $configured = match ($kind) {
                'home_assistant' => app(HomeAssistantClient::class)->configured(),
                'homebridge' => app(HomebridgeClient::class)->configured(),
                'mqtt' => app(MqttConfiguration::class)->ready(),
                default => null,
            };
            $rows[] = ['screen' => 'serverSources', 'id' => $kind, 'name' => $name,
                ...($configured === null ? [] : ['badge' => $configured ? 'serverSet' : 'serverUnset'])];
        }
        if (! $this->access->restricted($actor)) {
            $rows[] = ['screen' => 'serverBluetooth', 'badge' => config('bluetooth.enabled') ? 'enabled' : 'disabled'];
        }
        if ($actor->can('instance-settings.manage') && ! $this->access->restricted($actor)) {
            $rows[] = ['screen' => 'serverConnections'];
        }
        $rows[] = ['screen' => 'serverDiagnostics'];
        $rows[] = ['label' => 'serverIntegrationWebHint'];

        return ['rows' => $rows];
    }

    private function bluetooth(User $actor, string $id, int $page, string $search): array
    {
        abort_if($id !== '', 422);
        $devices = BluetoothDevice::where('is_enabled', true)->with('asset:id,name')
            ->when($search !== '', fn ($query) => $query->whereHas('links', fn ($links) => IntegrationChannelFilters::apply($links, ['search' => $search], 'entity_id')))
            ->orderBy('id')->simplePaginate(20, ['id', 'asset_id'], 'page', $page);
        $rows = [];
        if ($page === 1 && $search === '') {
            $rows = app(ServerBluetoothActions::class)->menu($actor);
        }
        foreach ($devices as $device) {
            $rows[] = ['screen' => 'serverBluetoothDevice', 'id' => $device->id, 'name' => $device->asset->name];
        }

        return ['rows' => $rows, 'hasNext' => $devices->hasMorePages(), 'searchable' => true];
    }

    private function bluetoothDevice(string $id): array
    {
        abort_unless(Str::isUuid($id), 422);
        $device = BluetoothDevice::where('is_enabled', true)->with('asset:id,name')->findOrFail($id, ['id', 'asset_id', 'version']);
        $rows = [['screen' => 'serverDevice', 'id' => $device->asset_id, 'name' => $device->asset->name]];
        $versioned = $device->id.':'.$device->version;
        if (config('bluetooth.enabled')) {
            $rows[] = ['screen' => 'serverReadBluetooth', 'id' => $versioned.':'.Str::uuid()];
        }
        $rows[] = ['screen' => 'serverUnpairBluetooth', 'id' => $versioned, 'warning' => true];
        $links = $device->links()->with('sensor')->orderBy('entity_id')->get();
        foreach ($links as $link) {
            $rows[] = ['screen' => 'serverChannel', 'id' => $link->sensor_id, 'name' => $link->sensor->name,
                'badge' => $link->is_enabled && $link->sensor->is_enabled ? 'enabled' : 'disabled',
                ...($link->last_success_at ? ['at' => $link->last_success_at->getTimestampMs()] : [])];
            $rows[] = ['screen' => 'serverEditSource', 'id' => 'bluetooth:'.$link->id.':'.$link->version, 'name' => $link->sensor->name];
        }

        return ['subject' => $device->asset->name, 'rows' => $rows];
    }

    public function channelLinks(User $actor, Sensor $sensor): array
    {
        if (! $actor->can('integrations.manage')) {
            return [];
        }
        foreach (self::PROVIDERS as $kind => [$model, $name]) {
            if ($id = $model::where('sensor_id', $sensor->id)->value('id')) {
                return [['screen' => 'serverSource', 'id' => $kind.':'.$id, 'name' => $name]];
            }
        }
        $bluetooth = BluetoothLink::where('sensor_id', $sensor->id)->first(['bluetooth_device_id']);
        if ($bluetooth) {
            // An unpaired sensor is still reserved for the same Bluetooth device.
            if ($this->access->restricted($actor) || ! $bluetooth->bluetoothDevice()->where('is_enabled', true)->exists()) {
                return [];
            }

            return [['screen' => 'serverBluetoothDevice', 'id' => $bluetooth->bluetooth_device_id]];
        }

        if ($sensor->is_enabled && $sensor->device->status !== AssetStatus::Retired) {
            return [
                ['screen' => 'serverLinkMqtt', 'id' => $sensor->id],
                ['screen' => 'serverLinkHttp', 'id' => $sensor->id],
            ];
        }

        return [];
    }

    private function source(User $actor, string $id, ?bool $enable): array
    {
        $parts = explode(':', $id);
        abort_unless(count($parts) === 3 && Str::isUuid($parts[1]) && preg_match('/^[1-9][0-9]{0,9}$/D', $parts[2])
            && (int) $parts[2] <= 2147483647, 422);
        [$kind, $uuid, $version] = $parts;
        if ($kind === 'bluetooth') {
            $this->access->assertGlobal($actor);
            $source = BluetoothLink::findOrFail($uuid);
            BluetoothDevice::where('is_enabled', true)->when($enable !== null, fn ($query) => $query->lockForUpdate())
                ->findOrFail($source->bluetooth_device_id);
            $provider = 'Bluetooth';
        } else {
            abort_unless(isset(self::PROVIDERS[$kind]), 422);
            [$class, $provider] = self::PROVIDERS[$kind];
            $source = $class::findOrFail($uuid);
        }
        Gate::forUser($actor)->authorize('view', $source->sensor);
        abort_unless((string) $source->version === $version, 409);
        if ($enable === null) {
            return ['subject' => $provider.' · '.$source->sensor->name, 'rows' => [
                ['label' => 'serverDevice', 'name' => $source->sensor->device->name],
                ['label' => 'serverSourceHint'],
            ], 'values' => ['is_enabled' => $source->is_enabled ? 'true' : 'false', 'confirm' => 'false']];
        }
        $data = ['version' => (int) $version, 'is_enabled' => $enable];
        match ($kind) {
            'bluetooth' => app(BluetoothDevices::class)->toggle($actor, $source, $data),
            'http' => app(HttpSourceAdministration::class)->apply($actor, $data, $source, 'toggle'),
            'mqtt' => app(MqttSourceAdministration::class)->save($actor, $data, $source),
            'homebridge' => (new RemoteSensorImport(app(HomebridgeClient::class)))->toggle($actor, $source, $data),
            'home_assistant' => (new RemoteSensorImport(app(HomeAssistantClient::class)))->toggle($actor, $source, $data),
        };

        return ['saved' => true];
    }
}
