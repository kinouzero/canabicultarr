<?php

namespace App\Services\Native;

use App\Models\Sensor;
use App\Services\LatestMeasurements;
use App\Services\SensorAdministration;
use Carbon\CarbonImmutable;
use Illuminate\Database\Eloquent\Builder;
use Illuminate\Support\Collection;

final class ChannelDisplay
{
    public const LIMIT = 100;

    private const PAGE_SIZE = 20;

    public static function validate(array $values, bool $edit): void
    {
        if (! $edit) {
            abort_unless($values === ['confirm' => 'true'], 422);

            return;
        }

        abort_unless(count($values) === 2 && in_array($values['visible'] ?? null, ['true', 'false'], true)
            && preg_match('/^(?:[1-9][0-9]?|100)$/D', $values['position'] ?? ''), 422);
    }

    /** Null uses the default query order. An empty list deliberately hides every channel. */
    public static function page(Builder $query, int $page, string $search, ?array $visible): array
    {
        $query->with('device');
        if ($visible === null) {
            if ($pattern = SensorAdministration::searchPattern($search)) {
                SensorAdministration::matchSearch($query, $pattern);
            }
            $results = $query->simplePaginate(self::PAGE_SIZE, ['*'], 'page', $page);

            return [$results->getCollection(), $results->hasMorePages()];
        }

        // Slice the keys before fetching the sensors, then restore their individual display order.
        $ids = array_slice($visible, ($page - 1) * self::PAGE_SIZE, self::PAGE_SIZE);
        $ranks = array_flip($ids);

        return [$query->whereKey($ids)->get()->sortBy(fn ($sensor) => $ranks[$sensor->id]), count($visible) > $page * self::PAGE_SIZE];
    }

    public static function choices(Collection $sensors, string $editor, string $key, array $visible): array
    {
        $ranks = array_flip($visible);

        return $sensors->map(fn (Sensor $sensor) => [
            'screen' => $editor, 'id' => $key.':'.$sensor->id, 'name' => self::name($sensor),
            ...(isset($ranks[$sensor->id]) ? ['detail' => '#'.($ranks[$sensor->id] + 1)] : ['badge' => 'serverChannelHidden']),
        ])->values()->all();
    }

    public static function readings(Collection $sensors, callable $inContext): array
    {
        $now = CarbonImmutable::now('UTC');
        $latest = app(LatestMeasurements::class)->forSensors($sensors->pluck('id'), $now);

        return $sensors->map(fn (Sensor $sensor) => [
            'screen' => 'serverChannel', 'id' => $sensor->id, 'name' => self::name($sensor),
            ...ServerMonitoring::reading($sensor, $inContext($latest->get($sensor->id)), $now),
        ])->values()->all();
    }

    private static function name(Sensor $sensor): string
    {
        return $sensor->name.' · '.$sensor->device->name;
    }

    public static function form(string $subject, Sensor $sensor, array $visible): array
    {
        $index = array_search($sensor->id, $visible, true);

        return ['subject' => $subject.' · '.$sensor->name, 'values' => [
            'visible' => $index === false ? 'false' : 'true',
            'position' => (string) min(self::LIMIT, ($index === false ? count($visible) : $index) + 1),
        ]];
    }

    public static function reorder(array $visible, string $id, array $values): array
    {
        $ids = array_values(array_diff($visible, [$id]));
        if ($values['visible'] === 'true') {
            abort_if(count($ids) >= self::LIMIT, 422);
            array_splice($ids, (int) $values['position'] - 1, 0, [$id]);
        }

        return $ids;
    }
}
