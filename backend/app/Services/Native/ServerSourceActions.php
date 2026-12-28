<?php

namespace App\Services\Native;

use App\Http\Requests\MqttSourceRequest;
use App\Models\Sensor;
use App\Models\User;
use App\Services\HomeAssistantClient;
use App\Services\HomebridgeClient;
use App\Services\HttpSourceAdministration;
use App\Services\LocationAccess;
use App\Services\MqttSourceAdministration;
use App\Services\RemoteSensorClient;
use App\Services\RemoteSensorCollection;
use App\Services\RemoteSensorImport;
use Illuminate\Support\Facades\Cache;
use Illuminate\Support\Facades\Gate;
use Illuminate\Support\Facades\Validator;
use Illuminate\Support\Str;

final class ServerSourceActions
{
    public const SCREENS = ['serverDiscoverRemote', 'serverImportRemote', 'serverCollectSource',
        'serverRemoveSource', 'serverRevokeHttp', 'serverLinkMqtt', 'serverLinkHttp'];

    public static function links(User $actor): array
    {
        return [];
    }

    public function handle(User $actor, string $screen, string $id, int $page, string $search, ?array $values): array
    {
        Gate::forUser($actor)->authorize('integrations.manage');
        abort_if($values !== null && $screen !== 'serverLinkMqtt' && $values !== ['confirm' => 'true'], 422);
        if ($screen === 'serverDiscoverRemote') {
            app(LocationAccess::class)->assertGlobal($actor);
            abort_if($values !== null || mb_strlen($search) > 120, 422);

            return $this->discover($actor, $id, $page, trim($search));
        }
        abort_if($page !== 1 || $search !== '', 422);
        if ($screen === 'serverImportRemote') {
            app(LocationAccess::class)->assertGlobal($actor);

            return $this->import($actor, $id, $values);
        }
        if ($screen === 'serverLinkHttp') {
            abort_if($values !== null || ! Str::isUuid($id), 422);
            $sensor = Sensor::findOrFail($id);
            Gate::forUser($actor)->authorize('view', $sensor);

            return ['subject' => $sensor->name, 'rows' => [
                ['label' => 'serverDevice', 'name' => $sensor->device->name],
                ['label' => 'serverLinkHttpHint'],
            ]];
        }
        if ($screen === 'serverLinkMqtt') {
            return $this->linkMqtt($actor, $id, $values);
        }

        return $this->source($actor, $screen, $id, $values);
    }

    private function provider(string $kind): RemoteSensorClient
    {
        return match ($kind) {
            'home_assistant' => app(HomeAssistantClient::class),
            'homebridge' => app(HomebridgeClient::class),
            default => abort(422),
        };
    }

    private function key(User $actor, string $id): string
    {
        return 'native:import:'.$actor->id.':'.$actor->session_version.':'.request()->attributes->get('native_device_id').':'.$id;
    }

    private function discover(User $actor, string $kind, int $page, string $search): array
    {
        $client = $this->provider($kind);
        $devices = (new RemoteSensorImport($client))->discover(compact('page', 'search') + ['include_channels' => true]);
        $rows = [];
        foreach ($devices as $device) {
            $row = ['name' => $device['name'], 'label' => 'serverRemoteChannels',
                'detail' => $device['importedCount'].' / '.$device['entityCount']];
            if ($device['imported']) {
                $row['badge'] = 'serverAlreadyLinked';
            } elseif ($device['entityCount'] > 1000) {
                $row['badge'] = 'serverTooManyChannels';
                $row['warning'] = true;
            } else {
                // Keep provider identifiers server-side. The short-lived choice is bound to this paired device.
                $id = $kind.':'.Str::uuid();
                Cache::put($this->key($actor, $id), ['instance' => $client->instanceKey(), 'device' => $device], 300);
                $row += ['screen' => 'serverImportRemote', 'id' => $id];
            }
            $rows[] = $row;
        }

        return ['subject' => ServerIntegrations::PROVIDERS[$kind][1], 'rows' => $rows, 'hasNext' => $devices->hasMorePages(), 'searchable' => true];
    }

