<?php

namespace App\Services\Native;

use App\Enums\AssetStatus;
use App\Models\Asset;
use App\Models\Plant;
use App\Models\Sensor;
use App\Models\User;
use App\Services\AssetContexts;
use App\Services\LocationAccess;
use App\Services\PlantChanges;
use App\Services\PlantTracking;
use App\Services\SensorAdministration;
use Illuminate\Support\Collection;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Str;

final class ServerPlantDevices
{
    private const ACTIONS = ['serverAttachPlantDevice', 'serverDetachPlantDevice'];

    public const SCREENS = ['serverPlantDevices', 'serverChoosePlantDevice', 'serverDevicePlants', ...self::ACTIONS];

    private const LIMIT = 100;

    public function __construct(private LocationAccess $access, private ServerPlants $plants, private PlantChanges $changes, private PlantTracking $tracking) {}

    public static function links(User $actor): array
    {
        return [];
    }

    public function handle(User $actor, string $screen, string $id, int $page, string $search, ?array $values): array
    {
        abort_unless(in_array($screen, self::SCREENS, true), 404);
        abort_unless($actor->can('viewAny', Plant::class) && $actor->can('viewAny', Asset::class), 403);
        if (! in_array($screen, self::ACTIONS, true)) {
            abort_if(! Str::isUuid($id) || $values !== null || $page < 1 || $page > 10000 || mb_strlen($search) > 120, 422);

            return $this->access->run($actor, fn () => $screen === 'serverDevicePlants'
                ? $this->devicePlants($actor, $id, $page, $search)
                : $this->devices($actor, $id, $page, $search, $screen === 'serverChoosePlantDevice'));
        }

        $parts = explode(':', $id);
        abort_unless(count($parts) === 3 && Str::isUuid($parts[0]) && preg_match('/^[1-9][0-9]{0,9}$/D', $parts[1])
            && Str::isUuid($parts[2]) && $page === 1 && $search === '', 422);
        if ($values === null) {
            return $this->access->run($actor, fn () => $this->change($actor, $screen, $parts, false));
        }
        abort_unless($values === ['confirm' => 'true'], 422);

        return DB::transaction(function () use ($actor, $screen, $parts) {
            $current = $this->changes->lockActor($actor);
            $this->access->clear();

            return $this->access->run($current, fn () => $this->change($current, $screen, $parts, true));
        });
    }

    private function devicePlants(User $actor, string $id, int $page, string $search): array
    {
        $device = Asset::findOrFail($id);
        abort_unless($actor->can('view', $device), 403);

        return $this->plants->plantRows($actor, Plant::whereAttachedTo($device, 'devices'),
            ['page' => $page, 'search' => trim($search)], $device->name);
    }

    /** PlantTracking expects the complete replacement list. Never edit a partially visible set. */
    public function assignments(User $actor, Plant $plant): ?Collection
    {
        $devices = $plant->devices()->limit(self::LIMIT + 1)->get(['assets.id', 'assets.status']);
        if ($devices->count() > self::LIMIT || $devices->count() !== DB::table('plant_device')->where('plant_id', $plant->id)->count()) {
            return null;
        }

        // Warm the scope for PlantTracking, which authorizes each retained device individually.
        $this->access->prepare($actor, $devices);

        return $devices->every(fn (Asset $device) => $actor->can('view', $device)) ? $devices->pluck('status', 'id') : null;
    }

    private function devices(User $actor, string $id, int $page, string $search, bool $choose): array
    {
        $plant = $this->plants->plant($actor, $id, editing: $choose);
        $assigned = $plant->phase !== 'archived' && $actor->can('update', $plant) ? $this->assignments($actor, $plant) : null;
        $canAdd = $assigned !== null && $assigned->count() < self::LIMIT && ! $assigned->containsStrict(AssetStatus::Retired);
        $rows = [];
        if ($choose) {
            abort_if($assigned === null, 403);
            abort_unless($canAdd, 422);
            $query = Asset::whereKeyNot($assigned->keys()->all())->where('status', '!=', AssetStatus::Retired);
        } else {
            $query = Asset::whereAttachedTo($plant, 'plants');
            if ($page === 1 && $canAdd) {
                $rows[] = ['screen' => 'serverChoosePlantDevice', 'id' => $plant->id];
            }
            if ($page === 1 && $actor->can('viewAny', Sensor::class)) {
                $rows[] = ['screen' => 'serverPlantChannels', 'id' => $plant->id];
            }
        }
        if ($pattern = SensorAdministration::searchPattern($search)) {
            $query->where(fn ($match) => $match->whereRaw("name_key LIKE ? ESCAPE '!'", [$pattern])
                ->orWhereRaw("asset_tag_key LIKE ? ESCAPE '!'", [$pattern])
                ->orWhereRaw("LOWER(CAST(assets.id AS VARCHAR)) LIKE ? ESCAPE '!'", [$pattern]));
        }

        // Two navigation links and up to two rows per device fit the 40-row panel.
        $devices = $query->orderBy('name_key')->orderBy('id')->simplePaginate($choose ? 20 : 19, ['id', 'name', 'status', 'category'], 'page', $page);
        $this->access->prepare($actor, $devices);
        foreach ($devices as $device) {
            if (! $actor->can('view', $device)) {
                continue;
            }
            $key = $plant->id.':'.$plant->version.':'.$device->id;
            $rows[] = ['screen' => $choose ? 'serverAttachPlantDevice' : 'serverDevice', 'id' => $choose ? $key : $device->id,
                ...ServerMonitoring::hardware($device)];
            if (! $choose && $assigned?->has($device->id) && ! $assigned->except($device->id)->containsStrict(AssetStatus::Retired)) {
                $rows[] = ['screen' => 'serverDetachPlantDevice', 'id' => $key, 'label' => 'serverDetachPlantDevice', 'name' => $device->name];
            }
        }

        return ['subject' => $plant->displayName(), 'rows' => $rows, 'hasNext' => $devices->hasMorePages(), 'searchable' => true];
    }

    private function change(User $actor, string $screen, array $parts, bool $save): array
    {
        [$plantId, $version, $deviceId] = $parts;
        $plant = $this->plants->plant($actor, $plantId, editing: true, lock: $save);
        $this->changes->assertVersion($plant, (int) $version);
        if ($save) {
            // Use PlantTracking's lock order before rebuilding and authorizing the full set.
            abort_unless(Asset::whereKey($deviceId)->exists(), 404);
            app(AssetContexts::class)->lockForPlant($plant, [$deviceId]);
            $this->access->clear();
        }
        $device = Asset::findOrFail($deviceId);
        abort_unless($actor->can('view', $device), 403);
        $assigned = $this->assignments($actor, $plant);
        abort_if($assigned === null, 403);
        $detach = $screen === 'serverDetachPlantDevice';
        abort_unless($assigned->has($device->id) === $detach, 409);
        if ($detach) {
            $assigned->forget($device->id);
        } else {
            $assigned->put($device->id, $device->status);
        }
        abort_if($assigned->count() > self::LIMIT || $assigned->containsStrict(AssetStatus::Retired), 422);
        if (! $save) {
            return ['subject' => $plant->displayName().' · '.$device->name, 'values' => ['confirm' => 'false']];
        }

        $this->tracking->update($actor, $plant, ['version' => $plant->version, 'device_ids' => $assigned->keys()->all()]);

        return ['saved' => true];
    }
}
