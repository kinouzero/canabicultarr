<?php

namespace App\Services;

use App\Enums\DelegatedPermission;
use App\Exceptions\AssetException;
use App\Models\Asset;
use App\Models\DeviceCommand;
use App\Models\Plant;
use App\Models\PumpActivation;
use App\Models\Sensor;
use App\Models\User;
use Illuminate\Auth\AuthenticationException;
use Illuminate\Database\QueryException;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Gate;
use Illuminate\Support\Facades\Log;
use Illuminate\Validation\ValidationException;

class HardwareDeletion
{
    private const INTEGRATIONS = ['home_assistant_devices', 'homebridge_devices', 'bluetooth_devices'];

    private const SOURCES = ['home_assistant_links', 'homebridge_links', 'bluetooth_links', 'http_measurement_sources', 'mqtt_measurement_sources'];

    public function delete(User $actor, Asset|Sensor $target): void
    {
        if ($target instanceof Sensor) {
            $this->remove($actor, [$target->asset_id], $target);
        } else {
            $this->deleteAssets($actor, [$target->id]);
        }
    }

    public function deleteAssets(User $actor, array $ids): void
    {
        $this->remove($actor, $ids, null);
    }

    private function remove(User $actor, array $assetIds, ?Sensor $sensor): void
    {
        try {
            $counts = DB::transaction(function () use ($actor, $assetIds, $sensor) {
                $user = User::whereKey($actor->id)->lockForUpdate()->firstOrFail();
                if (! $user->is_active || $user->session_version !== $actor->session_version) {
                    throw new AuthenticationException;
                }

                return $this->removeLocked($user, $assetIds, $sensor);
            }, 3);
        } catch (QueryException $error) {
            if (in_array($error->getCode(), ['23503', '23000'], true)) {
                throw new AssetException('assets.errors.protected');
            }
            throw $error;
        }
        app(LocationAccess::class)->clear();
        foreach ($counts as $id => $count) {
            Log::notice($sensor ? 'sensor.deleted' : 'asset.deleted', [
                'actor_uuid' => $actor->uuid, 'target_uuid' => $sensor?->id ?? $id, 'channels' => $count,
            ]);
        }
    }

    private function removeLocked(User $user, array $assetIds, ?Sensor $sensor): array
    {
        $whole = $sensor === null;
        $assets = Asset::orderBy('id')->lockForUpdate()->findOrFail($assetIds);
        $channels = Sensor::whereIn('asset_id', $assetIds)->when($sensor, fn ($query) => $query->whereKey($sensor->id))
            ->orderBy('id')->lockForUpdate()->get();
        $gate = Gate::forUser($user);
        if ($whole) {
            foreach ($assets as $asset) {
                $gate->authorize('delete', $asset);
            }
        } else {
            $gate->authorize('delete', $channels->firstOrFail());
        }

        $ids = $channels->modelKeys();
        $this->checkReferences($assetIds, $channels->pluck('asset_id', 'id')->all(), $whole);
        if (! $user->hasOperationalPermission(DelegatedPermission::HomeAssistant)) {
            foreach (self::SOURCES as $table) {
                abort_if(DB::table($table)->whereIn('sensor_id', $ids)->exists(), 403);
            }
            if ($whole) {
                abort_if($assets->contains(fn ($asset) => $asset->pump_control || $asset->power_control), 403);
                foreach (self::INTEGRATIONS as $table) {
                    abort_if(DB::table($table)->whereIn('asset_id', $assetIds)->exists(), 403);
                }
            }
        }

        $this->updatePlants($user, $assetIds, $ids, $whole);
        DB::table('measurements')->whereIn('sensor_id', $ids)->delete();
        foreach (self::SOURCES as $table) {
            DB::table($table)->whereIn('sensor_id', $ids)->delete();
        }
        Sensor::whereKey($ids)->delete();
        if ($whole) {
            foreach ([...self::INTEGRATIONS, 'plant_device', 'asset_assignments', 'asset_contexts', 'pump_activations', 'device_commands'] as $table) {
                DB::table($table)->whereIn('asset_id', $assetIds)->delete();
            }
            Asset::whereKey($assetIds)->delete();
        }

        return array_replace(array_fill_keys($assetIds, 0), $channels->countBy('asset_id')->all());
    }

    private function checkReferences(array $assetIds, array $owners, bool $whole): void
    {
        $ids = array_keys($owners);
        foreach (['documents', 'event_entries'] as $table) {
            $link = DB::table($table)->whereIn('sensor_id', $ids)
                ->when($whole, fn ($query) => $query->orWhereIn('asset_id', $assetIds))->first(['asset_id', 'sensor_id']);
            if ($link) {
                $this->blocked($assetIds, $owners[$link->sensor_id] ?? $link->asset_id, 'assets.errors.protected');
            }
        }
        $sensor = DB::table('alert_rules')->whereIn('sensor_id', $ids)->value('sensor_id');
        if ($sensor) {
            $this->blocked($assetIds, $owners[$sensor], 'assets.errors.alertRule');
        }
        foreach ([DeviceCommand::class, PumpActivation::class] as $model) {
            $busy = $model::whereIn('asset_id', $assetIds)->where('status', 'pending')->where('created_at', '>', now()->subMinutes(2))->value('asset_id');
            if ($busy) {
                $this->blocked($assetIds, $busy, 'assets.power.busy');
            }
        }
        $running = PumpActivation::whereIn('asset_id', $assetIds)->whereNull('stopped_at')->where('control->mode', '!=', 'auto')->value('asset_id');
        if ($running) {
            $this->blocked($assetIds, $running, 'assets.pump.running');
        }
    }

    private function blocked(array $assetIds, string $blockedId, string $reason): never
    {
        if (count($assetIds) === 1) {
            throw new AssetException($reason);
        }

        $index = array_search($blockedId, $assetIds, true);
        throw ValidationException::withMessages(["confirm_ids.$index" => [$reason]]);
    }

    private function updatePlants(User $user, array $assetIds, array $ids, bool $whole): void
    {
        Plant::whereIn('id', DB::table('plant_device')->select('plant_id')->whereIn('asset_id', $assetIds))
            ->lockForUpdate()->eachById(function (Plant $plant) use ($user, $ids, $whole) {
                if ($plant->summary_sensor_ids !== null) {
                    $plant->summary_sensor_ids = array_values(array_diff($plant->summary_sensor_ids, $ids));
                }
                if ($whole || $plant->isDirty('summary_sensor_ids')) {
                    abort_unless($user->hasOperationalPermission(DelegatedPermission::Plants), 403);
                    $fields = $whole ? ['devices'] : [];
                    if ($plant->isDirty('summary_sensor_ids')) {
                        $fields[] = 'summary_sensor_ids';
                    }
                    $plant->version++;
                    $plant->save();
                    app(PlantChanges::class)->recordEvent($plant, 'updated', $plant->phase, now()->toImmutable(), $user, ['fields' => $fields]);
                }
            }, 100);
    }
}