    private function import(User $actor, string $id, ?array $values): array
    {
        [$kind, $token] = array_pad(explode(':', $id, 2), 2, null);
        abort_unless(Str::isUuid($token), 422);
        $client = $this->provider($kind);
        $choice = Cache::get($this->key($actor, $id));
        abort_unless($choice && $choice['instance'] === $client->instanceKey(), 409);
        $device = $choice['device'];
        if ($values === null) {
            $rows = [['label' => 'serverImportHint'],
                ['label' => 'serverRemoteChannels', 'detail' => $device['importedCount'].' / '.$device['entityCount']]];
            foreach (array_slice($device['entities'], 0, 47) as $entity) {
                $rows[] = ['name' => $entity['name'], 'detail' => $entity['unit'] ?? '',
                    'badge' => $entity['imported'] ? 'serverAlreadyLinked' : 'serverToImport'];
            }
            if ($device['entityCount'] > 47) {
                $rows[] = ['label' => 'serverMoreChannels', 'detail' => (string) ($device['entityCount'] - 47)];
            }

            return ['subject' => $device['name'], 'rows' => $rows, 'values' => ['confirm' => 'false']];
        }

        // Import only channels in the preview. The shared web importer checks the live membership again.
        $data = Validator::make(['device_ids' => [$device['id']], 'entity_ids' => array_column($device['entities'], 'id')],
            RemoteSensorImport::selectionRules())->validate();
        (new RemoteSensorImport($client))->importDevices($actor, $data['device_ids'], $data['entity_ids']);
        Cache::forget($this->key($actor, $id));

        return ['saved' => true];
    }

    private function linkMqtt(User $actor, string $id, ?array $values): array
    {
        abort_unless(Str::isUuid($id), 422);
        $sensor = Sensor::findOrFail($id);
        Gate::forUser($actor)->authorize('view', $sensor);
        if ($values === null) {
            return ['subject' => $sensor->name, 'rows' => [['label' => 'serverDevice', 'name' => $sensor->device->name],
                ['label' => 'serverTopicHint']], 'values' => ['topic' => '', 'confirm' => 'false']];
        }
        abort_unless(count($values) === 2 && ($values['confirm'] ?? null) === 'true', 422);
        $data = Validator::make(['sensor_id' => $id, 'topic' => $values['topic'] ?? null], MqttSourceRequest::creationRules())->validate();
        app(MqttSourceAdministration::class)->save($actor, $data);

        return ['saved' => true];
    }

    private function source(User $actor, string $screen, string $id, ?array $values): array
    {
        [$kind, $uuid, $version] = array_pad(explode(':', $id, 3), 3, '');
        abort_unless(isset(ServerIntegrations::PROVIDERS[$kind]) && Str::isUuid($uuid)
            && preg_match('/^[1-9][0-9]{0,9}$/D', $version), 422);
        abort_if($screen === 'serverRevokeHttp' && $kind !== 'http', 422);
        abort_if($screen === 'serverCollectSource' && ! in_array($kind, ['home_assistant', 'homebridge'], true), 422);
        [$model, $provider] = ServerIntegrations::PROVIDERS[$kind];
        $source = $model::with('sensor.device')->findOrFail($uuid);
        Gate::forUser($actor)->authorize('view', $source->sensor);
        abort_unless((string) $source->version === $version, 409);
        if ($values === null) {
            return ['subject' => $provider.' · '.$source->sensor->name, 'rows' => [
                ['label' => 'serverDevice', 'name' => $source->sensor->device->name],
                ['label' => $screen.'Hint', 'warning' => $screen !== 'serverCollectSource'],
            ], 'values' => ['confirm' => 'false']];
        }
        $data = ['version' => (int) $version];
        if ($screen === 'serverCollectSource') {
            $client = $this->provider($kind);
            abort_unless($source->instance_key === $client->instanceKey(), 409);
            $result = app(RemoteSensorCollection::class)->enqueue($client, $source, $actor);
            abort_unless($result['outcome'] === 'queued', 409);
        } elseif ($kind === 'http') {
            app(HttpSourceAdministration::class)->apply($actor, $data, $source, $screen === 'serverRevokeHttp' ? 'revoke' : 'remove');
        } elseif ($kind === 'mqtt') {
            app(MqttSourceAdministration::class)->save($actor, $data, $source, true);
        } else {
            (new RemoteSensorImport($this->provider($kind)))->remove($actor, $source, (int) $version);
        }

        return ['saved' => true];
    }
}
