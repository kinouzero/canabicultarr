<?php

namespace App\Services;

use App\Enums\AssetStatus;
use App\Enums\DelegatedPermission;
use App\Exceptions\MeasurementException;
use App\Models\Asset;
use App\Models\HomeAssistantDevice;
use App\Models\HomeAssistantLink;
use App\Models\Plant;
use App\Models\Sensor;
use App\Models\User;
use Illuminate\Support\Collection;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Gate;
use Illuminate\Support\Facades\Log;

class HomeAssistantDevices
{
    public function __construct(private HomeAssistantClient $client, private LocationAccess $access) {}

    public function issues(User $actor, array $assetIds): array
    {
        $this->access->assertGlobal($actor);
        Gate::forUser($actor)->authorize('integrations.manage');
        $devices = HomeAssistantDevice::whereIn('asset_id', $assetIds)
            ->where('instance_key', $this->client->instanceKey())->where('source_key', 'like', 'device:%')
            ->whereIn('asset_id', Asset::where('status', '!=', AssetStatus::Retired)->select('id'))
            ->get()->keyBy('asset_id');
        if ($devices->isEmpty()) {
            return [];
        }

        $ids = $devices->map(fn ($device) => substr($device->source_key, 7));
        $statuses = $this->client->registryStatuses($ids->values()->all());
        $affected = $ids->reject(fn ($id) => $statuses[$id] === 'present');
        $assets = Asset::whereKey($affected->keys())->with(['locations', 'plants' => fn ($q) => $q->addSelect('plants.phase'), 'sensors:id,asset_id,is_enabled'])
            ->withExists(Asset::INTEGRATION_RELATIONS)->get();
        $links = HomeAssistantLink::withTrashed()->whereIn('sensor_id', $assets->flatMap->sensors->pluck('id'))
            ->orderBy('id')->get()->toBase()->keyBy('sensor_id');
        $result = [];
        foreach ($assets as $asset) {
            $status = $statuses[$ids[$asset->id]];
            $deviceLinks = $links->only($asset->sensors->pluck('id')->all());
            $result[] = [
                'assetId' => $asset->id, 'name' => $asset->name, 'status' => $status,
                'channels' => $deviceLinks->count(), 'plants' => $asset->plants->where('phase', '!=', 'archived')->count(),
                'revision' => $status === 'missing' && $this->canRemove($actor, $asset, $deviceLinks)
                    ? $this->revision($asset, $devices[$asset->id], $deviceLinks) : null,
            ];
        }

        return $result;
    }

    private function canRemove(User $actor, Asset $asset, Collection $links): bool
    {
        // A manual channel or a second integration must never be retired as a side effect.
        return $links->isNotEmpty() && $links->count() === $asset->sensors->count()
            && $links->every(fn ($link) => $link->instance_key === $this->client->instanceKey())
            && ! $asset->has_homebridge && ! $asset->has_bluetooth && ! $asset->has_mqtt && ! $asset->has_http
            && Gate::forUser($actor)->allows('update', $asset)
            && $actor->hasOperationalPermission(DelegatedPermission::Sensors)
            && ($asset->plants->isEmpty() || $actor->hasOperationalPermission(DelegatedPermission::Plants));
    }

    private function revision(Asset $asset, HomeAssistantDevice $device, Collection $links): string
    {
        return hash('sha256', json_encode([
            $device->id, $device->source_key, $device->instance_key, $asset->name, $asset->status,
            $asset->power_control, $asset->pump_control, $asset->locations->pluck('id')->sort()->values(),
            $asset->plants->pluck('id')->sort()->values(), $asset->sensors->sortBy('id')->pluck('is_enabled', 'id'),
            $links->map(fn ($link) => [$link->id, $link->entity_id, $link->version, $link->trashed()]),
        ], JSON_THROW_ON_ERROR));
    }

    public function remove(User $actor, Asset $target, string $revision): void
    {
        $this->access->assertGlobal($actor);
        Gate::forUser($actor)->authorize('integrations.manage');
        Gate::forUser($actor)->authorize('update', $target);
        $device = $target->homeAssistantDevices()->where('instance_key', $this->client->instanceKey())
            ->where('source_key', 'like', 'device:%')->firstOrFail();
        $id = substr($device->source_key, 7);
        // Verify absence again before taking any database locks.
        if ($this->client->registryStatuses([$id])[$id] !== 'missing') {
            throw new MeasurementException('measurements.errors.deviceChanged', 409);
        }

        $count = DB::transaction(function () use ($actor, $target, $device, $revision) {
            DB::table('application_setup')->where('id', 1)->lockForUpdate()->firstOrFail();
            $current = User::whereKey($actor->id)->lockForUpdate()->firstOrFail();
            abort_unless($current->is_active && $current->session_version === $actor->session_version, 403);
            Gate::forUser($current)->authorize('integrations.manage');
            $this->access->assertGlobal($current);
            $asset = Asset::whereKey($target->id)->lockForUpdate()->firstOrFail();
            $registered = $asset->homeAssistantDevices()->whereKey($device->id)->lockForUpdate()->firstOrFail();
            $asset->load(['locations', 'plants', 'sensors' => fn ($q) => $q->orderBy('id')->lockForUpdate()])
                ->loadExists(Asset::INTEGRATION_RELATIONS);
            $links = HomeAssistantLink::withTrashed()->whereIn('sensor_id', $asset->sensors->pluck('id'))
                ->orderBy('id')->lockForUpdate()->get()->toBase()->keyBy('sensor_id');
            abort_unless($this->canRemove($current, $asset, $links), 403);
            if ($asset->status === AssetStatus::Retired || $registered->source_key !== $device->source_key
                || ! hash_equals($this->revision($asset, $registered, $links), $revision)) {
                throw new MeasurementException('measurements.errors.deviceChanged', 409);
            }

            foreach (Plant::whereKey($asset->plants->pluck('id'))->where('phase', '!=', 'archived')->orderBy('id')->lockForUpdate()->get() as $plant) {
                app(PlantTracking::class)->update($current, $plant, [
                    'version' => $plant->version,
                    'device_ids' => $plant->devices()->where('assets.id', '!=', $asset->id)->pluck('assets.id')->all(),
                ]);
            }
            app(AssetAdministration::class)->save($current, [
                'locations' => [], 'status' => AssetStatus::Retired, 'pump_control' => null, 'power_control' => null,
            ], $asset);
            HomeAssistantLink::whereKey($links->pluck('id'))->update([
                'is_enabled' => false, 'version' => DB::raw('version + 1'), 'deleted_at' => now(),
            ]);
            Sensor::whereKey($links->keys())->update(['is_enabled' => false]);

            return $links->count();
        }, 3);
        Log::notice('ha.device_removed', ['actor_uuid' => $actor->uuid, 'asset_uuid' => $target->id, 'channels' => $count]);
    }
}
