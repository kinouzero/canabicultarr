<?php

namespace App\Services\Native;

use App\Models\Asset;
use App\Models\Plant;
use App\Models\Sensor;
use App\Models\User;
use App\Services\LocationAccess;
use App\Services\MeasurementProvenance;
use App\Services\PlantChanges;
use App\Services\PlantTracking;
use Illuminate\Database\Eloquent\Builder;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Str;

final class ServerPlantChannels
{
    public const SCREENS = [
        'serverPlantChannels', 'serverChoosePlantChannel', 'serverEditPlantChannel',
        'serverHidePlantChannels', 'serverResetPlantChannels',
    ];

    public function __construct(
        private LocationAccess $access,
        private ServerPlants $plants,
        private ServerPlantDevices $devices,
        private PlantChanges $changes,
        private PlantTracking $tracking,
    ) {}

    public static function links(User $actor): array
    {
        return [];
    }

    public function handle(User $actor, string $screen, string $id, int $page, string $search, ?array $values): array
    {
        abort_unless(in_array($screen, self::SCREENS, true), 404);
        abort_unless($actor->can('viewAny', Plant::class) && $actor->can('viewAny', Sensor::class)
            && $actor->can('viewAny', Asset::class), 403);
        if (in_array($screen, ['serverPlantChannels', 'serverChoosePlantChannel'], true)) {
            $choose = $screen === 'serverChoosePlantChannel';
            abort_if($values !== null || $page < 1 || $page > 10000 || mb_strlen($search) > 120 || (! $choose && $search !== ''), 422);

            return $this->access->run($actor, fn () => $this->listing($actor, $this->plants->plant($actor, $id, $choose), $choose, $page, $search));
        }

        $parts = explode(':', $id);
        $edit = $screen === 'serverEditPlantChannel';
        abort_unless(count($parts) === ($edit ? 3 : 2) && preg_match('/^[1-9][0-9]{0,9}$/D', $parts[1])
            && (! $edit || Str::isUuid($parts[2])) && $page === 1 && $search === '', 422);
        if ($values === null) {
            return $this->access->run($actor, fn () => $this->change($actor, $screen, $parts, null));
        }
        ChannelDisplay::validate($values, $edit);

        return DB::transaction(function () use ($actor, $screen, $parts, $values) {
            $current = $this->changes->lockActor($actor);
            $this->access->clear();

            return $this->access->run($current, fn () => $this->change($current, $screen, $parts, $values));
        });
    }

    private function channels(Plant $plant): Builder
    {
        return Sensor::whereIn('asset_id', $plant->devices()->select('assets.id')->getQuery())
            ->orderBy(Asset::select('name_key')->whereColumn('assets.id', 'sensors.asset_id'))
            ->orderBy('sensors.name_key')->orderBy('sensors.id');
    }

    private function selected(Plant $plant): array
    {
        return $plant->summary_sensor_ids ?? $this->channels($plant)->limit(ChannelDisplay::LIMIT + 1)->pluck('sensors.id')->all();
    }

    private function listing(User $actor, Plant $plant, bool $choose, int $page, string $search): array
    {
        $key = $plant->id.':'.$plant->version;
        $rows = [];
        $query = $this->channels($plant);
        $custom = $plant->summary_sensor_ids;
        if (! $choose && $custom && $this->access->restricted($actor)) {
            // A reassignment may have removed access to some saved IDs. They must not count toward pagination.
            $accessible = (clone $query)->reorder()->whereKey($custom)->pluck('sensors.id')->all();
            $custom = array_values(array_intersect($custom, $accessible));
        }
        [$sensors, $more] = ChannelDisplay::page($query, $page, $search, $choose ? null : $custom);

        if ($choose || ($page === 1 && $plant->phase !== 'archived' && $actor->can('update', $plant))) {
            if ($this->devices->assignments($actor, $plant) === null) {
                abort_if($choose, 403);
                $rows[] = ['label' => 'serverPartialAssignment'];
            } else {
                $selected = $this->selected($plant);
                if (count($selected) > ChannelDisplay::LIMIT) {
                    abort_if($choose, 422);
                    $rows[] = ['label' => 'serverChannelLimit'];
                } elseif (! $choose && ($selected || $custom !== null)) {
                    $rows[] = ['screen' => 'serverChoosePlantChannel', 'id' => $plant->id];
                }
                if (! $choose && $selected) {
                    $rows[] = ['screen' => 'serverHidePlantChannels', 'id' => $key];
                }
                if (! $choose && $custom !== null) {
                    $rows[] = ['screen' => 'serverResetPlantChannels', 'id' => $key];
                }
            }
        }

        if ($choose) {
            $rows = ChannelDisplay::choices($sensors, 'serverEditPlantChannel', $key, $selected);
        } elseif ($page === 1 && $sensors->isEmpty()) {
            $rows[] = ['label' => $plant->summary_sensor_ids === [] ? 'serverNoVisibleChannels' : 'serverNoPlantChannels'];
        } else {
            $provenance = app(MeasurementProvenance::class);
            array_push($rows, ...ChannelDisplay::readings($sensors, fn ($reading) => $provenance->forPlant($reading, $plant->id) ? $reading : null));
        }

        return ['subject' => $plant->displayName(), 'rows' => $rows, 'hasNext' => $more, 'searchable' => $choose];
    }

    private function change(User $actor, string $screen, array $parts, ?array $values): array
    {
        $plant = $this->plants->plant($actor, $parts[0], editing: true, lock: $values !== null);
        $this->changes->assertVersion($plant, (int) $parts[1]);
        abort_if($this->devices->assignments($actor, $plant) === null, 403);
        if ($screen === 'serverEditPlantChannel') {
            $sensor = $this->channels($plant)->findOrFail($parts[2]);
            $ids = $this->selected($plant);
            abort_if(count($ids) > ChannelDisplay::LIMIT, 422);
            if ($values === null) {
                return ChannelDisplay::form($plant->displayName(), $sensor, $ids);
            }
            $ids = ChannelDisplay::reorder($ids, $sensor->id, $values);
        } else {
            if ($values === null) {
                return ['subject' => $plant->displayName(), 'values' => ['confirm' => 'false']];
            }
            $ids = $screen === 'serverResetPlantChannels' ? null : [];
        }

        $this->tracking->update($actor, $plant, ['version' => $plant->version, 'summary_sensor_ids' => $ids]);

        return ['saved' => true];
    }
}
